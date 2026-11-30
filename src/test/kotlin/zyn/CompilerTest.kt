package zyn

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * Runs programs with both the interpreter and the compiler, and checks they behave the same.
 * Every feature the compiler supports should be covered here.
 */
class CompilerTest {
    private class Outcome(val code: Int, val out: String, val err: String)

    private fun interpret(source: String): Outcome {
        val out = StringBuilder()
        val err = StringBuilder()
        val code = Zyn.run(source.trimIndent(), "test.zyn", { out.append(it) }, { err.append(it) })
        return Outcome(code, out.toString(), err.toString())
    }

    private fun compiled(source: String): Outcome {
        val out = StringBuilder()
        val err = StringBuilder()
        val code = runCompiled(source.trimIndent(), "test.zyn", { out.append(it) }, { err.append(it) })
        return Outcome(code, out.toString(), err.toString())
    }

    /** Both backends must print the same and end the same way. Returns the output. */
    private fun same(source: String): String {
        val i = interpret(source)
        val c = compiled(source)
        assertEquals(i.code, c.code, "Exit codes differ.\nInterpreter: ${i.err}\nCompiled: ${c.err}")
        assertEquals(i.out, c.out, "Output differs")
        return c.out
    }

    @Test
    fun `numbers and arithmetic`() {
        same("""
            println(2 + 3 * 4)
            println((2 + 3) * 4)
            println(7 / 2)
            println(7 % 3)
            println(-7 / 2)
            println(7 / 2.0)
            println(1.5 + 2)
            println(10 - 2.5)
            println(-(3))
            println(1_000_000 * 3)
            println(0.1 + 0.2)
        """)
    }

    @Test
    fun `variables and assignment`() {
        same("""
            let x = 10
            var total = x
            total += 5
            total -= 1
            total *= 2
            total /= 4
            total %= 4
            println(total)
            var f = 1.5
            f += 1
            println(f)
            var s = "a"
            s += "b"
            println(s)
        """)
    }

    @Test
    fun `strings and interpolation`() {
        same("""
            let name = "Zyn"
            let n = 3
            println("Hello, " + name + "! " + n + " " + 1.5 + " " + true)
            println("{name} has {n * 2} parts, half is {n / 2.0}")
            println("chars: {'z'} bools: {n > 2}")
            println('c')
        """)
    }

    @Test
    fun `comparisons and logic`() {
        same("""
            println(1 < 2)
            println(2 <= 2)
            println(3 > 4)
            println(1 == 1.0)
            println(1.5 >= 1)
            println("abc" < "abd")
            println("x" == "x")
            println('a' < 'b')
            println(true && false || true)
            println(!true)
            println(1 != 2 && "a" != "b")
        """)
    }

    @Test
    fun `if, while and for`() {
        same("""
            let n = -4
            let sign = if n > 0 { "positive" } else if n < 0 { "negative" } else { "zero" }
            println(sign)
            var i = 3
            while i > 0 {
                print(i)
                i -= 1
            }
            println()
            for j in 0..3 { print(j) }
            println()
            for j in 0..<3 { print(j) }
            println()
            for j in 5..1 { print(j) }
            for j in 0..10 {
                if j == 2 { continue }
                if j == 5 { break }
                print(j)
            }
            println()
            if n < 0 { println("still negative") }
        """)
    }

    @Test
    fun `nested blocks have their own scope`() {
        same("""
            let x = 1
            if true {
                let x = 2
                println(x)
            }
            println(x)
        """)
    }

    @Test
    fun `functions`() {
        same("""
            fn square(x: Int): Int = x * x
            fn fib(n: Int): Int = if n < 2 { n } else { fib(n - 1) + fib(n - 2) }
            fn describe(n: Int): String {
                if n > 0 { return "positive" }
                if n < 0 { return "negative" }
                return "zero"
            }
            fn greet(name: String, greeting: String = "Hello") {
                println("{greeting}, {name}!")
            }
            fn average(a: Float, b: Float): Float = (a + b) / 2
            println(square(7))
            println(fib(20))
            println(describe(-3))
            greet("Ada")
            greet(greeting = "Hi", name = "Linus")
            println(average(1.0, 2.0))
            let nothing = greet("again")
            println(nothing)
        """)
    }

    @Test
    fun `main and top-level variables`() {
        same("""
            let greeting = "Hello"
            var count = 0
            fn bump() { count += 1 }
            fn main() {
                bump()
                bump()
                println("{greeting} {count}")
            }
        """)
    }

    @Test
    fun `runtime errors`() {
        val c = compiled("let a = 5\nlet b = 0\nprintln(a / b)")
        assertEquals(70, c.code)
        assertContains(c.err, "Runtime error: Division by zero")
        assertContains(c.err, "test.zyn:3")
        assertContains(compiled("println(9223372036854775807 + 1)").err, "Int overflow")
        assertContains(compiled("fn f(n: Int): Int = f(n + 1)\nf(0)").err, "Stack overflow")
    }

    @Test
    fun `type errors stop the compiler too`() {
        assertEquals(65, compiled("let x: Int = \"a\"").code)
    }

    @Test
    fun `unsupported features say so`() {
        val c = compiled("let xs = [1, 2]")
        assertEquals(65, c.code)
        assertContains(c.err, "The compiler can't handle values of type List<Int> yet (coming in C2)")
    }

    @Test
    fun `examples that the compiler supports`() {
        for (name in listOf("m1-calculator.zyn", "hello.zyn")) {
            same(File("examples/$name").readText())
        }
    }

    @Test
    fun `a built jar runs with java -jar`() {
        val dir = kotlin.io.path.createTempDirectory("zyn").toFile()
        val result = compileSource("fn main() {\n  println(\"from a jar: {6 * 7}\")\n}", "app.zyn")
        val jar = File(dir, "app.jar")
        JarBuilder.write(jar, result.program!!, includeRuntime = true)
        val java = File(System.getProperty("java.home"), "bin/java").path
        val process = ProcessBuilder(java, "-jar", jar.path).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        process.waitFor()
        assertContains(output, "from a jar: 42")
        assertEquals(0, process.exitValue())
        dir.deleteRecursively()
    }
}
