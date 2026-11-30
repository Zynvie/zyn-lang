package zyn

import java.io.File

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
) {
    val sources = mutableMapOf<String, String>()
    private val cache = mutableMapOf<String, Module>()

    /** Java classes, for `import java.util.UUID` when there's no java/util/UUID.zyn. */
    val java by lazy { JavaClasses(classpath) }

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
            ?: throw ZynError("Import error", "Can't find the module '${path.joinToString(".")}'. Looked for $file", pos)
        sources[file] = source
        val program = Parser(Lexer(source, file = file).tokenize()).parseProgram()
        return Module(path.joinToString("."), file, program).also { cache[file] = it }
    }
}
