package zyn

import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream
import kotlin.system.exitProcess

const val ZYN_VERSION = "0.1.0"
private const val MAX_ERRORS = 10

object Zyn {
    /** Runs Zyn source code. Returns 0 on success, or an exit code on error. */
    fun run(
        source: String,
        file: String = "<input>",
        output: (String) -> Unit = { print(it) },
        errors: (String) -> Unit = { System.err.println(it) },
    ): Int {
        var exitCode = 0
        // Each Zyn call uses many JVM stack frames, so run on a thread with a large stack.
        val thread = Thread(null, {
            exitCode = try {
                val tokens = Lexer(source).tokenize()
                val program = Parser(tokens).parseProgram()
                val prelude = preludeProgram()
                val typeErrors = Checker().check(program, prelude)
                if (typeErrors.isNotEmpty()) {
                    val shown = typeErrors.take(MAX_ERRORS)
                    errors(shown.joinToString("\n\n") { formatError(it, source, file) })
                    if (typeErrors.size > MAX_ERRORS) errors("\n... and ${typeErrors.size - MAX_ERRORS} more errors")
                    65
                } else {
                    Interpreter(output).run(program, prelude)
                    0
                }
            } catch (e: ZynError) {
                errors(formatError(e, source, file))
                if (e.kind == "Runtime error" || e.kind == "Panic") 70 else 65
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
}

private const val USAGE = """Zyn $ZYN_VERSION

Usage:
  zyn run <file.zyn>    Run a Zyn program
  zyn <file.zyn>        Same as 'zyn run'
  zyn --version         Show the version"""

fun main(args: Array<String>) {
    // Always print UTF-8, whatever the system's default encoding is
    System.setOut(PrintStream(FileOutputStream(FileDescriptor.out), true, Charsets.UTF_8))
    System.setErr(PrintStream(FileOutputStream(FileDescriptor.err), true, Charsets.UTF_8))
    val code = when {
        args.isEmpty() || args[0] in setOf("-h", "--help", "help") -> { println(USAGE); 0 }
        args[0] in setOf("-v", "--version") -> { println("zyn $ZYN_VERSION"); 0 }
        args[0] == "run" && args.size == 2 -> runFile(args[1])
        args.size == 1 && args[0].endsWith(".zyn") -> runFile(args[0])
        else -> { System.err.println(USAGE); 64 }
    }
    System.out.flush()
    exitProcess(code)
}

private fun runFile(path: String): Int {
    val file = File(path)
    if (!file.isFile) {
        System.err.println("Error: file not found: $path")
        return 66
    }
    return Zyn.run(file.readText(Charsets.UTF_8), file.name)
}
