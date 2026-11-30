package zyn

import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream
import kotlin.system.exitProcess

const val ZYN_VERSION = "0.1.0"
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
            val sources = { mapOf(file to source) + loader.sources }
            exitCode = try {
                val program = Parser(Lexer(source, file = file).tokenize()).parseProgram()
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

private const val USAGE = """Zyn $ZYN_VERSION

Usage:
  zyn run <file.zyn> [args...]   Run a Zyn program; what comes after the file goes to the program
  zyn <file.zyn> [args...]       Same as 'zyn run'
  zyn test <file.zyn>    Run the program's test blocks
      --jvm                  (run and test) Compile to JVM bytecode first, instead of interpreting
      --native               (run and test) Compile to a native executable first (needs Zig)
  zyn repl               Type Zyn code and see results right away
  zyn lsp                Run the language server, for editors (it talks over stdin/stdout)
  zyn build <file.zyn>   Compile to a jar that 'java -jar' runs
      -o <file>              Where to write the result (default: next to the .zyn file)
      --no-runtime           Leave the Zyn runtime out of the jar
      --classpath <jars>     (run, test and build) Java libraries to use, separated by ':' (';' on Windows)
      --native               Build an executable that runs without Java (needs Zig)
      --target <system>      With --native: build for linux, windows, macos, linux-arm or macos-arm
  zyn --version          Show the version

Imports are looked up next to the file you run: 'import utils.text' loads utils/text.zyn, and
'import java.util.UUID' (when there's no such file) imports a Java class. A resources/ folder next to
the program goes into the jar as it is."""

fun main(args: Array<String>) {
    // Always print UTF-8, whatever the system's default encoding is
    System.setOut(PrintStream(FileOutputStream(FileDescriptor.out), true, Charsets.UTF_8))
    System.setErr(PrintStream(FileOutputStream(FileDescriptor.err), true, Charsets.UTF_8))
    val code = when {
        args.isEmpty() || args[0] in setOf("-h", "--help", "help") -> { println(USAGE); 0 }
        args[0] in setOf("-v", "--version") -> { println("zyn $ZYN_VERSION"); 0 }
        args[0] == "run" && args.size >= 2 -> runFile(args.drop(1), Mode.RUN)
        args[0] == "test" && args.size >= 2 -> runFile(args.drop(1), Mode.TEST)
        args[0] == "repl" && args.size == 1 -> runRepl()
        args[0] == "lsp" && args.size == 1 -> runLsp()
        args[0] == "build" && args.size >= 2 -> build(args.drop(1))
        args[0].endsWith(".zyn") -> runFile(args.toList(), Mode.RUN)
        else -> { System.err.println(USAGE); 64 }
    }
    System.out.flush()
    exitProcess(code)
}

private fun build(args: List<String>): Int {
    var input: String? = null
    var output: String? = null
    var includeRuntime = true
    var native = false
    var target: String? = null
    var classpath = emptyList<File>()
    var i = 0
    while (i < args.size) {
        when (val a = args[i]) {
            "-o" -> output = args.getOrNull(++i) ?: return usageError("-o needs a file name")
            "--classpath", "-cp" -> classpath = parseClasspath(args.getOrNull(++i) ?: return usageError("$a needs jars or folders")) ?: return 66
            "--no-runtime" -> includeRuntime = false
            "--native" -> native = true
            "--target" -> target = args.getOrNull(++i) ?: return usageError("--target needs a system, like windows")
            else -> if (input == null && a.endsWith(".zyn")) input = a else return usageError("Unexpected '$a'")
        }
        i++
    }
    val path = input ?: return usageError("Name the .zyn file to build")
    val file = File(path)
    if (!file.isFile) {
        System.err.println("Error: file not found: $path")
        return 66
    }
    if (target != null && !native) return usageError("--target only works with --native")
    val source = file.readText(Charsets.UTF_8)
    val loader = ModuleLoader(file.absoluteFile.parentFile, classpath = classpath)
    if (native) return buildNative(file, source, loader, output, target)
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
    val jar = File(output ?: File(file.absoluteFile.parentFile, file.nameWithoutExtension + ".jar").path)
    JarBuilder.write(jar, program, includeRuntime, File(file.absoluteFile.parentFile, "resources"))
    println("Built ${jar.path}")
    if (classpath.isEmpty()) {
        println("Run it with: java -jar ${jar.path}")
    } else {
        // The libraries aren't copied into the jar (a plugin's server provides them, for example)
        println("The Java libraries it uses aren't inside it. Run it with: java -cp ${jar.path}${File.pathSeparator}<the same classpath> ${program.mainClass.replace('/', '.')}")
    }
    return 0
}

private fun buildNative(file: File, source: String, loader: ModuleLoader, output: String?, target: String?): Int {
    val sources = { mapOf(file.name to source) + loader.sources }
    val (c, result) = try {
        compileToC(source, file.name, loader)
    } catch (e: ZynError) {
        System.err.println(formatError(e, sources(), file.name))
        return 65
    }
    if (result.warnings.isNotEmpty()) System.err.println(result.warnings.joinToString("\n\n") { formatError(it, sources(), file.name) } + "\n")
    if (c == null) {
        System.err.println(result.typeErrors.take(10).joinToString("\n\n") { formatError(it, sources(), file.name) })
        return 65
    }
    val defaultName = file.nameWithoutExtension + if (NativeBuild.isWindows(target)) ".exe" else ""
    val exe = File(output ?: File(file.absoluteFile.parentFile, defaultName).path).absoluteFile
    val buildDir = File(System.getProperty("java.io.tmpdir"), "zyn-build-${file.nameWithoutExtension}-${ProcessHandle.current().pid()}")
    try {
        NativeBuild.compile(c, buildDir, exe, target)?.let { problem ->
            System.err.println(problem)
            return if (NativeBuild.NO_ZIG in problem) 69 else 71
        }
    } finally {
        buildDir.deleteRecursively()
    }
    println("Built ${exe.path}" + (target?.let { " for $it" } ?: ""))
    return 0
}

private fun usageError(message: String): Int {
    System.err.println("Error: $message\n\n$USAGE")
    return 64
}

private fun runRepl(): Int {
    val thread = Thread(null, {
        Repl(readLine = { readlnOrNull() }, output = { print(it); System.out.flush() }).run()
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
    var i = 0
    while (i < args.size) {
        val a = args[i]
        when {
            a == "--jvm" || a == "--native" -> backend = a.removePrefix("--")
            a == "--classpath" || a == "-cp" -> classpath = parseClasspath(args.getOrNull(++i) ?: return usageError("$a needs jars or folders")) ?: return 66
            a.endsWith(".zyn") -> {
                // Everything after the file is the program's: zyn run app.zyn --verbose input.txt
                path = a
                programArgs = args.drop(i + 1)
                break
            }
            else -> return usageError("Unexpected '$a' (options for zyn go before the .zyn file; what comes after it goes to the program)")
        }
        i++
    }
    val file = File(path ?: return usageError("Name the .zyn file to ${if (mode == Mode.TEST) "test" else "run"}"))
    if (!file.isFile) {
        System.err.println("Error: file not found: $path")
        return 66
    }
    val loader = ModuleLoader(file.absoluteFile.parentFile, classpath = classpath)
    val source = file.readText(Charsets.UTF_8)
    // Compiled programs know only the line of an error: show that line of code, like the interpreter does
    val sources = { mapOf(file.name to source) + loader.sources }
    val out: (String) -> Unit = { print(withCodeLines(it, sources())); System.out.flush() }
    val err: (String) -> Unit = { System.err.println(withCodeLines(it, sources()).trimEnd('\n')) }
    return when (backend) {
        "jvm" -> runCompiled(source, file.name, out, err, loader, mode, programArgs)
        "native" -> runNative(source, file.name, out, err, loader, mode, programArgs = programArgs)
        else -> Zyn.run(source, file.name, mode = mode, loader = loader, args = programArgs)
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
