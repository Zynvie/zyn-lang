package zyn

import kotlin.test.assertEquals

/**
 * Runs Zyn programs for the tests: with the interpreter, and also compiled to JVM bytecode and to a
 * native executable, checking that all three print the same and end the same way. So every test that
 * runs a program tests the compilers too.
 *
 * Programs with errors found before running (exit code 65) only run on the interpreter, since the
 * compilers share its parser and type checker. Error messages aren't compared: compiled programs only
 * know an error's line, not its column.
 *
 * Native programs run with their garbage collector collecting very often, to test it too.
 *
 * ZYN_TEST_COMPILERS=0 skips the compilers; ZYN_TEST_NATIVE=0 skips just the native one (it needs Zig).
 */
object Backends {
    private val compilers = System.getenv("ZYN_TEST_COMPILERS") != "0"
    private val native by lazy { compilers && System.getenv("ZYN_TEST_NATIVE") != "0" && NativeBuild.findZig() != null }

    fun run(
        source: String,
        file: String = "<input>",
        output: (String) -> Unit = { print(it) },
        errors: (String) -> Unit = { System.err.println(it) },
        mode: Mode = Mode.RUN,
        loader: ModuleLoader = ModuleLoader(null),
        /** What the program reads with readLine and readInput. */
        input: String = "",
    ): Int {
        val out = StringBuilder()
        val err = StringBuilder()
        fun <T> withInput(run: () -> T): T {
            zyn.runtime.Zyn.input = input.byteInputStream(Charsets.UTF_8)
            return try { run() } finally { zyn.runtime.Zyn.input = System.`in` }
        }
        val code = withInput { Zyn.run(source, file, { out.append(it) }, { err.append(it) }, mode, loader) }
        output(out.toString())
        if (err.isNotEmpty()) errors(err.toString())
        if (code == 65 || code == 71 || !compilers) return code

        fun compare(backend: String, run: ((String) -> Unit, (String) -> Unit) -> Int) {
            val cOut = StringBuilder()
            val cErr = StringBuilder()
            val cCode = run({ cOut.append(it) }, { cErr.append(it) })
            val context = "\nProgram:\n$source\nInterpreter errors:\n$err\n$backend errors:\n$cErr"
            assertEquals(code, cCode, "Exit codes differ ($backend)$context")
            assertEquals(normalize(out.toString(), mode), normalize(cOut.toString(), mode), "Output differs ($backend)$context")
        }
        compare("JVM") { o, e -> withInput { runCompiled(source, file, o, e, loader, mode) } }
        // Native programs collect garbage after every 16 KB here, so anything the collector frees too early shows up
        if (native) compare("native") { o, e -> runNative(source, file, o, e, loader, mode, mapOf("ZYN_GC_THRESHOLD" to "16384"), input = input) }
        return code
    }

    /** Test results show failures with the code where they happened, which compiled programs don't know. */
    private fun normalize(output: String, mode: Mode): String =
        if (mode != Mode.TEST) output else output.lines().filterNot { it.startsWith("      ") }.joinToString("\n")
}
