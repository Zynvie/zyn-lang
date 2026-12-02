package zyn

import java.io.File

/**
 * A Zyn project: a folder with a build.zyn, which names the project, its entry point, and the libraries
 * it uses. The build file is Zyn code (read with Zyn's own parser), but declarative: it can only set the
 * project's properties, list repositories and dependencies, and use `let`s of plain values.
 *
 *     project {
 *         name = "hello"
 *         version = "1.0.0"
 *     }
 *     repositories {
 *         mavenCentral()
 *     }
 *     dependencies {
 *         implementation("com.google.code.gson:gson:2.11.0")
 *     }
 */
class Project(
    val dir: File,
    val name: String,
    val version: String,
    /** The entry point, relative to [dir]. */
    val main: String,
    val repositories: List<Repository>,
    val dependencies: List<Dependency>,
    /** The start of the JVM package: "zynproject" unless build.zyn sets `group`, like "dev.emir". */
    val group: String = DEFAULT_GROUP,
) {
    /**
     * The JVM package of the project's classes (in JVM form, with slashes): the group, then the name.
     * hello-zyn → zynproject/hello_zyn; a class Dog in src/pets/dogs.zyn is then zynproject.hello_zyn.pets.Dog.
     */
    val jvmPackage: String get() = group.replace('.', '/') + "/" + packageSegment(name)

    val buildFile get() = File(dir, BUILD_FILE)
    val mainFile get() = File(dir, main)
    /** Where imports start: the folder of the main file (`src`), so `import util.text` is src/util/text.zyn. */
    val sourceDir: File get() = mainFile.parentFile
    val resourcesDir get() = File(dir, "resources")
    val outputDir get() = File(dir, "build")
    val lockFile get() = File(dir, LOCK_FILE)

    /** The folder imports of [file] start from: the source folder, if the file is in it. */
    fun importRoot(file: File): File {
        val f = file.absoluteFile.normalize()
        val src = sourceDir.absoluteFile.normalize()
        return if (f.startsWith(src)) src else f.parentFile
    }

    /** Every .zyn file of the project's sources. */
    fun sourceFiles(): List<File> =
        sourceDir.walkTopDown().filter { it.isFile && it.name.endsWith(".zyn") }.sortedBy { it.path }.toList()

    companion object {
        const val BUILD_FILE = "build.zyn"
        const val LOCK_FILE = "zyn.lock"
        /** Not "zyn", so projects' classes can never mix with Zyn's own (zyn.runtime). */
        const val DEFAULT_GROUP = "zynproject"

        /** A project name as a package name: hello-zyn → hello_zyn, 2d-game → _2d_game. */
        fun packageSegment(name: String): String {
            var s = name.lowercase().replace(Regex("[^a-z0-9_]"), "_")
            if (s.isEmpty() || s[0].isDigit()) s = "_$s"
            return if (s in JAVA_KEYWORDS) s + "_" else s
        }

        /** The project [start] (a file or folder) is in: the nearest folder at or above it with a build.zyn. */
        fun findDir(start: File): File? {
            var d: File? = start.absoluteFile.normalize().let { if (it.isDirectory) it else it.parentFile }
            while (d != null) {
                if (File(d, BUILD_FILE).isFile) return d
                d = d.parentFile
            }
            return null
        }

        /** Reads [dir]/build.zyn. Mistakes in it are thrown as ZynErrors, with positions in build.zyn. */
        fun load(dir: File): Project = BuildFileReader(dir, File(dir, BUILD_FILE).readText(Charsets.UTF_8)).read()

        /** Reads build file text (for the language server, which may have unsaved changes). */
        fun read(dir: File, text: String): Project = BuildFileReader(dir, text).read()
    }
}

/** A Maven repository. */
data class Repository(val name: String, val url: String)

enum class DependencyKind(val word: String, val description: String) {
    IMPLEMENTATION("implementation", "compiled against, used when running, and bundled in the jar"),
    COMPILE_ONLY("compileOnly", "compiled against, but not bundled: whatever runs the program provides it"),
    TEST_IMPLEMENTATION("testImplementation", "only for zyn test"),
    ;

    companion object {
        fun of(word: String) = entries.firstOrNull { it.word == word }
    }
}

/** A library: Maven coordinates (`group:artifact:version`), or local jars and folders ([files]). */
data class Dependency(val kind: DependencyKind, val coordinates: Coordinates?, val files: List<String>?, val pos: Pos)

/** `group:artifact:version`, or `group:artifact:version:classifier`. */
data class Coordinates(val group: String, val artifact: String, val version: String, val classifier: String? = null) {
    override fun toString() = "$group:$artifact:$version" + (classifier?.let { ":$it" } ?: "")

    companion object {
        private val PART = Regex("""[A-Za-z0-9_.\-+\[\](),]+""")

        fun parse(text: String): Coordinates? {
            val parts = text.split(':')
            if (parts.size !in 3..4 || parts.any { !PART.matches(it) }) return null
            return Coordinates(parts[0], parts[1], parts[2], parts.getOrNull(3))
        }
    }
}

val MAVEN_CENTRAL = Repository("mavenCentral", "https://repo1.maven.org/maven2/")

/** Reads a build.zyn, like a tiny interpreter that only knows the build file's blocks. */
internal class BuildFileReader(val dir: File, val text: String) {
    private val file = Project.BUILD_FILE
    private val values = mutableMapOf<String, Any>()
    private val properties = mutableMapOf<String, Pair<Any, Pos>>()
    private val repositories = mutableListOf<Repository>()
    private var defaultRepositories = true
    private val dependencies = mutableListOf<Dependency>()
    private val seenBlocks = mutableSetOf<String>()

    private fun fail(message: String, pos: Pos): Nothing = throw ZynError("Build file error", message, pos)

    fun read(): Project {
        val program = Parser(Lexer(text, file = file).tokenize()).parseProgram()
        for (stmt in program) {
            when {
                stmt is LetStmt -> {
                    if (stmt.mutable) fail("Use 'let' in build.zyn: values here don't change", stmt.pos)
                    if (stmt.name in values) fail("'${stmt.name}' is already defined", stmt.pos)
                    values[stmt.name] = value(stmt.value)
                }
                stmt is ExprStmt && stmt.expr is Call && (stmt.expr.callee as? Variable)?.name in BLOCKS -> block(stmt.expr)
                stmt is ExprStmt && stmt.expr is Call && stmt.expr.callee is Variable -> {
                    val name = (stmt.expr.callee as Variable).name
                    fail("Unknown block '$name'" + hint(name, BLOCKS, "A build file has the blocks"), stmt.expr.callee.pos)
                }
                else -> fail("build.zyn can only have 'let's and the blocks ${BLOCKS.joinToString { "'$it'" }}", stmt.pos)
            }
        }
        val name = property("name") ?: dir.absoluteFile.normalize().name.replace(Regex("[^A-Za-z0-9_.\\-]"), "-").ifEmpty { "app" }
        if (!Regex("""[A-Za-z0-9_.\-]+""").matches(name)) fail("A project name can only have letters, digits, '_', '-' and '.'", properties["name"]!!.second)
        val main = property("main") ?: "src/main.zyn"
        if (!main.endsWith(".zyn")) fail("main must be a .zyn file, like \"src/main.zyn\"", properties["main"]!!.second)
        val group = property("group") ?: Project.DEFAULT_GROUP
        if (!group.split('.').all { Regex("[A-Za-z_][A-Za-z0-9_]*").matches(it) && it !in JAVA_KEYWORDS }) {
            fail("group is the start of a Java package name: words of letters, digits and '_', separated by dots, like \"dev.emir\"", properties["group"]!!.second)
        }
        val repos = (if (defaultRepositories) listOf(MAVEN_CENTRAL) else emptyList()) + repositories
        return Project(dir, name, property("version") ?: "0.1.0", main, repos.distinctBy { it.url }, dependencies, group)
    }

    /** ". Did you mean 'name'?", or else ". The properties are name, version, main" */
    private fun hint(name: String, known: Collection<String>, intro: String): String =
        didYouMean(name, known).ifEmpty { ". $intro ${known.joinToString { "'$it'" }}" }

    private fun property(name: String): String? = properties[name]?.first as String?

    private fun block(call: Call) {
        val name = (call.callee as Variable).name
        val lambda = call.args.singleOrNull() as? Lambda
        if (lambda == null || call.named.isNotEmpty()) fail("Write '$name' as a block: $name { ... }", call.callee.pos)
        if (lambda.params != null) fail("'$name { }' takes no parameters", lambda.pos)
        if (!seenBlocks.add(name)) fail("There's already a '$name' block; put everything in one", call.callee.pos)
        if (name == "repositories") defaultRepositories = false
        for (stmt in lambda.body.statements) {
            when (name) {
                "project" -> projectProperty(stmt)
                "repositories" -> repository(stmt)
                "dependencies" -> dependency(stmt)
            }
        }
    }

    private fun projectProperty(stmt: Stmt) {
        if (stmt !is AssignStmt || stmt.target !is Variable || stmt.op.type != TokenType.EQ) {
            fail("In 'project { }', set properties like this: name = \"my-app\". Properties: ${PROJECT_PROPERTIES.joinToString()}", stmt.pos)
        }
        val name = (stmt.target as Variable).name
        if (name !in PROJECT_PROPERTIES) fail("Unknown project property '$name'" + hint(name, PROJECT_PROPERTIES, "The properties are"), stmt.target.pos)
        if (name in properties) fail("'$name' is already set", stmt.pos)
        val v = value(stmt.value)
        if (v !is String) fail("$name must be a string", stmt.value.pos)
        properties[name] = v to stmt.value.pos
    }

    /** A call in a block: its name and arguments' values. */
    private fun call(stmt: Stmt, block: String, known: Collection<String>): Triple<String, List<Pair<Any, Pos>>, Pos> {
        val call = (stmt as? ExprStmt)?.expr as? Call
        val callee = call?.callee as? Variable ?: fail("'$block { }' can only have calls like ${known.first()}(...)", stmt.pos)
        if (callee.name !in known) fail("Unknown function '${callee.name}' in '$block { }'" + hint(callee.name, known, "It has"), callee.pos)
        if (call.named.isNotEmpty()) fail("${callee.name}(...) takes no named arguments", call.pos)
        return Triple(callee.name, call.args.map { (if (it is Call && (it.callee as? Variable)?.name == "files") filesCall(it) else value(it)) to it.pos }, call.pos)
    }

    private fun repository(stmt: Stmt) {
        val (name, args, pos) = call(stmt, "repositories", REPOSITORY_FUNCTIONS)
        when (name) {
            "mavenCentral", "mavenLocal" -> {
                if (args.isNotEmpty()) fail("$name() takes no arguments", pos)
                repositories += if (name == "mavenCentral") MAVEN_CENTRAL else
                    Repository("mavenLocal", File(System.getProperty("user.home"), ".m2/repository").toURI().toString())
            }
            "maven" -> {
                val url = args.singleOrNull()?.first as? String ?: fail("maven(...) takes the repository's URL: maven(\"https://repo.example.com/maven2/\")", pos)
                if (!Regex("""^(https?://|file:)\S+$""").matches(url)) fail("'$url' isn't a repository URL (http://, https:// or file://)", args[0].second)
                repositories += Repository("maven${repositories.count { it.name.startsWith("maven") && it.name != "mavenCentral" && it.name != "mavenLocal" } + 1}", url.trimEnd('/') + "/")
            }
        }
    }

    private class Files(val paths: List<String>)

    private fun filesCall(call: Call): Files {
        if (call.args.isEmpty()) fail("files(...) takes jars or folders: files(\"libs/thing.jar\") or files(\"libs/*\")", call.pos)
        return Files(call.args.map { value(it) as? String ?: fail("files(...) takes paths, as strings", it.pos) })
    }

    private fun dependency(stmt: Stmt) {
        val (name, args, pos) = call(stmt, "dependencies", DependencyKind.entries.map { it.word })
        val kind = DependencyKind.of(name)!!
        val (arg, argPos) = args.singleOrNull() ?: fail("$name(...) takes one dependency: $name(\"group:artifact:version\") or $name(files(\"libs/x.jar\"))", pos)
        dependencies += when (arg) {
            is Files -> Dependency(kind, null, arg.paths, argPos)
            is String -> {
                val c = Coordinates.parse(arg) ?: fail("'$arg' isn't a Maven dependency. Write it as \"group:artifact:version\", like \"com.google.code.gson:gson:2.11.0\"", argPos)
                Dependency(kind, c, null, argPos)
            }
            else -> fail("$name(...) takes \"group:artifact:version\" or files(...)", argPos)
        }
    }

    /** A value: a string (with {interpolation} of lets), number, boolean, or list of those. */
    private fun value(e: Expr): Any = when (e) {
        is StringLit -> e.value
        is IntLit -> e.value
        is BoolLit -> e.value
        is StringTemplate -> e.parts.joinToString("") { if (it is Expr) value(it).toString() else it.toString() }
        is Variable -> values[e.name] ?: fail("Unknown value '${e.name}'${didYouMean(e.name, values.keys)}", e.pos)
        is ListLit -> e.items.map { value(it) }
        is Binary -> if (e.op.type == TokenType.PLUS) {
            val l = value(e.left)
            val r = value(e.right)
            if (l is String || r is String) "$l$r" else if (l is Long && r is Long) l + r else fail("Can't add these", e.pos)
        } else fail("build.zyn only has plain values (and + to join strings)", e.pos)
        else -> fail("build.zyn only has plain values: strings, numbers, true/false and lists", e.pos)
    }

    companion object {
        val BLOCKS = listOf("project", "repositories", "dependencies")
        val PROJECT_PROPERTIES = listOf("name", "version", "main", "group")
        val REPOSITORY_FUNCTIONS = listOf("mavenCentral", "mavenLocal", "maven")
    }
}

/** Words Java doesn't allow as parts of a package name. */
val JAVA_KEYWORDS = setOf(
    "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "const", "continue", "default",
    "do", "double", "else", "enum", "extends", "final", "finally", "float", "for", "goto", "if", "implements", "import",
    "instanceof", "int", "interface", "long", "native", "new", "package", "private", "protected", "public", "return",
    "short", "static", "strictfp", "super", "switch", "synchronized", "this", "throw", "throws", "transient", "try",
    "void", "volatile", "while", "true", "false", "null", "_",
)
