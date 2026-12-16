package zyn

import java.io.File
import java.net.URI
import java.nio.file.FileSystems
import java.nio.file.Files
import java.util.zip.ZipFile

/*
 * Auto-imports, for editors: what can be imported (Java classes, and the declarations of a project's files), and
 * the edits that add an import to a file, or tidy its imports.
 */

/** Java classes by simple name: the JDK's public API, and the classes in jars and folders. */
object JavaClassIndex {
    /** Packages never offered: the JDK's internals. */
    private fun hidden(pkg: String) = pkg.startsWith("sun.") || pkg.startsWith("com.sun.") || pkg.startsWith("jdk.") ||
        pkg == "sun" || pkg.contains(".internal")

    /** The JDK's classes, in the packages its modules export: simple name → full names. Built once, when first needed. */
    val jdk: Map<String, List<String>> by lazy {
        val out = HashMap<String, MutableList<String>>()
        try {
            val fs = FileSystems.getFileSystem(URI.create("jrt:/"))
            for (module in ModuleLayer.boot().modules()) {
                val exported = module.descriptor?.exports()?.filter { !it.isQualified }?.map { it.source() } ?: continue
                for (pkg in exported) {
                    if (hidden(pkg)) continue
                    val dir = fs.getPath("/modules", module.name, *pkg.split('.').toTypedArray())
                    if (!Files.isDirectory(dir)) continue
                    Files.list(dir).use { files ->
                        for (f in files) {
                            val n = f.fileName.toString()
                            if (!n.endsWith(".class") || '$' in n || n == "module-info.class" || n == "package-info.class") continue
                            val simple = n.removeSuffix(".class")
                            out.getOrPut(simple) { mutableListOf() } += "$pkg.$simple"
                        }
                    }
                }
            }
        } catch (e: Exception) {
            // No jrt file system (an unusual Java): no JDK classes to offer
        }
        out
    }

    private class Cached(val stamp: Pair<Long, Long>, val classes: Map<String, List<String>>)
    private val jars = HashMap<String, Cached>()

    /** The classes of a jar or folder of classes, remembered until it changes. */
    fun of(file: File): Map<String, List<String>> = synchronized(jars) {
        val stamp = file.lastModified() to file.length()
        jars[file.path]?.takeIf { it.stamp == stamp }?.let { return it.classes }
        val out = HashMap<String, MutableList<String>>()
        fun add(path: String) {
            if (!path.endsWith(".class") || '$' in path || path.endsWith("module-info.class") || path.endsWith("package-info.class")) return
            if (path.startsWith("META-INF/")) return
            val name = path.removeSuffix(".class").replace('/', '.')
            val pkg = name.substringBeforeLast('.', "")
            if (pkg.isEmpty() || hidden(pkg)) return
            out.getOrPut(name.substringAfterLast('.')) { mutableListOf() } += name
        }
        try {
            if (file.isDirectory) file.walkTopDown().filter { it.isFile }.forEach { add(it.relativeTo(file).invariantSeparatorsPath) }
            else ZipFile(file).use { z -> z.entries().asSequence().forEach { add(it.name) } }
        } catch (e: Exception) {
            // Not a readable jar: nothing from it
        }
        jars[file.path] = Cached(stamp, out)
        out
    }

    /** Every class with this simple name, from the JDK and [classpath]. */
    fun named(name: String, classpath: List<File>): List<String> =
        (jdk[name].orEmpty() + classpath.flatMap { of(it)[name].orEmpty() }).distinct()

    /** Every class's full name, from the JDK and [classpath]. */
    fun all(classpath: List<File>): Sequence<String> =
        (listOf(jdk) + classpath.map { of(it) }).asSequence().flatMap { m -> m.values.asSequence().flatten() }

    /** Classes whose simple name starts with [prefix] (ignoring case), from the JDK and [classpath]. */
    fun startingWith(prefix: String, classpath: List<File>): List<String> {
        val p = prefix.lowercase()
        val maps = listOf(jdk) + classpath.map { of(it) }
        return maps.flatMap { m -> m.entries.filter { it.key.lowercase().startsWith(p) }.flatMap { it.value } }.distinct()
    }

    /**
     * How good a suggestion [fullName] is: lower is better. The common JDK packages first, then the rest of the
     * JDK's java.*, then libraries, then javax.*; packages that look internal or shaded last.
     */
    fun rank(fullName: String): Int {
        val pkg = fullName.substringBeforeLast('.')
        return when {
            pkg.contains("internal") || pkg.contains("shaded") || pkg.contains("impl") -> 9
            pkg in COMMON -> 1
            pkg.startsWith("java.") -> 2
            pkg.startsWith("javax.") -> 4
            else -> 3
        }
    }

    private val COMMON = setOf(
        "java.util", "java.io", "java.time", "java.nio.file", "java.math", "java.net", "java.util.function",
        "java.util.concurrent", "java.util.regex", "java.text", "java.nio.charset", "java.lang",
    )
}

/** Something a Zyn file declares at its top level, that other files can import. */
data class ImportableDecl(
    val name: String,
    /** The module to import it from: "util.text" for src/util/text.zyn. */
    val module: String,
    val kind: Kind,
    /** For an extension function: the name of its receiver's type (String for `fn String.shout()`). */
    val receiver: String? = null,
    /** For an enum variant: the enum to import (importing an enum brings its variants). */
    val enumName: String? = null,
) {
    enum class Kind { FUNCTION, VALUE, CLASS, INTERFACE, DATA, ENUM, VARIANT, EXTENSION }

    /** The name to put in the import: the enum, for one of its variants. */
    val importName get() = enumName ?: name
}

/** The top-level declarations of Zyn files, for auto-imports. Files are read once per change of their text. */
object ZynDeclarations {
    private val cache = HashMap<String, Pair<Int, List<ImportableDecl>>>()

    /** What [text], the file [module], declares at its top level. */
    fun of(module: String, text: String): List<ImportableDecl> = synchronized(cache) {
        cache[module]?.takeIf { it.first == text.hashCode() }?.let { return it.second }
        val program = try {
            Parser(Lexer(text, file = module, tolerant = true).tokenize(), tolerant = true).parseProgram()
        } catch (e: ZynError) {
            emptyList()
        }
        val out = mutableListOf<ImportableDecl>()
        for (s in program) {
            when (s) {
                is FnDecl -> {
                    val receiver = (s.receiver as? NamedType)?.name
                    out += if (receiver != null) ImportableDecl(s.name, module, ImportableDecl.Kind.EXTENSION, receiver)
                        else ImportableDecl(s.name, module, ImportableDecl.Kind.FUNCTION)
                }
                is LetStmt -> out += ImportableDecl(s.name, module, ImportableDecl.Kind.VALUE)
                is ClassDecl -> out += ImportableDecl(s.name, module, if (s.isInterface) ImportableDecl.Kind.INTERFACE else ImportableDecl.Kind.CLASS)
                is DataDecl -> out += ImportableDecl(s.name, module, ImportableDecl.Kind.DATA)
                is EnumDecl -> {
                    out += ImportableDecl(s.name, module, ImportableDecl.Kind.ENUM)
                    s.variants.forEach { out += ImportableDecl(it.name, module, ImportableDecl.Kind.VARIANT, enumName = s.name) }
                }
                else -> {}
            }
        }
        cache[module] = text.hashCode() to out
        out
    }
}

/** A change to a document: replace [range] (lines and columns from 0, end not included) with [newText]. */
data class TextChange(val startLine: Int, val startCol: Int, val endLine: Int, val endCol: Int, val newText: String)

/** Adds and tidies the imports of a file's text. */
object ImportEditor {
    /** One import line of the file. [line] from 0. */
    private class Line(val line: Int, val path: List<String>, val names: List<String>?, val java: Boolean, val aliases: Map<String, String>)

    private fun importLines(text: String): List<Line> {
        val program = try {
            Parser(Lexer(text, tolerant = true).tokenize(), tolerant = true).parseProgram()
        } catch (e: ZynError) {
            return emptyList()
        }
        return program.filterIsInstance<ImportStmt>().map {
            Line(it.pos.line - 1, it.path, it.names?.map { n -> n.first }, it.java, it.aliases.mapValues { (_, a) -> a.first })
        }
    }

    /** `import util.text.{a, b}`, or with [java], `jimport java.util.{List as JList, UUID}`. */
    private fun render(path: List<String>, names: List<String>?, java: Boolean = false, aliases: Map<String, String> = emptyMap()): String {
        fun named(n: String) = aliases[n]?.let { "$n as $it" } ?: n
        val whole = if (names == null) aliases[path.last()]?.let { " as $it" } ?: "" else ""
        return (if (java) "jimport " else "import ") + path.joinToString(".") + (names?.let { ".{" + it.joinToString(", ", transform = ::named) + "}" } ?: "") + whole
    }

    /**
     * The change that imports [name] from [module] ("util.text", or a Java package): into an import of the same
     * module that names things, or (for Java) merged with another class of the same package, or as a new import
     * line among the others in order.
     */
    fun add(text: String, module: String, name: String, java: Boolean): TextChange {
        val lines = text.lines()
        val imports = importLines(text)
        val path = module.split('.')
        fun replace(l: Line, newLine: String) = TextChange(l.line, 0, l.line, lines[l.line].length, newLine)

        imports.firstOrNull { it.path == path && it.names != null && it.java == java }?.let { l ->
            return replace(l, render(path, (l.names!! + name).distinct().sorted(), java, l.aliases))
        }
        if (java) {
            // jimport java.util.Random → jimport java.util.{Random, UUID}
            imports.firstOrNull { it.java && it.names == null && it.path.size > 1 && it.path.dropLast(1) == path }?.let { l ->
                return replace(l, render(path, listOf(l.path.last(), name).sorted(), java = true, l.aliases))
            }
        }
        val newLine = if (java) render(path + name, null, java = true) else render(path, listOf(name))
        if (imports.isEmpty()) {
            // Before the first line of code (after a comment at the top, if there is one)
            val first = lines.indexOfFirst { val t = it.trim(); t.isNotEmpty() && !t.startsWith("//") }.let { if (it < 0) lines.size else it }
            val blankAfter = lines.getOrNull(first)?.isNotBlank() == true
            return TextChange(first, 0, first, 0, newLine + "\n" + if (blankAfter) "\n" else "")
        }
        val after = imports.lastOrNull { lines[it.line].trim() < newLine } ?: return TextChange(imports.first().line, 0, imports.first().line, 0, newLine + "\n")
        val end = lines[after.line].length
        return TextChange(after.line, end, after.line, end, "\n" + newLine)
    }

    /**
     * Organize imports: remove what isn't used, sort the rest, and import a Java package's classes on one line.
     * Null if there's nothing to change, or the imports aren't all together at the top (then they're left alone).
     */
    fun organize(text: String): TextChange? {
        val lines = text.lines()
        val imports = importLines(text)
        if (imports.isEmpty()) return null
        val first = imports.first().line
        val last = imports.last().line
        // Comments or code between the imports: leave them as they are
        if ((first..last).any { i -> lines[i].isNotBlank() && imports.none { it.line == i } }) return null
        val rest = lines.filterIndexed { i, _ -> i !in first..last }.joinToString("\n")
        fun used(name: String) = Regex("""(?<![A-Za-z0-9_])${Regex.escape(name)}(?![A-Za-z0-9_])""").containsMatchIn(rest)

        val zynNamed = LinkedHashMap<List<String>, MutableSet<String>>()
        val zynModules = LinkedHashSet<List<String>>()
        val javaByPackage = LinkedHashMap<List<String>, MutableSet<String>>()
        val javaAliases = HashMap<List<String>, MutableMap<String, String>>()
        for (l in imports) {
            when {
                l.java -> {
                    val pkg = if (l.names == null) l.path.dropLast(1) else l.path
                    for (n in l.names ?: listOf(l.path.last())) {
                        val alias = l.aliases[n]
                        if (!used(alias ?: n)) continue
                        javaByPackage.getOrPut(pkg) { LinkedHashSet() } += n
                        if (alias != null) javaAliases.getOrPut(pkg) { HashMap() }[n] = alias
                    }
                }
                l.names != null -> zynNamed.getOrPut(l.path) { LinkedHashSet() } += l.names.filter(::used)
                else -> if (used(l.path.last())) zynModules += l.path
            }
        }
        val rendered = mutableListOf<String>()
        for (m in zynModules) rendered += render(m, null)
        for ((p, names) in zynNamed) if (names.isNotEmpty()) rendered += render(p, names.sorted())
        for ((p, names) in javaByPackage) {
            if (names.isEmpty()) continue
            val aliases = javaAliases[p].orEmpty()
            rendered += if (names.size == 1) render(p + names.single(), null, java = true, aliases) else render(p, names.sorted(), java = true, aliases)
        }
        val newText = rendered.sorted().distinct().joinToString("\n")
        val old = (first..last).joinToString("\n") { lines[it] }
        if (newText == old) return null
        // No imports left: also drop the blank line after them
        return if (newText.isEmpty() && lines.getOrNull(last + 1)?.isBlank() == true) TextChange(first, 0, last + 2, 0, "")
            else TextChange(first, 0, last, lines[last].length, newText)
    }
}
