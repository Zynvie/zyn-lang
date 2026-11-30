package zyn

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class DiagnosticsTest {
    private class Result(val code: Int, val out: String, val err: String)

    private fun run(source: String): Result {
        val out = StringBuilder()
        val err = StringBuilder()
        val code = Backends.run(source.trimIndent(), "test.zyn", { out.append(it) }, { err.append(it) })
        return Result(code, out.toString(), err.toString())
    }

    // ---- Did you mean ----

    @Test
    fun `suggests members`() {
        assertContains(run("println(\"hi\".lenght)").err, "String has no member 'lenght'. Did you mean 'length'?")
        assertContains(run("println(\"hi\".upercase())").err, "Did you mean 'uppercase'?")
        assertContains(run("data User(name: String)\nprintln(User(\"a\").nmae)").err, "Did you mean 'name'?")
    }

    @Test
    fun `suggests variables, functions and types`() {
        assertContains(run("let total = 1\nprintln(totl)").err, "Unknown variable 'totl'. Did you mean 'total'?")
        assertContains(run("fn greet() { }\ngreat()").err, "Unknown function 'great'. Did you mean 'greet'?")
        assertContains(run("println(\"a\")\nprnt(\"b\")").err, "Did you mean 'print'?")
        assertContains(run("data Color(r: Int)\nlet c: Colour = Color(1)").err, "Unknown type 'Colour'. Did you mean 'Color'?")
    }

    @Test
    fun `suggests parameters and variants`() {
        assertContains(run("data User(age: Int)\nlet u = User(1).copy(agee = 2)").err, "Did you mean 'age'?")
        assertContains(run("enum C { Red, Green }\nmatch Red {\n  Gren -> 1\n  _ -> 2\n}").err, "Did you mean 'Green'?")
    }

    @Test
    fun `no suggestion when nothing is close`() {
        val err = run("println(xyzzy)").err
        assertContains(err, "Unknown variable 'xyzzy'")
        assert("Did you mean" !in err)
    }

    // ---- Warnings ----

    @Test
    fun `warnings don't stop the program`() {
        val r = run("fn main() {\n  let unused = 5\n  println(\"still runs\")\n}")
        assertEquals(0, r.code)
        assertEquals("still runs\n", r.out)
        assertContains(r.err, "Warning: 'unused' is never used")
    }

    @Test
    fun `var that never changes`() {
        assertContains(run("fn f(): Int {\n  var x = 1\n  return x\n}").err, "'x' never changes, so it can be 'let' instead of 'var'")
        val changes = run("fn f(): Int {\n  var x = 1\n  x += 1\n  return x\n}")
        assert("Warning" !in changes.err) { changes.err }
    }

    @Test
    fun `unused loop variables and pattern bindings`() {
        assertContains(run("fn f() {\n  for i in 0..2 { println(\"x\") }\n}").err, "The loop variable 'i' is never used")
        assertContains(run("enum S { Circle(r: Float) }\nfn f(s: S): String = match s {\n  Circle(r) -> \"circle\"\n}").err,
            "'r' is never used. Use _ in the pattern")
    }

    @Test
    fun `underscore names and top-level variables are not warned about`() {
        val r = run("let config = 1\nfn f() {\n  for _ in 0..2 { }\n  let _ignored = 3\n}")
        assert("Warning" !in r.err) { r.err }
    }

    @Test
    fun `variables used only after a null check count as used`() {
        val r = run("fn f(s: String?): Int {\n  let t = s\n  if t != null { return t.length }\n  return 0\n}")
        assert("Warning" !in r.err) { r.err }
    }
}
