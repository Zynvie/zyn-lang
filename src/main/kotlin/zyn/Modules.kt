package zyn

import java.io.File

/**
 * "lib/a.jar:lib/b.jar" → files, relative to [base]. Like Java, "libs/\*" means every jar in libs; "libs/\*\*"
 * also those in its subfolders (handy for a server's libraries folder). Returns the files and the entries
 * that don't exist.
 */
fun expandClasspath(text: String, base: File? = null): Pair<List<File>, List<File>> {
    val files = mutableListOf<File>()
    val missing = mutableListOf<File>()
    for (entry in text.split(File.pathSeparator).filter { it.isNotBlank() }) {
        val recursive = entry.endsWith("/**") || entry.endsWith("\\**")
        val wildcard = recursive || entry.endsWith("/*") || entry.endsWith("\\*")
        val raw = File(if (wildcard) entry.trimEnd('*').dropLast(1) else entry)
        val file = if (raw.isAbsolute || base == null) raw else File(base, raw.path)
        if (!file.exists()) {
            missing += file
            continue
        }
        if (!wildcard) {
            files += file
            continue
        }
        files += (if (recursive) file.walkTopDown() else file.listFiles().orEmpty().asSequence())
            .filter { it.isFile && it.name.endsWith(".jar") }.sortedBy { it.path }
    }
    return files to missing
}

/** A parsed .zyn file that other files can import. [file] is its path from the project folder, like "utils/text.zyn". */
class Module(val name: String, val file: String, val program: List<Stmt>)

/**
 * Finds and parses imported files. `import utils.text` loads utils/text.zyn from the folder of the
 * program being run (the project folder), whichever file the import is in.
 * Each module is parsed once, and its text is kept for error messages.
 */
class ModuleLoader(
    private val baseDir: File?,
    private val virtualFiles: Map<String, String> = emptyMap(),
    /** Jars and folders with Java classes that programs can import (the JDK's classes always can be). */
    val classpath: List<File> = emptyList(),
    /** The classes a program runs with, when it's run in this JVM. A project's compileOnly libraries aren't in it. */
    val runtimeClasspath: List<File> = classpath,
    /** The JVM package of a project's classes, like "zynproject/hello_zyn"; "" (no package) for a single file. */
    val jvmPackage: String = "",
    /** Read imported files with the tolerant parser (for editors): their syntax errors go to [syntaxErrors]. */
    val tolerant: Boolean = false,
    /** `zyn test --only "name"`: the program's other tests are left out. */
    val onlyTest: String? = null,
) {
    /** The folder imports are found in (null: none). */
    val folder: File? get() = baseDir

    /** Syntax errors in imported files, when [tolerant]. */
    val syntaxErrors = mutableListOf<ZynError>()

    val sources = mutableMapOf<String, String>()
    private val cache = mutableMapOf<String, Module>()

    /** The files imported so far, by file name ("util/text.zyn"). */
    val loaded: Map<String, Module> get() = cache

    /** Java classes, for `import java.util.UUID` when there's no java/util/UUID.zyn. */
    private val javaClasses = lazy { JavaClasses(classpath) }
    val java by javaClasses

    /** If [name] is a Java class too new for the Java running Zyn, says so (instead of "can't find"). */
    private fun tooNewMessage(name: String): String? {
        if (!javaClasses.isInitialized()) return null
        val needed = java.tooNew[name] ?: return null
        return "The Java class $name needs Java $needed, but Zyn is running on Java ${Runtime.version().feature()}. " +
            "Run Zyn with Java $needed or newer (set JAVA_HOME to it), or use a version of the library made for an older Java"
    }

    /** True if `import` of [path] finds a .zyn file. */
    fun exists(path: List<String>): Boolean {
        val file = path.joinToString("/") + ".zyn"
        return cache.containsKey(file) || virtualFiles.containsKey(file) || baseDir?.resolve(file)?.isFile == true
    }

    fun load(path: List<String>, pos: Pos): Module {
        val file = path.joinToString("/") + ".zyn"
        cache[file]?.let { return it }
        val source = virtualFiles[file]
            ?: baseDir?.resolve(file)?.takeIf { it.isFile }?.readText(Charsets.UTF_8)
            ?: throw ZynError("Import error", tooNewMessage(path.joinToString(".")) ?: "Can't find the module '${path.joinToString(".")}'. Looked for $file", pos)
        sources[file] = source
        val program = if (!tolerant) {
            Parser(Lexer(source, file = file).tokenize()).parseProgram()
        } else {
            // In editors: what parses is used, and the syntax errors are kept for the file's own diagnostics
            val lexer = Lexer(source, file = file, tolerant = true)
            val parser = Parser(lexer.tokenize(), tolerant = true)
            parser.parseProgram().also { syntaxErrors += lexer.errors + parser.errors }
        }
        return Module(path.joinToString("."), file, program).also { cache[file] = it }
    }
}

/** The program without its tests other than [name] (all of it when [name] is null). */
fun List<Stmt>.onlyTest(name: String?): List<Stmt> = if (name == null) this else filter { it !is TestDecl || it.name == name }
