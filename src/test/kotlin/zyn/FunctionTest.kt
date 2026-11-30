package zyn

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class FunctionTest {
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
    fun `expression body`() {
        assertEquals("10\n", run("fn double(x: Int): Int = x * 2\nprintln(double(5))"))
    }

    @Test
    fun `block body with return`() {
        val program = """
            fn sign(n: Int): String {
                if n > 0 { return "positive" }
                if n < 0 { return "negative" }
                return "zero"
            }
            println(sign(-3))
            println(sign(0))
        """
        assertEquals("negative\nzero\n", run(program))
    }

    @Test
    fun `functions without a return type return Unit`() {
        val program = """
            fn greet(name: String) {
                println("Hi {name}")
            }
            let result = greet("Ada")
            println(result)
        """
        assertEquals("Hi Ada\nUnit\n", run(program))
    }

    @Test
    fun `recursion`() {
        val program = """
            fn fib(n: Int): Int = if n < 2 { n } else { fib(n - 1) + fib(n - 2) }
            fn factorial(n: Int): Int {
                if n <= 1 { return 1 }
                return n * factorial(n - 1)
            }
            println(fib(20))
            println(factorial(10))
        """
        assertEquals("6765\n3628800\n", run(program))
    }

    @Test
    fun `deep recursion works`() {
        val program = """
            fn sum(n: Int): Int = if n == 0 { 0 } else { n + sum(n - 1) }
            println(sum(5000))
        """
        assertEquals("12502500\n", run(program))
    }

    @Test
    fun `infinite recursion gives a friendly error`() {
        assertContains(runError("fn forever(n: Int): Int = forever(n + 1)\nforever(0)"), "Stack overflow")
    }

    @Test
    fun `functions can be called before they are declared`() {
        val program = """
            println(isEven(10))
            fn isEven(n: Int): Bool = if n == 0 { true } else { isOdd(n - 1) }
            fn isOdd(n: Int): Bool = if n == 0 { false } else { isEven(n - 1) }
        """
        assertEquals("true\n", run(program))
    }

    @Test
    fun `lambdas`() {
        val program = """
            let square = { x: Int -> x * x }
            let add = { a: Int, b: Int -> a + b }
            let inc = { it + 1 }
            let hello = { -> "hello" }
            println(square(4))
            println(add(2, 3))
            println(inc(9))
            println(hello())
        """
        assertEquals("16\n5\n10\nhello\n", run(program))
    }

    @Test
    fun `lambda parameters need types when nothing else tells them`() {
        assertContains(runError("let add = { a, b -> a + b }"), "Can't work out the type of 'a'")
    }

    @Test
    fun `multi-line lambda returns its last expression`() {
        val program = """
            let describe = { n: Int ->
                let doubled = n * 2
                "{n} doubled is {doubled}"
            }
            println(describe(21))
        """
        assertEquals("21 doubled is 42\n", run(program))
    }

    @Test
    fun `higher-order functions and trailing lambdas`() {
        val program = """
            fn applyTwice(x: Int, f: (Int) -> Int): Int = f(f(x))
            println(applyTwice(3, { it * it }))
            println(applyTwice(3) { it + 10 })
            repeat(3) { print("hi ") }
            println()
        """
        assertEquals("81\n23\nhi hi hi \n", run(program))
    }

    @Test
    fun `closures capture variables`() {
        val program = """
            fn makeCounter(): () -> Int {
                var count = 0
                return {
                    count += 1
                    count
                }
            }
            let counter = makeCounter()
            counter()
            counter()
            println(counter())
            let other = makeCounter()
            println(other())
        """
        assertEquals("3\n1\n", run(program))
    }

    @Test
    fun `pipes`() {
        val program = """
            fn double(x: Int): Int = x * 2
            fn addOne(x: Int): Int = x + 1
            fn add(a: Int, b: Int): Int = a + b
            5 |> double |> addOne |> println
            5 |> add(10) |> println
            5 |> { it * 100 } |> println
            let result = 3
                |> double
                |> double
            println(result)
        """
        assertEquals("11\n15\n500\n12\n", run(program))
    }

    @Test
    fun `pipe with trailing lambda`() {
        val program = """
            fn transform(x: Int, f: (Int) -> Int): Int = f(x)
            7 |> transform { it * 3 } |> println
        """
        assertEquals("21\n", run(program))
    }

    @Test
    fun `braces after an if condition start the body, not a lambda`() {
        val program = """
            fn check(x: Int): Bool = x > 3
            let ready = true
            if ready { println("go") }
            if check(5) { println("big") }
            fn any(f: (Int) -> Bool): Bool = f(10)
            if any({ it > 3 }) { println("parens work") }
        """
        assertEquals("go\nbig\nparens work\n", run(program))
    }

    @Test
    fun `main runs after top-level declarations`() {
        val program = """
            let greeting = "Hello"
            fn main() {
                println("{greeting} from main")
            }
        """
        assertEquals("Hello from main\n", run(program))
    }

    @Test
    fun `main forbids loose top-level code`() {
        assertContains(runError("println(1)\nfn main() { }"), "Move this code into main()")
    }

    @Test
    fun `argument types are checked`() {
        assertContains(
            runError("fn double(x: Int): Int = x * 2\ndouble(\"hi\")"),
            "Argument 'x' of 'double' must be Int, but got String",
        )
    }

    @Test
    fun `return type is checked`() {
        assertContains(runError("fn f(): Int = \"oops\"\nf()"), "'f' must return Int, but got String")
    }

    @Test
    fun `missing return is an error`() {
        assertContains(runError("fn f(x: Int): Int {\n  if x > 0 { return 1 }\n}\nf(0)"), "can reach its end without returning")
    }

    @Test
    fun `wrong number of arguments`() {
        assertContains(runError("fn f(a: Int): Int = a\nf(1, 2)"), "'f' takes 1 argument, but got 2")
    }

    @Test
    fun `return outside a function`() {
        assertContains(runError("return 5"), "only be used inside a function")
    }

    @Test
    fun `return inside a lambda`() {
        assertContains(runError("let f = { x: Int -> return x }"), "can't be used in a lambda")
    }

    @Test
    fun `parameters need types`() {
        assertContains(runError("fn f(x) = x"), "needs a type")
    }

    @Test
    fun `unknown function`() {
        assertContains(runError("nope(1)"), "Unknown function 'nope'")
    }

    @Test
    fun `builtins can be shadowed`() {
        assertEquals("custom: hi\n", run("fn print(s: String) { println(\"custom: {s}\") }\nprint(\"hi\")"))
    }
}
