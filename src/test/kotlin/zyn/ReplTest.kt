package zyn

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class ReplTest {
    /** Types [lines] into a REPL and returns everything it printed after the welcome line. */
    private fun session(vararg lines: String): String {
        val input = lines.iterator()
        val out = StringBuilder()
        Repl({ if (input.hasNext()) input.next() else null }, { out.append(it) }).run()
        return out.toString().substringAfter("\n")
    }

    @Test
    fun `shows the value of expressions`() {
        val out = session("1 + 2", "\"hi\".uppercase()", "[1, 2].map { it * 10 }")
        assertContains(out, "zyn> 3\n")
        assertContains(out, "zyn> \"HI\"\n")
        assertContains(out, "zyn> [10, 20]\n")
    }

    @Test
    fun `remembers definitions`() {
        val out = session("let x = 5", "fn double(n: Int): Int = n * 2", "double(x)")
        assertContains(out, "zyn> 10\n")
    }

    @Test
    fun `names can be redefined`() {
        val out = session("let x = 1", "let x = \"now a string\"", "x")
        assertContains(out, "\"now a string\"")
    }

    @Test
    fun `statements print nothing extra`() {
        val out = session("println(\"hello\")", "let y = 3")
        assertEquals("zyn> hello\nzyn> zyn> \n", out)
    }

    @Test
    fun `errors don't end the session`() {
        val out = session("let n: Int = \"oops\"", "n", "let n = 4", "n + 1")
        assertContains(out, "Expected a value of type Int, but got String")
        assertContains(out, "Unknown variable 'n'")
        assertContains(out, "zyn> 5\n")
    }

    @Test
    fun `a runtime error forgets that entry`() {
        val out = session("let bad = 1 / 0", "bad")
        assertContains(out, "Division by zero")
        assertContains(out, "Unknown variable 'bad'")
    }

    @Test
    fun `unfinished code continues on the next line`() {
        val out = session("fn add(a: Int, b: Int): Int {", "    return a + b", "}", "add(2,", "3)")
        assertContains(out, "...> ...> zyn> ...> 5\n")
    }

    @Test
    fun `commands`() {
        val out = session("let x = 1", ":reset", "x", ":help", ":quit", "never reached")
        assertContains(out, "Everything was forgotten")
        assertContains(out, "Unknown variable 'x'")
        assertContains(out, ":reset")
        assert("never reached" !in out)
    }
}
