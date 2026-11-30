package zyn

/**
 * The REPL (Read, Eval, Print, Loop): type Zyn code and see the result right away.
 *
 *   zyn> let x = 5
 *   zyn> x * 2
 *   10
 *
 * Each entry is checked and run on top of the earlier ones, so names can be redefined.
 * An entry continues on the next line while it's unfinished (an open bracket, or a line ending with an operator).
 */
class Repl(
    private val readLine: () -> String?,
    private val output: (String) -> Unit,
) {
    private val prelude = preludeProgram()
    private var checker = Checker()
    private var interpreter = Interpreter(output)

    private val help = """
        Type Zyn code and press Enter. Unfinished code continues on the next line (press Enter on an empty line to stop).
          :help    Show this help
          :reset   Forget everything defined so far
          :quit    Leave (or press Ctrl+D)
    """.trimIndent()

    fun run() {
        output("Zyn $ZYN_VERSION. Type :help for help, :quit to leave.\n")
        reset()
        while (true) {
            output("zyn> ")
            val line = readLine() ?: break
            when (line.trim()) {
                "" -> continue
                ":quit", ":q", ":exit" -> break
                ":help", ":h" -> { output(help + "\n"); continue }
                ":reset" -> { reset(); output("Everything was forgotten.\n"); continue }
            }
            if (line.trim().startsWith(":")) {
                output("Unknown command ${line.trim()}. Type :help to see the commands.\n")
                continue
            }
            var source = line
            while (unfinished(source)) {
                output("...> ")
                val next = readLine() ?: break
                if (next.isBlank()) break
                source += "\n" + next
            }
            evaluate(source)
        }
        output("\n")
    }

    private fun reset() {
        checker = Checker()
        interpreter = Interpreter(output)
        checker.startSession(prelude)
        interpreter.startSession(prelude)
    }

    /** Checks, runs and shows one entry. */
    fun evaluate(source: String) {
        val program = try {
            Parser(Lexer(source, file = FILE).tokenize()).parseProgram()
        } catch (e: ZynError) {
            output(formatError(e, source, FILE) + "\n")
            return
        }
        val (errors, type) = checker.checkEntry(program)
        if (errors.isNotEmpty()) {
            output(errors.take(5).joinToString("\n\n") { formatError(it, source, FILE) } + "\n")
            return
        }
        if (checker.usesJava) {
            checker.forgetEntry()
            checker.usesJava = false
            output("Java classes can't be used in the REPL yet. Put the code in a .zyn file and run it with: zyn run\n")
            return
        }
        try {
            val value = interpreter.runEntry(program)
            val t = type?.let { norm(it) }
            if (t != null && t != Types.UNIT && t != Types.NOTHING) output(show(value) + "\n")
        } catch (e: ZynError) {
            checker.forgetEntry()
            output(formatError(e, source, FILE) + "\n")
        } catch (e: StackOverflowError) {
            checker.forgetEntry()
            output("Runtime error: Stack overflow. Is there a recursion without an end?\n")
        }
    }

    /** Strings and chars are shown with quotes, so "5" and 5 look different. */
    private fun show(value: Any): String = when (value) {
        is String -> "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""
        is Char -> "'$value'"
        else -> stringify(value)
    }

    /** True if the code stops in the middle: an open bracket or string, or a line ending with an operator. */
    private fun unfinished(source: String): Boolean {
        try {
            Parser(Lexer(source, file = FILE).tokenize()).parseProgram()
            return false
        } catch (e: ZynError) {
            val lastLine = source.lines().size
            val atEnd = (e.pos?.line ?: 0) >= lastLine
            return "never closed" in e.message || "Unterminated" in e.message ||
                (atEnd && ("end of file" in e.message || "end of line" in e.message))
        }
    }

    companion object {
        const val FILE = "<repl>"
    }
}
