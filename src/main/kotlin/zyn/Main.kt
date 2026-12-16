package zyn

import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream
import kotlin.system.exitProcess

/** Zyn's version, from lib/version.txt. */
val ZYN_VERSION: String = libText("version.txt").trim()
private const val MAX_ERRORS = 10

enum class Mode { RUN, TEST }

object Zyn {
    /**
     * Runs (or tests) Zyn source code. Returns 0 on success, or an exit code on error:
     * 1 failed tests, 65 errors found before running, 70 errors while running, 71 a bug in Zyn.
     * [loader] finds imported files; by default there are none.
     */
    fun run(
        source: String,
        file: String = "<input>",
        output: (String) -> Unit = { print(it) },
        errors: (String) -> Unit = { System.err.println(it) },
        mode: Mode = Mode.RUN,
        loader: ModuleLoader = ModuleLoader(null),
        /** The program's command-line arguments: args() and fn main(args: List<String>) get them. */
        args: List<String> = emptyList(),
    ): Int {
        var exitCode = 0
        // Each Zyn call uses many JVM stack frames, so run on a thread with a large stack.
        val thread = Thread(null, {
            val sources = { mapOf(file to source, PRELUDE_FILE to PRELUDE) + loader.sources }
            exitCode = try {
                val program = Parser(Lexer(source, file = file).tokenize()).parseProgram().onlyTest(loader.onlyTest)
                val prelude = preludeProgram()
                val checker = Checker(loader)
                val typeErrors = checker.check(program, prelude)
                if (typeErrors.isEmpty() && checker.warnings.isNotEmpty()) {
                    val sorted = checker.warnings.distinctBy { it.pos to it.message }
                        .sortedWith(compareBy({ it.pos?.file }, { it.pos?.line }, { it.pos?.col }))
                    errors(sorted.joinToString("\n\n") { formatError(it, sources(), file) } + "\n")
                }
                when {
                    typeErrors.isNotEmpty() -> {
                        val shown = typeErrors.take(MAX_ERRORS)
                        errors(shown.joinToString("\n\n") { formatError(it, sources(), file) })
                        if (typeErrors.size > MAX_ERRORS) errors("\n... and ${typeErrors.size - MAX_ERRORS} more errors")
                        65
                    }
                    // Java classes are used through the JVM compiler: the program is compiled, then run
                    checker.usesJava -> runCompiled(source, file, output, errors, loader, mode, args)
                    mode == Mode.TEST -> runTests(program, prelude, file, output, loader, sources, args)
                    else -> {
                        Interpreter(output, loader).also { it.programArgs = args }.run(program, prelude)
                        0
                    }
                }
            } catch (e: ProgramExit) {
                e.code
            } catch (e: ZynError) {
                errors(formatError(e, sources(), file))
                if (e.kind == "Runtime error" || e.kind == "Panic" || e.kind == "Assertion failed") 70 else 65
            } catch (e: StackOverflowError) {
                errors("Runtime error: Stack overflow. Is there a recursion without an end?")
                70
            } catch (e: Throwable) {
                // A bug in Zyn itself, not in the program
                errors("Internal error in Zyn: $e\n" + e.stackTrace.take(8).joinToString("\n") { "    at $it" })
                71
            }
        }, "zyn-main", 1L shl 30)
        thread.start()
        thread.join()
        return exitCode
    }

    private fun runTests(
        program: List<Stmt>,
        prelude: List<Stmt>,
        file: String,
        output: (String) -> Unit,
        loader: ModuleLoader,
        sources: () -> Map<String, String>,
        args: List<String>,
    ): Int {
        val results = Interpreter(output, loader).also { it.programArgs = args }.runTests(program, prelude)
        if (results.isEmpty()) {
            output("No tests in $file. Add some with: test \"name\" { ... }\n")
            return 0
        }
        output("Running ${results.size} test${if (results.size == 1) "" else "s"} in $file\n")
        for (r in results) {
            if (r.error == null) {
                output("  ✓ ${r.name}\n")
            } else {
                output("  ✗ ${r.name}\n")
                output(formatError(r.error, sources(), file).prependIndent("      ") + "\n")
            }
        }
        val failed = results.count { it.error != null }
        output("\n${results.size - failed} passed, $failed failed\n")
        return if (failed == 0) 0 else 1
    }
}

private val USAGE = """Zyn $ZYN_VERSION

Usage:
  zyn run <file.zyn> [args...]   Run a Zyn program; what comes after the file goes to the program
  zyn <file.zyn> [args...]       Same as 'zyn run'
  zyn test <file.zyn>    Run the program's test blocks
      --only "name"          (test) Run only the test with this name
  zyn init [name]        Make a project: a build.zyn (with its dependencies) and src/main.zyn
  In a project (a folder with a build.zyn, or below one), leave out the file:
      zyn run [args...]      Run the project's main file
      zyn test               Run the tests of every file in the project
      zyn build              Build the project's jar into build/
      zyn deps               Show the project's dependencies (--update: resolve them again)
      --offline              (run, test, build, deps) Don't download anything
      --jvm                  (run and test) Compile to JVM bytecode first, instead of interpreting
      --native               (run and test) Compile to a native executable first (needs Zig)
  zyn fmt [files...]     Format .zyn files in Zyn's style (in a project without files: all of it)
      --check                Only list the files that aren't formatted (exit code 1 if there are any)
  zyn repl               Type Zyn code and see results right away
  zyn lsp                Run the language server, for editors (it talks over stdin/stdout)
  zyn build <file.zyn>   Compile to a jar that 'java -jar' runs
      -o <file>              Where to write the result (default: next to the .zyn file)
      --no-runtime           Leave the Zyn runtime out of the jar
      --classpath <jars>     (run, test and build) Java libraries to use, separated by ':' (';' on Windows)
      --native               Build an executable that runs without Java (needs Zig)
      --target <system>      With --native: build for linux, windows, macos, linux-arm or macos-arm
  zyn --version          Show the version

Outside a project, imports are looked up next to the file you run: 'import utils.text' loads utils/text.zyn, and
'import java.util.UUID' (when there's no such file) imports a Java class. A resources/ folder next to
the program goes into the jar as it is."""

fun main(args: Array<String>) {
    // Always print UTF-8, whatever the system's default encoding is
    System.setOut(PrintStream(FileOutputStream(FileDescriptor.out), true, Charsets.UTF_8))
    System.setErr(PrintStream(FileOutputStream(FileDescriptor.err), true, Charsets.UTF_8))
    val code = runCli(args.toList())
    System.out.flush()
    exitProcess(code)
}

/** Runs a zyn command and returns its exit code. */
fun runCli(args: List<String>): Int {
    return when {
        args.isEmpty() || args[0] in setOf("-h", "--help", "help") -> { println(USAGE); 0 }
        args[0] in setOf("-v", "--version") -> { println("zyn $ZYN_VERSION"); 0 }
        args[0] == "run" -> runFile(args.drop(1), Mode.RUN)
        args[0] == "test" -> runFile(args.drop(1), Mode.TEST)
        args[0] == "init" -> initProject(args.drop(1))
        args[0] == "deps" -> showDependencies(args.drop(1))
        args[0] == "fmt" -> formatFiles(args.drop(1))
        args[0] == "repl" && args.size == 1 -> runRepl()
        args[0] == "lsp" && args.size == 1 -> runLsp()
        args[0] == "build" -> build(args.drop(1))
        args[0].endsWith(".zyn") -> runFile(args, Mode.RUN)
        else -> { System.err.println(USAGE); 64 }
    }
}

private fun build(args: List<String>): Int {
    var input: String? = null
    var output: String? = null
    var includeRuntime = true
    var native = false
    var target: String? = null
    var classpath = emptyList<File>()
    var offline = false
    var i = 0
    while (i < args.size) {
        when (val a = args[i]) {
            "-o" -> output = args.getOrNull(++i) ?: return usageError("-o needs a file name")
            "--classpath", "-cp" -> classpath = parseClasspath(args.getOrNull(++i) ?: return usageError("$a needs jars or folders")) ?: return 66
            "--no-runtime" -> includeRuntime = false
            "--offline" -> offline = true
            "--native" -> native = true
            "--target" -> target = args.getOrNull(++i) ?: return usageError("--target needs a system, like windows")
            else -> if (input == null && a.endsWith(".zyn")) input = a else return usageError("Unexpected '$a'")
        }
        i++
    }
    if (target != null && !native) return usageError("--target only works with --native")
    val ws = try { Workspace.at(input?.let { File(it) } ?: currentDir, offline) } catch (e: CliExit) { return e.code }
    val project = ws.project
    val file = if (input != null) File(input) else project?.mainFile ?: return noProject("build")
    if (!file.isFile) {
        System.err.println("Error: file not found: ${ws.display(file)}")
        return 66
    }
    val source = file.readText(Charsets.UTF_8)
    val loader = ws.loader(file, classpath)
    // A project's main builds to build/<name>-<version>.jar; another file of a project to build/<file>.jar
    val outputBase = when {
        project == null -> File(file.absoluteFile.parentFile, file.nameWithoutExtension).path
        input == null -> File(project.outputDir, if (native) project.name else "${project.name}-${project.version}").path
        else -> File(project.outputDir, file.nameWithoutExtension).path
    }
    if (native) return buildNative(file, source, loader, output, target, outputBase)
    val result = try {
        compileSource(source, file.name, loader)
    } catch (e: ZynError) {
        System.err.println(formatError(e, mapOf(file.name to source) + loader.sources, file.name))
        return 65
    }
    val sources = mapOf(file.name to source) + loader.sources
    if (result.warnings.isNotEmpty()) System.err.println(result.warnings.joinToString("\n\n") { formatError(it, sources, file.name) } + "\n")
    val program = result.program ?: run {
        System.err.println(result.typeErrors.take(10).joinToString("\n\n") { formatError(it, sources, file.name) })
        return 65
    }
    val jar = File(output ?: "$outputBase.jar")
    // A project's implementation libraries go inside the jar; --classpath and compileOnly ones don't
    val bundled = ws.classpaths?.bundle.orEmpty()
    val duplicates = JarBuilder.write(jar, program, includeRuntime, project?.resourcesDir ?: File(file.absoluteFile.parentFile, "resources"), bundled)
    if (duplicates.isNotEmpty()) {
        System.err.println("Warning: ${duplicates.size} classes are in more than one library; the jar has the first library's: " +
            duplicates.take(3).joinToString { it.removeSuffix(".class").replace('/', '.') } + if (duplicates.size > 3) ", ..." else "")
    }
    println("Built ${ws.display(jar)}" + if (bundled.isNotEmpty()) " (with ${bundled.size} ${if (bundled.size == 1) "library" else "libraries"} inside)" else "")
    val outside = loader.classpath.filter { it !in bundled }
    when {
        outside.isEmpty() -> println("Run it with: java -jar ${ws.display(jar)}")
        project != null && classpath.isEmpty() ->
            // compileOnly libraries: whatever runs the jar provides them (a plugin's server, for example)
            println("Its compileOnly libraries aren't inside it: whatever runs it must provide them.")
        else -> println("The --classpath libraries aren't inside it. Run it with: java -cp ${ws.display(jar)}${File.pathSeparator}<the same classpath> ${program.mainClass.replace('/', '.')}")
    }
    return 0
}

private fun buildNative(file: File, source: String, loader: ModuleLoader, output: String?, target: String?, outputBase: String): Int {
    // The Zyn-written compiler makes the C, when it can find the program's imports the way the loader does
    val sameFolder = loader.folder?.canonicalFile == file.absoluteFile.parentFile.canonicalFile
    val selfHosted = if (SelfHosted.enabled() && sameFolder) selfHostedC(file, source, loader) else null
    if (selfHosted != null && selfHosted.second != 0) return selfHosted.second
    val c = selfHosted?.first ?: (kotlinC(file, source, loader) ?: return 65)
    val exe = File(output ?: (outputBase + if (NativeBuild.isWindows(target)) ".exe" else "")).absoluteFile
    exe.parentFile.mkdirs()
    val buildDir = File(System.getProperty("java.io.tmpdir"), "zyn-build-${file.nameWithoutExtension}-${ProcessHandle.current().pid()}")
    try {
        NativeBuild.compile(c, buildDir, exe, target)?.let { problem ->
            System.err.println(problem)
            return if (NativeBuild.NO_ZIG in problem) 69 else 71
        }
    } finally {
        buildDir.deleteRecursively()
    }
    println("Built ${shortPath(exe)}" + (target?.let { " for $it" } ?: ""))
    return 0
}

/**
 * The C for a program from the Zyn-written compiler (see SelfHosted.kt): (C, 0), or (null, exit code) after showing
 * why it failed, or null if that compiler can't be used, so the built-in one should be.
 */
private fun selfHostedC(file: File, source: String, loader: ModuleLoader): Pair<String?, Int>? {
    val (compiler, problem) = SelfHosted.compiler { System.err.println(it) }
    if (compiler == null) {
        System.err.println("Note: Zyn's native compiler couldn't be built, so the built-in one is used. $problem\n")
        return null
    }
    val out = SelfHosted.compileToC(compiler, file, testMode = false)
    when (out.exitCode) {
        0 -> {
            System.err.print(out.errors) // warnings
            return out.c to 0
        }
        65 -> {
            // A program that uses Java classes: say so, as the built-in compiler does
            try {
                compileToC(source, file.name, loader)
            } catch (e: ZynError) {
                if (e.message.startsWith("Native programs can't use Java")) {
                    System.err.println(formatError(e, mapOf(file.name to source) + loader.sources, file.name))
                    return null to 65
                }
            }
            System.err.print(out.errors)
            return null to 65
        }
        else -> {
            System.err.println("Note: Zyn's native compiler failed (exit code ${out.exitCode}; this is a bug in Zyn, please report it), so the built-in one is used.\n" + out.errors)
            return null
        }
    }
}

/** The C for a program from the built-in compiler (NativeCompiler), or null after showing its errors. */
private fun kotlinC(file: File, source: String, loader: ModuleLoader): String? {
    val sources = { mapOf(file.name to source) + loader.sources }
    val (c, result) = try {
        compileToC(source, file.name, loader)
    } catch (e: ZynError) {
        System.err.println(formatError(e, sources(), file.name))
        return null
    }
    if (result.warnings.isNotEmpty()) System.err.println(result.warnings.joinToString("\n\n") { formatError(it, sources(), file.name) } + "\n")
    if (c == null) System.err.println(result.typeErrors.take(10).joinToString("\n\n") { formatError(it, sources(), file.name) })
    return c
}

private fun usageError(message: String): Int {
    System.err.println("Error: $message\n\n$USAGE")
    return 64
}

private fun runRepl(): Int {
    val thread = Thread(null, {
        Repl(readLine = { zyn.runtime.Std.fn_readLine() as String? }, output = { print(it); System.out.flush() }).run()
    }, "zyn-repl", 1L shl 30)
    thread.start()
    thread.join()
    return 0
}

/** zyn run / zyn test, with the interpreter, or compiled with --jvm or --native. */
private fun runFile(args: List<String>, mode: Mode): Int {
    var path: String? = null
    var backend = "interpreter"
    var classpath = emptyList<File>()
    var programArgs = emptyList<String>()
    var offline = false
    var onlyTest: String? = null
    var i = 0
    while (i < args.size) {
        val a = args[i]
        when {
            a == "--jvm" || a == "--native" -> backend = a.removePrefix("--")
            a == "--offline" -> offline = true
            a == "--only" -> {
                if (mode != Mode.TEST) return usageError("--only is for zyn test: zyn test --only \"test name\" app.zyn")
                onlyTest = args.getOrNull(++i) ?: return usageError("--only needs a test's name")
            }
            a == "--classpath" || a == "-cp" -> classpath = parseClasspath(args.getOrNull(++i) ?: return usageError("$a needs jars or folders")) ?: return 66
            a == "--" -> {
                // zyn run -- --verbose: in a project, arguments for the program that look like options
                programArgs = args.drop(i + 1)
                break
            }
            a.endsWith(".zyn") -> {
                // Everything after the file is the program's: zyn run app.zyn --verbose input.txt
                path = a
                programArgs = args.drop(i + 1)
                break
            }
            a.startsWith("-") -> return usageError("Unknown option '$a' (options for zyn go before the .zyn file; what comes after it goes to the program)")
            else -> {
                // In a project: zyn run input.txt passes input.txt to the project's main
                programArgs = args.drop(i)
                break
            }
        }
        i++
    }
    val ws = try { Workspace.at(path?.let { File(it) } ?: currentDir, offline) } catch (e: CliExit) { return e.code }
    val project = ws.project
    if (path == null && project == null) {
        if (programArgs.isNotEmpty()) return usageError("Unexpected '${programArgs.first()}': name the .zyn file to ${if (mode == Mode.TEST) "test" else "run"}")
        return noProject(if (mode == Mode.TEST) "test" else "run")
    }
    if (path == null && mode == Mode.TEST) {
        if (programArgs.isNotEmpty()) return usageError("zyn test takes no arguments for the program")
        return testProject(ws, classpath, onlyTest) { file, source, loader, output ->
            runOne(file, source, loader, backend, mode, programArgs, output)
        }
    }
    val file = if (path != null) File(path) else project!!.mainFile
    if (!file.isFile) {
        System.err.println("Error: file not found: ${ws.display(file)}" + if (path == null) " (the project's main, set in build.zyn)" else "")
        return 66
    }
    val loader = ws.loader(file, classpath, test = mode == Mode.TEST, onlyTest = onlyTest)
    val source = file.readText(Charsets.UTF_8)
    if (onlyTest != null) {
        // A test that isn't there: say so (the file is checked as usual otherwise)
        val names = try { Parser(Lexer(source, file = file.name).tokenize()).parseProgram().filterIsInstance<TestDecl>().map { it.name } } catch (e: ZynError) { null }
        if (names != null && onlyTest !in names) {
            System.err.println("Error: ${ws.display(file)} has no test named \"$onlyTest\"" +
                if (names.isEmpty()) "" else ". Its tests: " + names.joinToString { "\"$it\"" })
            return 1
        }
    }
    return runOne(file, source, loader, backend, mode, programArgs) { print(it); System.out.flush() }
}

/** "zyn build" outside a project, without a file. */
private fun noProject(command: String): Int {
    System.err.println("Error: there's no build.zyn here or in the folders above, so there's no project to $command.\n" +
        "Name a file (zyn $command app.zyn), or make a project with: zyn init")
    return 64
}

/** Runs or tests one file with [backend] (interpreter, jvm or native). */
private fun runOne(file: File, source: String, loader: ModuleLoader, backend: String, mode: Mode, programArgs: List<String>, print: (String) -> Unit): Int {
    // Compiled programs know only the line of an error: show that line of code, like the interpreter does
    val sources = { mapOf(file.name to source) + loader.sources }
    val out: (String) -> Unit = { print(withCodeLines(it, sources())) }
    val err: (String) -> Unit = { System.err.println(withCodeLines(it, sources()).trimEnd('\n')) }
    return when (backend) {
        "jvm" -> runCompiled(source, file.name, out, err, loader, mode, programArgs)
        "native" -> runNative(source, file.name, out, err, loader, mode, programArgs = programArgs)
        else -> Zyn.run(source, file.name, output = print, mode = mode, loader = loader, args = programArgs)
    }
}

/** After each "  --> file.zyn:12" line in [text], adds that line of code. */
fun withCodeLines(text: String, sources: Map<String, String>): String {
    val location = Regex("""^(\s*)--> (.+\.zyn):(\d+)$""")
    return text.split('\n').joinToString("\n") { line ->
        val m = location.matchEntire(line) ?: return@joinToString line
        val (indent, file, n) = m.destructured
        val code = sources[file]?.lines()?.getOrNull(n.toInt() - 1) ?: return@joinToString line
        val gutter = " ".repeat(n.length)
        "$line\n$indent$gutter |\n$indent$n | $code"
    }
}

/** --classpath for the CLI: prints an error and returns null if an entry doesn't exist. */
private fun parseClasspath(text: String): List<File>? {
    val (files, missing) = expandClasspath(text)
    missing.firstOrNull()?.let {
        System.err.println("Error: classpath entry not found: ${it.path}")
        return null
    }
    return files
}

/** zyn lsp: the language server. Only protocol messages may go to stdout, so everything else goes to stderr. */
private fun runLsp(): Int {
    val protocolOut = FileOutputStream(FileDescriptor.out)
    System.setOut(System.err)
    var code = 0
    val thread = Thread(null, { code = runLanguageServer(System.`in`, protocolOut) }, "zyn-lsp", 1L shl 29)
    thread.start()
    thread.join()
    return code
}
