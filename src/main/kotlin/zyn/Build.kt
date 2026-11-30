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
    val checker = Checker(loader)
    val errors = checker.check(program, preludeProgram())
    if (errors.isNotEmpty()) return CompileResult(null, errors, checker.warnings)
    val compiler = Compiler(checker, file)
    return CompileResult(CompiledProgram(compiler.compile(program), compiler.className), emptyList(), checker.warnings)
}

object JarBuilder {
    /** Writes a runnable jar. With [includeRuntime], the Zyn runtime goes inside, so `java -jar` works on its own. */
    fun write(out: File, program: CompiledProgram, includeRuntime: Boolean) {
        val manifest = Manifest()
        manifest.mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
        manifest.mainAttributes[Attributes.Name.MAIN_CLASS] = program.mainClass.replace('/', '.')
        manifest.mainAttributes[Attributes.Name("Created-By")] = "Zyn $ZYN_VERSION"
        JarOutputStream(out.outputStream(), manifest).use { jar ->
            val classes = if (includeRuntime) runtimeClasses() + program.classes.mapKeys { "${it.key}.class" }
                else program.classes.mapKeys { "${it.key}.class" }
            for ((path, bytes) in classes.toSortedMap()) {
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
fun runCompiled(source: String, file: String, output: (String) -> Unit, errors: (String) -> Unit, loader: ModuleLoader = ModuleLoader(null)): Int {
    val result = try {
        compileSource(source, file, loader)
    } catch (e: ZynError) {
        errors(formatError(e, source, file))
        return 65
    }
    if (result.program == null) {
        errors(result.typeErrors.joinToString("\n\n") { formatError(it, source, file) })
        return 65
    }
    val classLoader = BytesClassLoader(result.program.classes, Zyn::class.java.classLoader)
    val main = classLoader.loadClass(result.program.mainClass.replace('/', '.'))
    val previous = zyn.runtime.Zyn.output
    val err = ByteArrayOutputStream()
    var code = 0
    zyn.runtime.Zyn.output = java.util.function.Consumer { output(it) }
    try {
        val thread = Thread(null, { code = zyn.runtime.Zyn.run(main, PrintStream(err, true, Charsets.UTF_8)) }, "zyn-compiled", 1L shl 30)
        thread.start()
        thread.join()
    } finally {
        zyn.runtime.Zyn.output = previous
    }
    if (err.size() > 0) errors(err.toString(Charsets.UTF_8))
    return code
}
