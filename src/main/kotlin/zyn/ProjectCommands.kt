package zyn

import java.io.File

/** The folder commands run in: where `zyn run` looks for a project. (Tests change it; the JVM's can't be.) */
var currentDir: File = File(".")

/** Ends a command with an exit code, after it printed why. */
class CliExit(val code: Int) : Exception()

/**
 * Where a command runs: inside a project (a build.zyn here or in a folder above) or not, and the
 * project's dependencies. Outside a project, Zyn works on single files as it always has.
 */
class Workspace(val project: Project?, val classpaths: Classpaths?) {
    /** The module loader for running, testing or building [file], with [extra] jars from --classpath. */
    fun loader(file: File, extra: List<File>, test: Boolean = false, onlyTest: String? = null): ModuleLoader {
        val root = project?.importRoot(file) ?: file.absoluteFile.parentFile
        val cp = classpaths
        val compile = extra + (if (test) cp?.test else cp?.compile).orEmpty()
        val runtime = extra + (if (test) cp?.test else cp?.runtime).orEmpty()
        return ModuleLoader(root, classpath = compile.distinct(), runtimeClasspath = runtime.distinct(), jvmPackage = project?.jvmPackage ?: "", onlyTest = onlyTest)
    }

    /** How to show [file] in messages: relative to the current folder, if it's inside it, or in full. */
    fun display(file: File): String = shortPath(file)

    companion object {
        /** The workspace around [start] (a file or folder). Errors in build.zyn are printed, and end the command. */
        fun at(start: File, offline: Boolean = false): Workspace {
            val dir = Project.findDir(start) ?: return Workspace(null, null)
            val buildFile = File(dir, Project.BUILD_FILE).absoluteFile.normalize()
            val text = buildFile.readText(Charsets.UTF_8)
            return try {
                val project = Project.read(dir, text)
                Workspace(project, Dependencies.classpaths(project, offline) { System.err.println(it) })
            } catch (e: ZynError) {
                printBuildError(e, buildFile, text)
                throw CliExit(if (e.kind == "Dependency error") 69 else 65)
            }
        }
    }
}

/** An error in build.zyn, or with its dependencies (which may have no position). */
fun printBuildError(e: ZynError, buildFile: File, text: String) {
    if (e.pos == null) System.err.println("${e.kind}: ${e.message}")
    else System.err.println(formatError(e, mapOf(Project.BUILD_FILE to text), Project.BUILD_FILE).replace("--> ${Project.BUILD_FILE}:", "--> ${shortPath(buildFile)}:"))
}

/** [file] relative to the current folder if it's inside it, or else in full. */
fun shortPath(file: File): String {
    val f = file.absoluteFile.normalize()
    val rel = f.relativeToOrNull(currentDir.absoluteFile.normalize())?.path
    return if (rel == null || rel.startsWith("..") || rel.isEmpty()) f.path else rel
}

/** `zyn init [name]`: a new project, in a new folder [name] or in the current folder. */
fun initProject(args: List<String>): Int {
    if (args.size > 1 || args.any { it.startsWith("-") }) {
        System.err.println("Usage: zyn init [name]   (makes the project in a new folder <name>, or in this folder)")
        return 64
    }
    val dir = (if (args.isEmpty()) currentDir else File(args[0]).let { if (it.isAbsolute) it else File(currentDir, args[0]) }).absoluteFile.normalize()
    val name = dir.name.replace(Regex("[^A-Za-z0-9_.\\-]"), "-").ifEmpty { "app" }
    if (File(dir, Project.BUILD_FILE).exists()) {
        System.err.println("Error: there's already a project here: ${File(dir, Project.BUILD_FILE).path}")
        return 73
    }
    if (dir.isFile) {
        System.err.println("Error: ${dir.path} is a file")
        return 73
    }
    dir.mkdirs()
    File(dir, Project.BUILD_FILE).writeText(
        """
        |project {
        |    name = "$name"
        |    version = "0.1.0"
        |}
        |
        |repositories {
        |    mavenCentral()
        |}
        |
        |dependencies {
        |    // implementation("com.google.code.gson:gson:2.11.0")
        |}
        |""".trimMargin(),
    )
    val main = File(dir, "src/main.zyn")
    if (!main.exists()) {
        main.parentFile.mkdirs()
        main.writeText(
            """
            |fn greeting(name: String): String = "Hello, {name}!"
            |
            |fn main() {
            |    println(greeting("$name"))
            |}
            |
            |test "greeting" {
            |    assertEq(greeting("Zyn"), "Hello, Zyn!")
            |}
            |""".trimMargin(),
        )
    }
    val ignore = File(dir, ".gitignore")
    val ignored = if (ignore.isFile) ignore.readLines().map { it.trim() } else emptyList()
    if ("build/" !in ignored && "build" !in ignored && "/build" !in ignored && "/build/" !in ignored) {
        ignore.appendText((if (ignore.isFile && !ignore.readText().endsWith("\n") && ignore.length() > 0) "\n" else "") + "build/\n")
    }
    val where = if (args.isEmpty()) "" else "cd ${args[0]}\n  "
    println("Made the project '$name' in ${dir.path}:")
    println("  build.zyn       the project and its dependencies")
    println("  src/main.zyn    the program")
    println()
    println("Next:\n  ${where}zyn run\n  zyn test\n  zyn build")
    return 0
}

/**
 * `zyn test` in a project: the tests of every source file. Each file's tests run as with `zyn test file.zyn`,
 * then the totals. [run] runs one file's tests, given its loader and name, and returns the exit code.
 */
fun testProject(
    ws: Workspace,
    extra: List<File>,
    onlyTest: String? = null,
    run: (file: File, source: String, loader: ModuleLoader, output: (String) -> Unit) -> Int,
): Int {
    val project = ws.project!!
    val files = project.sourceFiles().filter { hasTests(it.readText(Charsets.UTF_8), onlyTest) }
    if (files.isEmpty()) {
        if (onlyTest != null) {
            System.err.println("Error: no test named \"$onlyTest\" in ${ws.display(project.sourceDir)}")
            return 1
        }
        println("No tests in ${ws.display(project.sourceDir)}. Add some with: test \"name\" { ... }")
        return 0
    }
    var passed = 0
    var failed = 0
    var worst = 0
    val summary = Regex("""^(\d+) passed, (\d+) failed$""")
    for ((i, file) in files.withIndex()) {
        if (i > 0) println()
        var blank = false
        val output: (String) -> Unit = { text ->
            // Each file's totals are added up and shown once, at the end
            for (line in text.split('\n').let { if (text.endsWith("\n")) it.dropLast(1) else it }) {
                val m = summary.matchEntire(line.trim())
                when {
                    m != null -> {
                        passed += m.groupValues[1].toInt()
                        failed += m.groupValues[2].toInt()
                        blank = false
                    }
                    line.isBlank() -> blank = true
                    else -> {
                        if (blank) println()
                        blank = false
                        println(line.replace("in ${file.name}", "in ${ws.display(file)}"))
                    }
                }
            }
            System.out.flush()
        }
        val code = run(file, file.readText(Charsets.UTF_8), ws.loader(file, extra, test = true, onlyTest = onlyTest), output)
        if (code != 0 && code != 1) worst = maxOf(worst, code)
    }
    println("\n$passed passed, $failed failed" + if (files.size > 1) " (in ${files.size} files)" else "")
    return if (worst != 0) worst else if (failed > 0) 1 else 0
}

/** True if [source] has a test block, named [name] if given (or can't be parsed: then running it shows the error). */
private fun hasTests(source: String, name: String? = null): Boolean = try {
    Parser(Lexer(source).tokenize()).parseProgram().any { it is TestDecl && (name == null || it.name == name) }
} catch (e: ZynError) {
    true
}

/** `zyn deps`: resolves the project's dependencies (rewriting zyn.lock) and shows them as trees. */
fun showDependencies(args: List<String>): Int {
    val update = "--update" in args
    val offline = "--offline" in args
    args.firstOrNull { it != "--update" && it != "--offline" }?.let {
        System.err.println("Usage: zyn deps [--update] [--offline]")
        return 64
    }
    val dir = Project.findDir(currentDir) ?: run {
        System.err.println("Error: there's no build.zyn here or in the folders above, so there are no dependencies to show")
        return 64
    }
    val buildFile = File(dir, Project.BUILD_FILE).absoluteFile.normalize()
    val text = buildFile.readText(Charsets.UTF_8)
    try {
        val project = Project.read(dir, text)
        val root = if (project.dependencies.none { it.coordinates != null }) null else {
            val resolution = Maven.resolve(project, offline, update) { System.err.println(it) }
            Lock(Dependencies.inputKey(project), resolution.artifacts).write(project.lockFile)
            resolution.root
        }
        var first = true
        for (kind in DependencyKind.entries) {
            val ofKind = project.dependencies.filter { it.kind == kind }
            if (ofKind.isEmpty()) continue
            if (!first) println()
            first = false
            println("${kind.word}: ${kind.description}")
            val nodes = root?.children.orEmpty().filter { it.dependency?.scope == Maven.scopeOf(kind) }
            print(Maven.tree(nodes))
            for (d in ofKind.filter { it.files != null }) d.files!!.forEach { println("files(\"$it\")") }
        }
        if (first) println("${project.name} has no dependencies. Add some to build.zyn, like:\n\ndependencies {\n    implementation(\"com.google.code.gson:gson:2.11.0\")\n}")
        return 0
    } catch (e: ZynError) {
        printBuildError(e, buildFile, text)
        return if (e.kind == "Dependency error") 69 else 65
    }
}

/**
 * `zyn fmt [--check] [files or folders...]`: formats .zyn files in place. Without files: the project's sources (and
 * build.zyn), or outside a project the .zyn files in this folder and below. Files with a syntax error are skipped
 * (and named). With --check nothing is written: the files that would change are listed, and the exit code is 1.
 */
fun formatFiles(args: List<String>): Int {
    val check = "--check" in args
    val targets = args.filter { it != "--check" }
    args.firstOrNull { it.startsWith("-") && it != "--check" }?.let {
        System.err.println("Usage: zyn fmt [--check] [files or folders...]")
        return 64
    }
    val files = if (targets.isNotEmpty()) {
        targets.flatMap { t ->
            val f = File(t).let { if (it.isAbsolute) it else File(currentDir, t) }
            when {
                f.isDirectory -> zynFilesIn(f)
                f.isFile -> listOf(f)
                else -> {
                    System.err.println("Error: not found: $t")
                    return 66
                }
            }
        }
    } else {
        val project = Project.findDir(currentDir)?.let { dir -> try { Project.load(dir) } catch (e: ZynError) { null } }
        project?.let { it.sourceFiles() + listOf(it.buildFile).filter { f -> f.isFile } } ?: zynFilesIn(currentDir)
    }
    var changed = 0
    var broken = 0
    for (f in files.distinct()) {
        val text = f.readText(Charsets.UTF_8)
        val formatted = try {
            Formatter.format(text, f.name)
        } catch (e: ZynError) {
            System.err.println("${shortPath(f)}: not formatted, it has a syntax error (line ${e.pos?.line ?: "?"}): ${e.message}")
            broken++
            continue
        }
        if (formatted == text) continue
        changed++
        if (check) println(shortPath(f)) else {
            f.writeText(formatted, Charsets.UTF_8)
            println("Formatted ${shortPath(f)}")
        }
    }
    if (check && changed > 0) System.err.println("$changed file${if (changed == 1) "" else "s"} not formatted. Run: zyn fmt")
    return if (check && changed > 0) 1 else if (broken > 0) 65 else 0
}

/** The .zyn files in [dir] and below, leaving out build output and hidden folders. */
private fun zynFilesIn(dir: File): List<File> = dir.walkTopDown()
    .onEnter { it == dir || (!it.name.startsWith(".") && it.name != "build" && it.name != "node_modules") }
    .filter { it.isFile && it.name.endsWith(".zyn") }
    .sortedBy { it.path }.toList()
