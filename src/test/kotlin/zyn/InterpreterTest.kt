package zyn

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class InterpreterTest {
    /** Runs a program and returns everything it printed. */
    private fun run(source: String): String {
        val out = StringBuilder()
        val err = StringBuilder()
        val code = Zyn.run(source, "test.zyn", { out.append(it) }, { err.append(it) })
        assertEquals(0, code, "Program failed:\n$err")
        return out.toString()
    }

    /** Runs a program that should fail and returns the error message. */
    private fun runError(source: String): String {
        val err = StringBuilder()
        val code = Zyn.run(source, "test.zyn", {}, { err.append(it) })
        assert(code != 0) { "Expected an error, but the program succeeded" }
        return err.toString()
    }

    @Test
    fun `prints numbers`() {
        assertEquals("14\n", run("println(2 + 3 * 4)"))
    }

    @Test
    fun `precedence and grouping`() {
        assertEquals("20\n", run("println((2 + 3) * 4)"))
        assertEquals("-7\n", run("println(-3 - 4)"))
        assertEquals("1\n", run("println(10 % 3)"))
    }

    @Test
    fun `integer division truncates`() {
        assertEquals("3\n", run("println(7 / 2)"))
    }

    @Test
    fun `mixing Int and Float gives Float`() {
        assertEquals("3.5\n", run("println(7 / 2.0)"))
        assertEquals("6.0\n", run("println(2 * 3.0)"))
    }

    @Test
    fun `let and var`() {
        val program = """
            let x = 2 + 3 * 4
            var total = x
            total += 6
            total = total * 2
            println(total)
        """.trimIndent()
        assertEquals("40\n", run(program))
    }

    @Test
    fun `type annotations`() {
        assertEquals("3.14\n", run("let pi: Float = 3.14\nprintln(pi)"))
        assertContains(runError("let x: Int = 1.5"), "Expected a value of type Int, but got Float")
    }

    @Test
    fun `strings`() {
        assertEquals("Hello, Zyn 1\n", run("let name = \"Zyn\"\nprintln(\"Hello, \" + name + \" \" + 1)"))
    }

    @Test
    fun `booleans and comparisons`() {
        assertEquals("true\nfalse\ntrue\n", run("println(1 < 2)\nprintln(1 == 2 || false)\nprintln(!false && 3 >= 3)"))
    }

    @Test
    fun `print without newline`() {
        assertEquals("ab\n", run("print(\"a\")\nprint(\"b\")\nprintln()"))
    }

    @Test
    fun `assigning to let is an error`() {
        assertContains(runError("let x = 1\nx = 2"), "declared with 'let'")
    }

    @Test
    fun `variables keep their type`() {
        assertContains(runError("var x = 1\nx = \"hi\""), "'x' is Int, so it can't hold String")
    }

    @Test
    fun `unknown variable`() {
        assertContains(runError("println(y)"), "Unknown variable 'y'")
    }

    @Test
    fun `division by zero`() {
        assertContains(runError("println(1 / 0)"), "Division by zero")
    }

    @Test
    fun `int overflow is caught`() {
        assertContains(runError("println(9223372036854775807 + 1)"), "Int overflow")
    }

    @Test
    fun `errors point at the right place`() {
        val error = runError("let a = 1\nlet b = a + true")
        assertContains(error, "Runtime error: Cannot use '+' on Int and Bool")
        assertContains(error, "test.zyn:2:11")
        assertContains(error, "2 | let b = a + true")
    }

    @Test
    fun `unsupported syntax says when it is coming`() {
        assertContains(runError("fn f() = 1"), "coming in M3")
    }
}
