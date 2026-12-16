package zyn

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class InterpreterTest {
    /** Runs a program and returns everything it printed. */
    private fun run(source: String): String {
        val out = StringBuilder()
        val err = StringBuilder()
        val code = Backends.run(source, "test.zyn", { out.append(it) }, { err.append(it) })
        assertEquals(0, code, "Program failed:\n$err")
        return out.toString()
    }

    /** Runs a program that should fail and returns the error message. */
    private fun runError(source: String): String {
        val err = StringBuilder()
        val code = Backends.run(source, "test.zyn", {}, { err.append(it) })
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
        // A nullable type without a written type: null can come and go
        assertEquals("a\nnull\nb\n", run("fn f(): String? = \"a\"\nvar e = f()\nprintln(e)\ne = null\nprintln(e)\ne = \"b\"\nprintln(e)"))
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
        assertContains(error, "Type error: Cannot use '+' on Int and Bool")
        assertContains(error, "test.zyn:2:11")
        assertContains(error, "2 | let b = a + true")
    }

    @Test
    fun `importing a missing module`() {
        assertContains(runError("import math"), "Can't find the module 'math'. Looked for math.zyn")
    }

    @Test
    fun `interpolation replaces the M1 string error`() {
        assertEquals("x=1\n", run("let x = 1\nprintln(\"x={x}\")"))
    }
}

class ControlFlowTest {
    private fun run(source: String): String {
        val out = StringBuilder()
        val err = StringBuilder()
        val code = Backends.run(source.trimIndent(), "test.zyn", { out.append(it) }, { err.append(it) })
        assertEquals(0, code, "Program failed:\n$err")
        return out.toString()
    }

    private fun runError(source: String): String {
        val err = StringBuilder()
        val code = Backends.run(source.trimIndent(), "test.zyn", {}, { err.append(it) })
        assert(code != 0) { "Expected an error, but the program succeeded" }
        return err.toString()
    }

    @Test
    fun `if and else`() {
        val program = """
            let n = 5
            if n > 3 {
                println("big")
            } else {
                println("small")
            }
            if n > 10 { println("huge") }
        """
        assertEquals("big\n", run(program))
    }

    @Test
    fun `else can start on the next line`() {
        val program = """
            if false {
                println("a")
            }
            else if true {
                println("b")
            }
        """
        assertEquals("b\n", run(program))
    }

    @Test
    fun `if is an expression`() {
        val code = """
            let n = -4
            let sign = if n > 0 { "positive" } else if n < 0 { "negative" } else { "zero" }
            println(sign)
        """
        assertEquals("negative\n", run(code))
    }

    @Test
    fun `while loop`() {
        val program = """
            var n = 3
            while n > 0 {
                print(n)
                n -= 1
            }
            println()
        """
        assertEquals("321\n", run(program))
    }

    @Test
    fun `for over ranges`() {
        assertEquals("0123\n", run("for i in 0..3 { print(i) }\nprintln()"))
        assertEquals("012\n", run("for i in 0..<3 { print(i) }\nprintln()"))
        assertEquals("0 5 10 \n", run("for i in (0..10).step(5) { print(\"{i} \") }\nprintln()"))
        assertEquals("321\n", run("for i in (1..3).reversed() { print(i) }\nprintln()"))
        assertEquals("", run("for i in 5..1 { print(i) }"))
    }

    @Test
    fun `for over a string`() {
        assertEquals("a-b-c-\n", run("for c in \"abc\" { print(\"{c}-\") }\nprintln()"))
    }

    @Test
    fun `break and continue`() {
        val program = """
            for i in 0..10 {
                if i == 2 { continue }
                if i == 5 { break }
                print(i)
            }
            println()
        """
        assertEquals("0134\n", run(program))
    }

    @Test
    fun `blocks have their own scope`() {
        val program = """
            let x = 1
            if true {
                let x = 2
                println(x)
            }
            println(x)
        """
        assertEquals("2\n1\n", run(program))
    }

    @Test
    fun `loop variable is not visible after the loop`() {
        assertContains(runError("for i in 0..1 { }\nprintln(i)"), "Unknown variable 'i'")
    }

    @Test
    fun `string interpolation`() {
        val program = """
            let name = "Zyn"
            let version = 2
            println("Hello {name} v{version}! {name.length} letters, next is {version + 1}")
            println("nested: {if version > 1 { "new" } else { "old" }}")
            println("literal \{braces\}")
        """
        assertEquals("Hello Zyn v2! 3 letters, next is 3\nnested: new\nliteral {braces}\n", run(program))
    }

    @Test
    fun `multi-line strings`() {
        val program = "let who = \"you\"\nlet poem = \"\"\"\n    Roses are red,\n      {who} are too.\n    \"\"\"\nprintln(poem)"
        assertEquals("Roses are red,\n  you are too.\n", run(program))
    }

    @Test
    fun `string members`() {
        assertEquals("HEY! 3 true\n", run("let s = \"hey\"\nprintln(\"{s.uppercase()}! {s.length} {s.contains(\"e\")}\")"))
    }

    @Test
    fun `fizzbuzz`() {
        val program = """
            for i in 1..15 {
                let out = if i % 15 == 0 { "FizzBuzz" }
                    else if i % 3 == 0 { "Fizz" }
                    else if i % 5 == 0 { "Buzz" }
                    else { "{i}" }
                print(out + " ")
            }
        """
        assertEquals("1 2 Fizz 4 Buzz Fizz 7 8 Fizz Buzz 11 Fizz 13 14 FizzBuzz ", run(program))
    }

    @Test
    fun `break outside a loop is an error`() {
        assertContains(runError("break"), "can only be used inside a loop")
    }

    @Test
    fun `condition must be a Bool`() {
        assertContains(runError("if 1 { }"), "must be a Bool, but got Int")
    }

    @Test
    fun `interpolation errors point inside the string`() {
        val error = runError("let x = 1\nprintln(\"value: {x + true}\")")
        assertContains(error, "test.zyn:2:20")
    }

    @Test
    fun `unknown member`() {
        assertContains(runError("println(\"a\".nope)"), "String has no member 'nope'")
    }
}

class RangeTest {
    @Test
    fun `contains respects step and direction`() {
        val r = ZynRange(0, 10, 5)
        assert(0L in r && 5L in r && 10L in r)
        assert(3L !in r && 15L !in r && -5L !in r)
        val down = ZynRange(10, 0, -2)
        assert(10L in down && 4L in down && 0L in down)
        assert(5L !in down && 12L !in down)
    }
}
