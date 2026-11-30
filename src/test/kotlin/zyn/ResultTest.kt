package zyn

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class ResultTest {
    private fun run(source: String): String {
        val out = StringBuilder()
        val err = StringBuilder()
        val code = Backends.run(source.trimIndent(), "test.zyn", { out.append(it) }, { err.append(it) })
        assertEquals(0, code, "Program failed:\n$err")
        return out.toString()
    }

    private fun fails(source: String, expectedCode: Int): String {
        val out = StringBuilder()
        val err = StringBuilder()
        val code = Backends.run(source.trimIndent(), "test.zyn", { out.append(it) }, { err.append(it) })
        assertEquals(expectedCode, code, "Unexpected exit code. Output: $out\nErrors: $err")
        return err.toString()
    }

    @Test
    fun `Ok and Err`() {
        val program = """
            fn divide(a: Int, b: Int): Result<Int, String> {
                if b == 0 { return Err("can't divide by zero") }
                return Ok(a / b)
            }
            println(divide(10, 2))
            println(divide(1, 0))
            match divide(9, 3) {
                Ok(value) -> println("got {value}")
                Err(message) -> println("failed: {message}")
            }
        """
        assertEquals("Ok(5)\nErr(can't divide by zero)\ngot 3\n", run(program))
    }

    @Test
    fun `toInt returns a Result`() {
        val program = """
            println("42".toInt())
            println("4x2".toInt())
            println("3.5".toFloat())
        """
        assertEquals("Ok(42)\nErr('4x2' is not a whole number)\nOk(3.5)\n", run(program))
    }

    @Test
    fun `try passes errors on`() {
        val program = """
            fn parseAge(text: String): Result<Int, String> {
                let n = try text.toInt()
                if n < 0 { return Err("age can't be negative") }
                return Ok(n)
            }
            fn sumAges(a: String, b: String): Result<Int, String> = Ok(try parseAge(a) + try parseAge(b))
            println(parseAge("42"))
            println(parseAge("oops"))
            println(parseAge("-1"))
            println(sumAges("20", "22"))
            println(sumAges("20", "x"))
        """
        assertEquals(
            "Ok(42)\nErr('oops' is not a whole number)\nErr(age can't be negative)\nOk(42)\nErr('x' is not a whole number)\n",
            run(program),
        )
    }

    @Test
    fun `helper methods`() {
        val program = """
            let good: Result<Int, String> = Ok(5)
            let bad: Result<Int, String> = Err("nope")
            println(good.getOrElse(0))
            println(bad.getOrElse(0))
            println(good.getOrNull())
            println(bad.getOrNull())
            println(bad.errorOrNull())
            println(good.isOk())
            println(bad.isErr())
            println(good.map { it * 10 })
            println(bad.mapErr { it.uppercase() })
            println(good.andThen { if it > 3 { Ok("big") } else { Err("small") } })
            println(good.unwrap())
            println(good is Ok)
        """
        assertEquals("5\n0\n5\nnull\nnope\ntrue\ntrue\nOk(50)\nErr(NOPE)\nOk(big)\n5\ntrue\n", run(program))
    }

    @Test
    fun `results join across branches`() {
        val program = """
            fn check(n: Int) = if n > 0 { Ok(n) } else { Err("not positive") }
            let r: Result<Int, String> = check(5)
            println(r)
        """
        assertEquals("Ok(5)\n", run(program))
    }

    @Test
    fun `list map still works next to Result map`() {
        assertEquals("[2, 4]\n[2, 4]\n[2, 4]\n", run("println([1, 2].map { it * 2 })\nprintln(map([1, 2]) { it * 2 })\nprintln([1, 2] |> map { it * 2 })"))
    }

    @Test
    fun `unwrap on Err stops the program`() {
        val err = fails("let r: Result<Int, String> = Err(\"bad input\")\nprintln(r.unwrap())", 70)
        assertContains(err, "Panic: unwrap() was called on Err(bad input)")
    }

    @Test
    fun `panic`() {
        val err = fails("fn check(x: Int): Int {\n  if x < 0 { panic(\"negative: {x}\") }\n  return x\n}\ncheck(-5)", 70)
        assertContains(err, "Panic: negative: -5")
        assertContains(err, "test.zyn:2:19")
    }

    @Test
    fun `results must be handled to get the value`() {
        assertContains(fails("let n: Int = \"5\".toInt()", 65), "Expected a value of type Int, but got Result<Int, String>")
    }

    @Test
    fun `try needs a Result-returning function`() {
        assertContains(fails("fn f(s: String): Int = try s.toInt()", 65), "'f' must return a Result")
        assertContains(fails("let n = try \"5\".toInt()", 65), "'try' can only be used inside a fn")
        assertContains(fails("fn f(s: String): Result<Int, String> = [s].map { try it.toInt() }.first()", 65), "can't be used in a lambda")
        assertContains(fails("fn f(x: Int): Result<Int, String> = Ok(try x)", 65), "'try' needs a Result, but got Int")
        assertContains(fails("fn f(s: String): Result<Int, Int> = Ok(try s.toInt())", 65), "This error is a String, but 'f' returns errors of type Int")
        assertContains(fails("fn f(s: String) = try s.toInt()", 65), "needs a return type")
    }

    @Test
    fun `match on a Result must cover Ok and Err`() {
        assertContains(fails("let r = \"1\".toInt()\nmatch r {\n  Ok(n) -> println(n)\n}", 65), "Missing: Err")
    }

    @Test
    fun `programs can define their own Result`() {
        val program = """
            enum Result { Ok(value: Int), Err(message: String) }
            let r = Err("custom")
            println(r is Err)
        """
        assertEquals("true\n", run(program))
    }
}
