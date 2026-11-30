package zyn

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.jar.Manifest

/** The result of compiling: class files (JVM name → bytes) and the class that has `main`. */
class CompiledProgram(val classes: Map<String, ByteArray>, val mainClass: String)

/**
 * Parses, type-checks and compiles a program. Throws ZynErrors for syntax and compile errors;
 * returns type errors in [typeErrors] (then [program] is null).
 */
class CompileResult(val program: CompiledProgram?, val typeErrors: List<ZynError>, val warnings: List<ZynError>)

fun compileSource(source: String, file: String, loader: ModuleLoader = ModuleLoader(null)): CompileResult {
    val program = Parser(Lexer(source, file = file).tokenize()).parseProgram()
    val prelude = preludeProgram()
    val checker = Checker(loader)
    val errors = checker.check(program, prelude)
    if (errors.isNotEmpty()) return CompileResult(null, errors, checker.warnings)
    checkCompilable(checker)

    // The prelude, the imported files (in the order they first run), then the program: one class each
    val files = programFiles(checker, program, prelude, file)
    val jvm = JvmProgram(checker)
    for (f in files) jvm.classes[f.key] = jvm.classFor(f.key, file)
    val compilers = files.map { f -> Compiler(checker, f.name, f.key, jvm).also { it.declare(f.statements) } }
    val classes = compilers.flatMap { it.compile().entries }.associate { it.key to it.value }
    return CompileResult(CompiledProgram(classes, jvm.classes.getValue("")), emptyList(), checker.warnings)
}

/** One file of a program, for the compilers. [key] is "" for the main file, PRELUDE_FILE, or the module's file. */
class ProgramFile(val key: String, val name: String, val statements: List<Stmt>)

fun programFiles(checker: Checker, program: List<Stmt>, prelude: List<Stmt>, file: String): List<ProgramFile> =
    listOf(ProgramFile(PRELUDE_FILE, PRELUDE_FILE, prelude)) +
        checker.moduleOrder.map { ProgramFile(it.file, it.file, it.program) } +
        ProgramFile("", file, program)

/**
 * A file with fn main() may only declare things at the top level, and main() takes no parameters.
 * Like the interpreter, compiled programs stop with this error when they start. Returns (message, where).
 */
fun mainProblem(stmts: List<Stmt>): Pair<String, Pos>? {
    val main = stmts.filterIsInstance<FnDecl>().firstOrNull { it.name == "main" && it.receiver == null } ?: return null
    val loose = stmts.firstOrNull {
        it !is FnDecl && it !is LetStmt && it !is DataDecl && it !is EnumDecl && it !is ClassDecl && it !is ImportStmt && it !is TestDecl
    }
    if (loose != null) {
        return "This file has fn main(), so the top level can only declare things (fn, let, var, data, enum, class, interface). Move this code into main()" to loose.pos
    }
    if (main.params.size > 1) return "main() takes no parameters, or one: fn main(args: List<String>)" to main.pos
    return null
}

/** Things the type checker allows that the compilers can't handle yet. */
fun checkCompilable(checker: Checker) {
    checker.duplicateTypes.firstOrNull()?.let { name ->
        throw ZynError("Compile error", "Two files declare a type named '$name'. The compilers can't tell them apart yet; rename one of them. 'zyn run' can run it", null)
    }
}

object JarBuilder {
    /** Writes a runnable jar. With [includeRuntime], the Zyn runtime goes inside, so `java -jar` works on its own. */
    fun write(out: File, program: CompiledProgram, includeRuntime: Boolean, resources: File? = null) {
        val manifest = Manifest()
        manifest.mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
        manifest.mainAttributes[Attributes.Name.MAIN_CLASS] = program.mainClass.replace('/', '.')
        manifest.mainAttributes[Attributes.Name("Created-By")] = "Zyn $ZYN_VERSION"
        JarOutputStream(out.outputStream(), manifest).use { jar ->
            val classes = if (includeRuntime) runtimeClasses() + program.classes.mapKeys { "${it.key}.class" }
                else program.classes.mapKeys { "${it.key}.class" }
            // Files in resources/ (config files, plugin.yml, images, ...) go into the jar as they are
            val extra = resources?.takeIf { it.isDirectory }?.walkTopDown()?.filter { it.isFile }
                ?.associate { it.relativeTo(resources).invariantSeparatorsPath to it.readBytes() } ?: emptyMap()
            for ((path, bytes) in (extra + classes).toSortedMap()) {
                jar.putNextEntry(JarEntry(path))
                jar.write(bytes)
                jar.closeEntry()
            }
        }
    }

    /** The compiled runtime classes (zyn/runtime/...), read from wherever Zyn itself was loaded from. */
    fun runtimeClasses(): Map<String, ByteArray> {
        val location = File(zyn.runtime.Zyn::class.java.protectionDomain.codeSource.location.toURI())
        val result = mutableMapOf<String, ByteArray>()
        if (location.isDirectory) {
            location.resolve("zyn/runtime").walkTopDown().filter { it.isFile && it.name.endsWith(".class") }.forEach {
                result[it.relativeTo(location).invariantSeparatorsPath] = it.readBytes()
            }
        } else {
            JarFile(location).use { jar ->
                for (entry in jar.entries()) {
                    if (entry.name.startsWith("zyn/runtime/") && entry.name.endsWith(".class")) {
                        result[entry.name] = jar.getInputStream(entry).readBytes()
                    }
                }
            }
        }
        return result
    }
}

/** Loads compiled classes straight from memory. */
class BytesClassLoader(private val classes: Map<String, ByteArray>, parent: ClassLoader) : ClassLoader(parent) {
    override fun findClass(name: String): Class<*> {
        val bytes = classes[name.replace('.', '/')] ?: throw ClassNotFoundException(name)
        return defineClass(name, bytes, 0, bytes.size)
    }
}

/**
 * Compiles a program and runs it in this JVM, capturing its output. Used to test the compiler
 * against the interpreter. Returns the exit code: 0, 65 (errors before running) or 70 (runtime error).
 */
fun runCompiled(
    source: String,
    file: String,
    output: (String) -> Unit,
    errors: (String) -> Unit,
    loader: ModuleLoader = ModuleLoader(null),
    mode: Mode = Mode.RUN,
    programArgs: List<String> = emptyList(),
): Int {
    val sources = { mapOf(file to source) + loader.sources }
    val result = try {
        compileSource(source, file, loader)
    } catch (e: ZynError) {
        errors(formatError(e, sources(), file))
        return 65
    }
    if (result.program == null) {
        errors(result.typeErrors.joinToString("\n\n") { formatError(it, sources(), file) })
        return 65
    }
    // The program's classes, over the classpath's Java classes, over Zyn's runtime
    val parent = if (loader.classpath.isEmpty()) Zyn::class.java.classLoader
        else java.net.URLClassLoader(loader.classpath.map { it.toURI().toURL() }.toTypedArray(), Zyn::class.java.classLoader)
    val classLoader = BytesClassLoader(result.program.classes, parent)
    val main = classLoader.loadClass(result.program.mainClass.replace('/', '.'))
    val previous = zyn.runtime.Zyn.output
    val previousArgs = zyn.runtime.Zyn.args
    zyn.runtime.Zyn.args = programArgs.toTypedArray()
    val err = ByteArrayOutputStream()
    var code = 0
    zyn.runtime.Zyn.output = java.util.function.Consumer { output(it) }
    try {
        val errStream = PrintStream(err, true, Charsets.UTF_8)
        val thread = Thread(null, {
            code = if (mode == Mode.TEST) zyn.runtime.Zyn.runTests(main, file, errStream) else zyn.runtime.Zyn.run(main, errStream)
        }, "zyn-compiled", 1L shl 30)
        thread.start()
        thread.join()
    } finally {
        zyn.runtime.Zyn.output = previous
        zyn.runtime.Zyn.args = previousArgs
    }
    if (err.size() > 0) errors(err.toString(Charsets.UTF_8))
    return code
}
