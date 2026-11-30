package zyn

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Runs programs with the interpreter, the JVM compiler and the native compiler, and checks they all
 * behave the same. Every feature the compilers support should be covered here.
 * Native runs are skipped when Zig isn't installed.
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

    private fun native(source: String): Outcome {
        val out = StringBuilder()
        val err = StringBuilder()
        val code = runNative(source.trimIndent(), "test.zyn", { out.append(it) }, { err.append(it) })
        return Outcome(code, out.toString(), err.toString())
    }

    /** ZYN_TEST_NATIVE=0 skips native runs (faster while working on the JVM compiler). */
    private val hasZig by lazy { System.getenv("ZYN_TEST_NATIVE") != "0" && NativeBuild.findZig() != null }

    /** All backends must print the same and end the same way. Returns the output. */
    private fun same(source: String): String {
        val i = interpret(source)
        assertTrue(i.code != 65, "The test program itself doesn't compile:\n${i.err}")
        val c = compiled(source)
        assertEquals(i.code, c.code, "Exit codes differ (JVM).\nInterpreter: ${i.err}\nCompiled: ${c.err}")
        assertEquals(i.out, c.out, "Output differs (JVM)")
        if (hasZig) {
            val n = native(source)
            assertEquals(i.code, n.code, "Exit codes differ (native).\nInterpreter: ${i.err}\nNative: ${n.err}")
            assertEquals(i.out, n.out, "Output differs (native)")
        }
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

    // ---- Milestone 2: collections, null, built-ins ----

    @Test
    fun `lists`() {
        same("""
            let xs = [3, 1, 2]
            println(xs)
            println(xs[0] + xs[2])
            println(xs.size)
            println(xs.indices)
            println([[1, 2], [3]])
            println(["a", "b"])
            println([1.5, 2.0])
            println([])
            let names = mutableListOf<String>()
            names.add("Ada")
            names.add("Linus")
            names.insert(0, "Grace")
            names[1] = "ADA"
            println(names)
            println(names.removeAt(2))
            println(names)
            let nums = [1, 2, 3].toMutableList()
            nums[0] += 10
            println(nums)
            println([1, 2] + [3])
            println([1, 2] == [1, 2])
        """)
    }

    @Test
    fun `maps`() {
        same("""
            let ages = ["Ada": 36, "Linus": 54]
            println(ages)
            println(ages["Ada"])
            println(ages["Bob"])
            println(ages["Bob"] ?? 0)
            println(ages.keys)
            println(ages.values)
            println(ages.size)
            println([:])
            let counts = mutableMapOf()
            for word in "a b a c a".split(" ") {
                counts[word] = (counts[word] ?? 0) + 1
            }
            println(counts)
            counts["a"] += 10
            println(counts["a"])
            println(counts.containsKey("b"))
            println(counts.remove("b"))
            println(counts)
        """)
    }

    @Test
    fun `loops over collections`() {
        same("""
            for x in [10, 20] { print("{x} ") }
            println()
            for i, x in ["a", "b"] { print("{i}={x} ") }
            println()
            for name, age in ["Ada": 36, "Linus": 54] { print("{name}:{age} ") }
            println()
            for c in "hey" { print("{c}-") }
            println()
            let r = 0..4
            for i in r { print(i) }
            println()
            for i in (0..20).step(5) { print("{i} ") }
            println()
            for i in (1..3).reversed() { print(i) }
            println()
            let changing = mutableListOf(1, 2)
            for x in changing { changing.add(x) }
            println(changing)
        """)
    }

    @Test
    fun `null`() {
        same("""
            let name: String? = null
            println(name)
            println(name?.length)
            println(name ?? "nobody")
            let other: String? = "zyn"
            println(other?.length)
            println(other?.uppercase() ?? "nobody")
            fn describe(s: String?): String {
                if s == null { return "none" }
                return "{s} has {s.length} letters"
            }
            println(describe(null))
            println(describe("Ada"))
            let n: Int? = "42".toIntOrNull()
            let doubled = (n ?? 0) * 2
            println(doubled)
            println("x".toIntOrNull())
            var maybe: Int? = null
            maybe = 5
            println(maybe)
            println(maybe == 5)
            println(null == maybe)
        """)
    }

    @Test
    fun `built-in functions`() {
        same("""
            let xs = [5, 3, 8, 1]
            println(xs.sorted())
            println(xs.sortedDescending())
            println(xs.sum())
            println(xs.average())
            println(xs.min())
            println(xs.max())
            println(xs.take(2))
            println(xs.drop(3))
            println(xs.reversed())
            println(xs.first())
            println(xs.last())
            println(xs.count())
            println(xs.contains(8))
            println(xs.indexOf(8))
            println(xs.joinToString(" - "))
            println(xs.joinToString())
            println(xs.chunked(3))
            println([1, 1, 2].distinct())
            println([[1], [2, 3]].flatten())
            println([2.5, 1.5].sum())
            println([1, 2].isEmpty())
            println(xs.firstOrNull())
            println([].firstOrNull())
            println(sqrt(16))
            println(abs(-3))
            println(abs(-2.5))
            println(pow(2, 10))
            println(round(2.6))
            println(minOf(3, 7))
            println(maxOf("a", "b"))
            println(listOf(1, 2, 3))
            println(xs |> sorted |> take(2))
            println(take(xs, 1))
        """)
    }

    @Test
    fun `string functions`() {
        same("""
            let s = "Hello, World"
            println(s.length)
            println(s.uppercase())
            println(s.lowercase())
            println(s.contains("World"))
            println(s.contains('W'))
            println(s.startsWith("Hello"))
            println(s.endsWith("x"))
            println(s.indexOf("World"))
            println(s.split(", "))
            println(s.replace("World", "Zyn"))
            println(s.reversed())
            println(s.substring(7))
            println(s.substring(0, 5))
            println("ab".repeat(3))
            println("  pad  ".trim())
            println(s[4])
            println("a,b,,c".split(","))
            println("line1\nline2".lines())
            println("3.5".toFloatOrNull())
            println("x".toFloatOrNull())
            println("abc".toList())
            println('a'.uppercase())
            println('7'.isDigit())
            println('a'.code)
            println(5.toFloat())
            println(2.9.toInt())
            println(42.toString() + "!")
        """)
    }

    @Test
    fun `ranges`() {
        same("""
            let r = 1..10
            println(r)
            println(r.contains(5))
            println(r.step(3))
            println(r.reversed())
            println((0..<5).sum())
            println(r.toList())
            println((1..4).count())
        """)
    }

    @Test
    fun `collection runtime errors`() {
        same("println([1, 2][5])")
        same("let xs = mutableListOf(1)\nxs.removeAt(3)")
        same("println(\"abc\".substring(2, 9))")
        same("println([].first())")
        same("let m = mutableMapOf<String, Int>()\nm[\"x\"] += 1")
    }

    // ---- Milestone 3: lambdas and closures ----

    @Test
    fun `lambdas`() {
        same("""
            let square = { x: Int -> x * x }
            let add = { a: Int, b: Int -> a + b }
            let inc: (Int) -> Int = { it + 1 }
            let hello = { -> "hello" }
            println(square(4))
            println(add(2, 3))
            println(inc(9))
            println(hello())
            let describe = { n: Int ->
                let doubled = n * 2
                "{n} doubled is {doubled}"
            }
            println(describe(21))
            println(square)
            let shout = { s: String -> s.uppercase() + "!" }
            println("hey" |> shout)
            println(5 |> { it * 100 })
        """)
    }

    @Test
    fun `closures`() {
        same("""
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
            fn makeAdder(amount: Int): (Int) -> Int = { it + amount }
            let add10 = makeAdder(10)
            println(add10(5))
            println(makeAdder(1)(2))
            var total = 0
            [1, 2, 3].forEach { total += it }
            println(total)
            let fns = mutableListOf<() -> Int>()
            for i in 0..2 { fns.add({ i * 10 }) }
            println(fns.map { it() })
            let compose = { f: (Int) -> Int, g: (Int) -> Int -> { x: Int -> g(f(x)) } }
            println(compose(add10, { it * 2 })(1))
        """)
    }

    @Test
    fun `functions as values and higher-order functions`() {
        same("""
            fn double(x: Int): Int = x * 2
            fn applyTwice(x: Int, f: (Int) -> Int): Int = f(f(x))
            fn times(n: Int, action: (Int) -> Unit) {
                for i in 1..n { action(i) }
            }
            println(applyTwice(3, double))
            println(applyTwice(3) { it + 10 })
            times(3) { i -> print("{i} ") }
            println()
            println([1, 2, 3].map(double))
            println(double)
            5 |> double |> println
        """)
    }

    @Test
    fun `nested functions`() {
        same("""
            fn outer(n: Int): Int {
                fn helper(x: Int, extra: Int = 1): Int = x * n + extra
                fn fact(k: Int): Int = if k <= 1 { 1 } else { k * fact(k - 1) }
                fn isEven(k: Int): Bool = if k == 0 { true } else { isOdd(k - 1) }
                fn isOdd(k: Int): Bool = if k == 0 { false } else { isEven(k - 1) }
                println(isEven(10))
                return helper(2) + helper(1, extra = 100) + fact(5)
            }
            println(outer(3))
        """)
    }

    @Test
    fun `built-ins that take functions`() {
        same("""
            let xs = [5, 3, 8, 1, 4]
            println(xs.map { it * 2 })
            println(xs.filter { it > 3 })
            println(xs.count { it % 2 == 0 })
            println(xs.any { it > 7 })
            println(xs.all { it > 0 })
            println(xs.none { it > 10 })
            println(xs.find { it > 4 })
            println(xs.find { it > 40 })
            println(xs.first { it > 4 })
            println(xs.last { it < 5 })
            println(xs.sumOf { it * 10 })
            println(xs.sumOf { it * 0.5 })
            println(xs.minBy { -it })
            println(xs.maxBy { -it })
            println(xs.sortedBy { -it })
            println(["bb", "a", "ccc"].sortedByDescending { it.length })
            println(xs.joinToString("|") { "<{it}>" })
            println(xs.fold(0) { acc, x -> acc + x })
            println(xs.fold("") { acc, x -> acc + x })
            println(xs.reduce { a, b -> a * b })
            println(xs.groupBy { if it % 2 == 0 { "even" } else { "odd" } })
            println(xs.mapIndexed { i, x -> i * x })
            println([[1, 2], [3]].flatMap { it.map { x -> x * 10 } })
            println([].minByOrNull { it })
            let ages = ["Ada": 36, "Linus": 54, "Tim": 12]
            ages.forEach { name, age -> print("{name}={age} ") }
            println()
            println(ages.map { name, age -> "{name}:{age}" })
            println(ages.filter { name, age -> age > 18 })
            println(ages.count { name, age -> age > 18 })
            println(ages.any { name, age -> age > 50 })
            println(ages.all { name, age -> age > 50 })
            repeat(3) { i -> print(i) }
            println()
            let evens = (1..20)
                |> filter { it % 2 == 0 }
                |> map { it * it }
                |> take(3)
            println(evens)
        """)
    }

    // ---- Milestone 4: data types, enums, match ----

    @Test
    fun `data types`() {
        same("""
            data User(name: String, age: Int, admin: Bool = false)
            let ada = User("Ada", 36)
            println(ada)
            println(ada.name)
            println(ada.age + 1)
            let older = ada.copy(age = 37)
            println(older)
            println(ada == User("Ada", 36))
            println(ada == older)
            println(User(name = "Grace", age = 85, admin = true))
            data Point(x: Int, y: Int)
            let seen = mutableMapOf()
            seen[Point(1, 2)] = "home"
            println(seen[Point(1, 2)])
            println([Point(1, 1), Point(1, 1)].distinct())
            data Box<T>(value: T)
            let b = Box(42)
            let n: Int = b.value
            println(n + 1)
            println(Box("hi"))
        """)
    }

    @Test
    fun `enums`() {
        same("""
            enum Color { Red, Green, Blue }
            let c = Green
            println(c)
            println(c == Color.Green)
            println(c == Red)
            println(Color.entries)
            enum Shape {
                Circle(radius: Float)
                Rect(width: Float, height: Float)
                Empty
            }
            let shapes = [Circle(1.0), Rect(2.0, 3.0), Shape.Empty, Shape.Circle(2.0)]
            println(shapes)
        """)
    }

    @Test
    fun `match`() {
        same("""
            enum Shape {
                Circle(radius: Float)
                Rect(width: Float, height: Float)
                Empty
            }
            fn area(s: Shape): Float = match s {
                Circle(r) -> 3.0 * r * r
                Rect(w, h) -> w * h
                Empty -> 0.0
            }
            fn describe(s: Shape): String = match s {
                Rect(w, h) if w == h -> "a square"
                Rect -> "a rectangle"
                Circle(r) if r > 10 -> "a big circle"
                Circle -> "a circle"
                Shape.Empty -> "nothing"
            }
            for s in [Circle(1.0), Rect(2.0, 2.0), Rect(2.0, 3.0), Circle(20.0), Empty] {
                println("{describe(s)}: {area(s)}")
            }
            fn group(age: Int): String = match age {
                0..<13 -> "child"
                13..<20 -> "teen"
                _ -> "adult"
            }
            println([5, 15, 50].map { group(it) })
            fn kind(c: Char): String = match c {
                'a'..'z' -> "lower"
                'A'..'Z' -> "upper"
                _ -> "other"
            }
            println("aZ1".toList().map { kind(it) })
            fn sign(x: Int): String = match {
                x > 0 -> "positive"
                x < 0 -> "negative"
                _ -> "zero"
            }
            println([3, -3, 0].map { sign(it) })
            fn name(n: String?): String = match n {
                null -> "nobody"
                s -> "{s} ({s.length})"
            }
            println(name(null))
            println(name("Ada"))
            fn label(x: Int): String = match x {
                0 -> "zero"
                -1 -> "minus one"
                n if n % 2 == 0 -> "even {n}"
                n -> "odd {n}"
            }
            println([0, -1, 4, 7].map { label(it) })
            println(match "hi" { "hi" -> 1, _ -> 2 })
            match true {
                true -> println("yes")
                false -> println("no")
            }
        """)
    }

    @Test
    fun `nested patterns`() {
        same("""
            data User(name: String, age: Int)
            enum Event {
                Login(user: User)
                Logout
            }
            fn describe(e: Event): String = match e {
                Login(User(name, 0..<18)) -> "{name} (minor) logged in"
                Login(User(name, _)) -> "{name} logged in"
                Logout -> "someone logged out"
            }
            println(describe(Login(User("Tim", 12))))
            println(describe(Login(User("Ada", 36))))
            println(describe(Logout))
            enum Tree {
                Leaf(value: Int)
                Node(left: Tree, right: Tree)
            }
            fn sum(t: Tree): Int = match t {
                Leaf(v) -> v
                Node(l, r) -> sum(l) + sum(r)
            }
            println(sum(Node(Leaf(1), Node(Leaf(2), Leaf(3)))))
        """)
    }

    @Test
    fun `match with statements in branches`() {
        same("""
            enum Command {
                Move(dx: Int, dy: Int)
                Say(text: String)
                Quit
            }
            var x = 0
            for cmd in [Move(2, 3), Say("hello"), Move(-1, 4), Quit, Say("never")] {
                match cmd {
                    Move(dx, dy) -> {
                        x += dx
                        println("moved by {dx}, {dy}")
                    }
                    Say(text) -> println("says {text}")
                    Quit -> break
                }
            }
            println(x)
        """)
    }

    @Test
    fun `is`() {
        same("""
            enum Result2 { Good(value: Int), Bad(message: String) }
            let r = Bad("no")
            println(r is Bad)
            println(r is Result2.Good)
            let x: Any = "text"
            println(x is String)
            println(x is Int)
            let n: Int? = null
            println(n is Int)
            println(n is Int?)
            fn len(v: Any): Int {
                if v is String { return v.length }
                return -1
            }
            println(len("four"))
            println(len(4))
        """)
    }

    @Test
    fun `the runtime has every built-in the compiler can call`() {
        val checker = Checker()
        checker.check(emptyList())
        val std = Class.forName("zyn.runtime.Std")
        val missing = mutableListOf<String>()
        for (sig in checker.builtinSigSet) {
            if (sig.name == "print" || sig.name == "println") continue
            fun jvm(t: Type): Class<*> = when (norm(t)) {
                Types.INT -> Long::class.javaPrimitiveType!!
                Types.FLOAT -> Double::class.javaPrimitiveType!!
                Types.BOOL -> Boolean::class.javaPrimitiveType!!
                Types.CHAR -> Char::class.javaPrimitiveType!!
                Types.STRING -> String::class.java
                else -> Any::class.java
            }
            val params = (listOfNotNull(sig.receiver) + sig.params.map { it.type }).mapIndexed { i, t ->
                val isVararg = i >= (if (sig.receiver != null) 1 else 0) && sig.params[i - (if (sig.receiver != null) 1 else 0)].vararg
                if (isVararg) Array<Any>::class.java else jvm(t)
            }
            try {
                std.getMethod(stdName(sig), *params.toTypedArray())
            } catch (e: NoSuchMethodException) {
                missing += "${stdName(sig)}(${params.joinToString { it.simpleName }})"
            }
        }
        assertEquals(emptyList(), missing, "Std.java is missing these")
    }

    @Test
    fun `the native runtime has every built-in the compiler can call`() {
        org.junit.jupiter.api.Assumptions.assumeTrue(hasZig, "Zig is not installed")
        // A program that calls every built-in (without lambdas) once, compiled with the native runtime:
        // the C compiler complains if a function is missing or its types don't match zyn_std.h.
        val checker = Checker()
        checker.check(emptyList())
        val calls = StringBuilder()
        fun cType(t: Type): String = when (norm(t)) {
            Types.INT -> "int64_t"; Types.FLOAT -> "double"; Types.BOOL -> "bool"; Types.CHAR -> "uint32_t"
            Types.STRING -> "ZynString*"; Types.UNIT, Types.NOTHING -> "void"
            else -> "ZynVal"
        }
        for (sig in checker.builtinSigSet) {
            if (sig.name == "print" || sig.name == "println") continue
            val kinds = sig.params.joinToString("") { p ->
                if (p.vararg) "V" else when (norm(p.type)) {
                    Types.INT -> "i"; Types.FLOAT -> "f"; Types.BOOL -> "b"; Types.CHAR -> "c"; Types.STRING -> "s"
                    else -> "v"
                }
            }
            val params = listOfNotNull(sig.receiver?.let(::cType)) +
                sig.params.flatMap { if (it.vararg) listOf("int64_t", "ZynVal*") else listOf(cType(it.type)) } + "int"
            calls.appendLine("${cType(sig.ret)} (*f_${calls.length})(${params.joinToString(", ")}) = zs_${stdName(sig)}__$kinds;")
        }
        val dir = kotlin.io.path.createTempDirectory("zyn-std").toFile()
        val c = "#include \"zyn.h\"\nstatic void zyn_run(void) {\n$calls}\nint main(void) { return zyn_start(zyn_run); }\n"
        val problem = NativeBuild.compile(c.replace("-w", ""), dir, File(dir, "check"), null)
        dir.deleteRecursively()
        assertEquals(null, problem)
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
    fun `native runtime errors`() {
        org.junit.jupiter.api.Assumptions.assumeTrue(hasZig, "Zig is not installed")
        val n = native("let a = 5\nlet b = 0\nprintln(a / b)")
        assertEquals(70, n.code)
        assertContains(n.err, "Runtime error: Division by zero")
        assertContains(n.err, "test.zyn:3")
        assertContains(native("println(9223372036854775807 + 1)").err, "Int overflow")
        assertContains(native("fn f(n: Int): Int = f(n + 1)\nf(0)").err, "Stack overflow")
        assertEquals("12502500\n", native("fn sum(n: Int): Int = if n == 0 { 0 } else { n + sum(n - 1) }\nprintln(sum(5000))").out)
    }

    @Test
    fun `native float formatting matches Java`() {
        same("""
            println(0.1 + 0.2)
            println(1.0 / 3)
            println(100.0)
            println(1234567.0)
            println(12345678.0)
            println(0.001)
            println(0.0001)
            println(-2.5)
            println(1.0 / 0)
            println(-1.0 / 0)
            println(0.0 / 0)
            println(2.0 * 1000000000.0 * 1000000000.0)
            println(123456789.123)
        """)
    }

    @Test
    fun `left-to-right evaluation`() {
        same("""
            fn say(s: String, n: Int): Int {
                print(s)
                return n
            }
            println(say("a", 1) + say("b", 2) * say("c", 3))
            fn two(x: Int, y: Int): Int = x - y
            println(two(say("d", 10), say("e", 4)))
            println(two(y = say("f", 1), x = say("g", 5)))
        """)
    }

    @Test
    fun `type errors stop the compiler too`() {
        assertEquals(65, compiled("let x: Int = \"a\"").code)
    }

    @Test
    fun `classes with properties, methods and init blocks`() {
        same("""
            class Counter(let name: String, var count: Int = 0) {
                let log = mutableListOf<String>()
                var doubled = count * 2
                init {
                    log.add("start at {count}")
                }
                fn bump(by: Int = 1) {
                    count += by
                    doubled = count * 2
                    log.add("+{by}")
                }
                fn total(): Int = count
            }
            let c = Counter("clicks")
            c.bump()
            c.bump(by = 5)
            c.count += 10
            c.name |> println
            println(c.total())
            println(c.doubled)
            println(c.log)
            println(c)
            println("in a string: {c}")
            println([Counter("a", 1), Counter("b")])
            let d = Counter(count = 3, name = "named")
            println(d.count)
            class Empty
            println(Empty())
        """)
    }

    @Test
    fun `inheritance, overriding and super`() {
        same("""
            open class Animal(let name: String) {
                var legs = 4
                open fn sound(): String = "..."
                fn intro(): String = "{name} says {sound()} on {legs} legs"
            }
            open class Bird(name: String) : Animal(name) {
                init { legs = 2 }
                override fn sound(): String = "tweet"
            }
            class Parrot(name: String, let word: String) : Bird(name) {
                override fn sound(): String = super.sound() + " " + word
            }
            let animals: List<Animal> = [Animal("thing"), Bird("robin"), Parrot("polly", "hello")]
            for a in animals {
                println(a.intro())
            }
            println(Parrot("p", "hi"))
            let p = Parrot("x", "y")
            println(p is Bird)
            println(p is Animal)
            let a: Animal = Animal("z")
            println(a is Bird)
            if p is Parrot {
                println(p.word)
            }
            let thing: Animal = Parrot("q", "smart cast")
            if thing is Parrot {
                println(thing.word)
            }
            for x in animals {
                println(match {
                    x is Parrot -> "a parrot"
                    x is Bird -> "a bird"
                    _ -> "something"
                })
            }
        """)
    }

    @Test
    fun `interfaces with default methods`() {
        same("""
            interface Shape {
                fn area(): Float
                fn name(): String = "shape"
                fn describe(): String = "{name()} of {area()}"
            }
            class Sq(let side: Float) : Shape {
                override fn area(): Float = side * side
                override fn name(): String = "square"
            }
            class Blob : Shape {
                override fn area(): Float = 1.5
            }
            let shapes: List<Shape> = [Sq(2.0), Blob()]
            for s in shapes {
                println(s.describe())
            }
            println(shapes.map { it.area() }.sum())
            println(Sq(3.0) is Shape)
        """)
    }

    @Test
    fun `generic classes, generic functions and generic overrides`() {
        same("""
            class Stack<T> {
                let items = mutableListOf<T>()
                fn push(item: T) { items.add(item) }
                fn pop(): T? = if items.isEmpty() { null } else { items.removeAt(items.size - 1) }
                fn peek(): T? = items.lastOrNull()
            }
            let s = Stack<Int>()
            s.push(1)
            s.push(2)
            println(s.pop())
            println(s.pop())
            println(s.pop())
            println((s.peek() ?? 0) + 1)
            fn twice<T>(x: T): List<T> = [x, x]
            fn firstOr<T>(items: List<T>, fallback: T): T = if items.isEmpty() { fallback } else { items[0] }
            println(twice(4))
            println(twice("a"))
            println(firstOr([7, 8], 0) + 1)
            let none: List<String> = []
            println(firstOr(none, "none"))
            interface Source<T> {
                fn get(): T
                fn twice(): List<T> = [get(), get()]
            }
            class Five : Source<Int> {
                override fn get(): Int = 5
            }
            let f = Five()
            println(f.get() * 2)
            println(f.twice())
            let src: Source<Int> = f
            println(src.get() + 1)
        """)
    }

    @Test
    fun `extension functions`() {
        same("""
            fn String.shout(): String = uppercase() + "!"
            fn Int.isEven(): Bool = this % 2 == 0
            fn List<T>.second<T>(): T = this[1]
            fn String.repeatWith(n: Int, sep: String = "-"): String = [1..n].map { this }.joinToString(sep)
            class Point(let x: Int, let y: Int)
            fn Point.sum(): Int = x + y
            fn Point.describe(): String = "point with sum {sum()}"
            println("hey".shout())
            println("hey" |> shout)
            println(shout("yo"))
            println(4.isEven())
            println([1, 2, 3, 4].filter { it.isEven() })
            println(["a", "b"].second())
            println("ab".repeatWith(3))
            println("ab".repeatWith(2, sep = "+"))
            println(Point(2, 3).describe())
            let maybe: String? = null
            println(maybe?.shout())
            let yes: String? = "ok"
            println(yes?.shout())
        """)
    }

    @Test
    fun `lambdas in methods use this`() {
        same("""
            class Account(var balance: Int) {
                let history = mutableListOf<Int>()
                fn depositAll(amounts: List<Int>) {
                    amounts.forEach { a ->
                        balance += a
                        history.add(balance)
                    }
                }
                fn adder(): (Int) -> Int = { x -> x + balance }
            }
            let acc = Account(10)
            acc.depositAll([1, 2, 3])
            println(acc.balance)
            println(acc.history)
            let add = acc.adder()
            println(add(100))
            acc.balance = 0
            println(add(100))
        """)
    }

    @Test
    fun `nullable objects and safe calls`() {
        same("""
            class Node(let value: Int, var next: Node? = null) {
                fn last(): Node = next?.last() ?? this
            }
            let a = Node(1, Node(2, Node(3)))
            println(a.last().value)
            println(a.next?.value)
            println(a.next?.next?.next?.value)
            let n: Node? = null
            println(n?.last())
            var count = 0
            var cur: Node? = a
            while cur != null {
                let node = cur
                if node != null {
                    count += node.value
                    cur = node.next
                }
            }
            println(count)
        """)
    }

    @Test
    fun `objects in collections, equality and toString`() {
        same("""
            class Tag(let name: String) {
                fn toString(): String = "#{name}"
            }
            open class Base(let id: Int) {
                fn toString(): String = "Base {id}"
            }
            class Child(id: Int, let extra: String) : Base(id)
            let a = Tag("zyn")
            let b = Tag("zyn")
            println(a == b)
            println(a == a)
            println([a, b])
            println("tag: {a}")
            let counts = mutableMapOf<Tag, Int>()
            counts[a] = 1
            counts[b] = 2
            counts[a] = (counts[a] ?? 0) + 10
            println(counts.size)
            println(counts[a])
            println(Child(7, "x"))
            println([Child(1, "y")].map { it.extra })
        """)
    }

    @Test
    fun `overrides through several levels and interfaces`() {
        same("""
            interface Greeter {
                fn name(): String
                fn greet(): String = "Hello from {name()}"
            }
            open class A : Greeter {
                override fn name(): String = "A"
            }
            open class B : A() {
                override fn greet(): String = super.greet() + " (via B)"
            }
            class C : B() {
                override fn name(): String = "C"
            }
            let gs: List<Greeter> = [A(), B(), C()]
            for g in gs {
                println(g.greet())
            }
            let namer: (Greeter) -> String = { g -> g.name() }
            println(gs.map(namer))
        """)
    }

    @Test
    fun `runaway recursion in methods is a Zyn error`() {
        same("""
            class Looper {
                fn forever(n: Int): Int = forever(n + 1)
            }
            println(Looper().forever(0))
        """)
    }

    @Test
    fun `errors inside methods point at the right line`() {
        same("""
            class Divider(let by: Int) {
                fn divide(x: Int): Int {
                    return x / by
                }
            }
            println(Divider(2).divide(10))
            println(Divider(0).divide(10))
        """)
    }

    @Test
    fun `examples that the compiler supports`() {
        for (name in listOf("m1-calculator.zyn", "hello.zyn", "m2-control-flow.zyn", "m3-functions.zyn", "m4-collections.zyn", "m5-data-types.zyn", "m6-types.zyn", "m7-classes.zyn", "m8-errors.zyn")) {
            same(File("examples/$name").readText())
        }
    }

    @Test
    fun `try in methods and nested fns`() {
        same("""
            class Parser(let text: String) {
                fn number(): Result<Int, String> {
                    let n = try text.toInt()
                    return Ok(n * 2)
                }
            }
            fn total(items: List<String>): Result<Int, String> {
                fn one(s: String): Result<Int, String> {
                    let n = try s.toInt()
                    return Ok(n + 1)
                }
                var sum = 0
                for item in items {
                    sum += try one(item)
                }
                return Ok(sum)
            }
            println(Parser("21").number())
            println(Parser("x").number())
            println(total(["1", "2"]))
            println(total(["1", "two", "3"]))
            println(total(["5"]).getOrElse(0) + 1)
        """)
    }

    private fun withModules(main: String, files: Map<String, String>, mode: Mode = Mode.RUN): Pair<Int, String> {
        val out = StringBuilder()
        val code = Backends.run(main.trimIndent(), "main.zyn", { out.append(it) }, {}, mode, ModuleLoader(null, files.mapValues { it.value.trimIndent() }))
        return code to out.toString()
    }

    @Test
    fun `modules share state, functions and classes`() {
        val counter = """
            var count = 0
            println("counter starts")
            fn bump(by: Int = 1): Int {
                count += by
                return count
            }
            fn double(x: Int): Int = x * 2
            class Box(let value: Int) {
                fn twice(): Int = double(value)
            }
        """
        val report = """
            import counter
            println("report starts")
            fn show(): String = "count is {counter.count}"
        """
        val (code, out) = withModules("""
            import report
            import counter
            import counter.{bump, Box}
            println(report.show())
            bump()
            bump(by = 10)
            println(report.show())
            println(counter.count)
            println([1, 2, 3].map(counter.double))
            let f = counter.double
            println(f(21))
            println(Box(4).twice())
            println(Box(5))
        """, mapOf("counter.zyn" to counter, "report.zyn" to report))
        assertEquals(0, code)
        assertEquals("counter starts\nreport starts\ncount is 0\ncount is 11\n11\n[2, 4, 6]\n42\n8\nBox(value=5)\n", out)
    }

    @Test
    fun `errors in a module name that module`() {
        val files = mapOf("math/safe.zyn" to "fn divide(a: Int, b: Int): Int {\n    return a / b\n}\n")
        val main = "import math.safe\nprintln(safe.divide(1, 0))\n"
        val loader = { ModuleLoader(null, files) }
        val errors = mutableListOf<String>()
        for (run in listOf<((String) -> Unit) -> Int>(
            { e -> runCompiled(main, "main.zyn", {}, e, loader()) },
            { e -> if (hasZig) runNative(main, "main.zyn", {}, e, loader()) else 70.also { e("--> math/safe.zyn:2") } },
        )) {
            val err = StringBuilder()
            assertEquals(70, run { err.append(it) })
            errors += err.toString()
        }
        for (e in errors) assertContains(e, "--> math/safe.zyn:2")
    }

    // ---- The native garbage collector ----

    /** Makes lots of garbage of every kind: strings, lists, maps, objects, closures, records. */
    private val garbage = """
        class Node(let value: Int, var next: Node? = null)
        data Pair(a: String, b: Int)
        fn build(round: Int): Node? {
            var head: Node? = null
            for i in 1..300 {
                head = Node(i * round, head)
            }
            return head
        }
        fn deep(n: Int): List<Int> = if n == 0 { [] } else { deep(n - 1) + [n] }
        var kept = mutableListOf<String>()
        var total = 0
        for round in 1..ROUNDS {
            let words = (1..500).map { "word {it} in round {round}" }
            let byLength = words.groupBy { it.length }
            let pairs = words.map { Pair(it, it.length) }.filter { it.b % 2 == 0 }
            let head = build(round)
            let add = { x: Int -> x + round }
            total += words.size + byLength.size + pairs.size + (head?.value ?? 0) + add(1)
            if round % 25 == 0 {
                kept.add(words[round % 500].uppercase())
            }
        }
        println(total)
        println(kept)
        println(deep(2000).sum())
    """.trimIndent()

    @Test
    fun `native programs give back memory`() {
        if (!hasZig) return
        val err = StringBuilder()
        val out = StringBuilder()
        val code = runNative(garbage.replace("ROUNDS", "2000"), "test.zyn", { out.append(it) }, { err.append(it) },
            environment = mapOf("ZYN_GC_STATS" to "1"))
        assertEquals(0, code, err.toString())
        // About 260 MB of garbage in all (without collecting, the heap would grow that big), while the heap stays small
        val stats = Regex("""gc: (\d+) collections, peak heap ([\d.]+) MB""").find(err)
        assertTrue(stats != null, err.toString())
        assertTrue(stats.groupValues[1].toInt() > 5, err.toString())
        assertTrue(stats.groupValues[2].toDouble() < 100, err.toString())
    }

    @Test
    fun `the garbage collector keeps everything that's used`() {
        if (!hasZig) return
        // Collect after every 4 KB, so anything the collector missed would show up as wrong output
        val program = garbage.replace("ROUNDS", "100")
        val expected = interpret(program)
        val out = StringBuilder()
        val err = StringBuilder()
        val code = runNative(program, "test.zyn", { out.append(it) }, { err.append(it) }, environment = mapOf("ZYN_GC_THRESHOLD" to "4096"))
        assertEquals(0, code, err.toString())
        assertEquals(expected.out, out.toString())
    }

    @Test
    fun `examples with imports and tests`() {
        for ((dir, name) in listOf("examples" to "tour.zyn", "examples/m9-project" to "main.zyn")) {
            for (mode in listOf(Mode.RUN, Mode.TEST)) {
                val code = Backends.run(File("$dir/$name").readText(), name, {}, {}, mode, ModuleLoader(File(dir)))
                assertEquals(0, code, "$dir/$name in $mode mode")
            }
        }
    }

    @Test
    fun `Zyn can download Zig`() {
        // Downloads 80 MB, so only when asked: ZYN_TEST_ZIG_DOWNLOAD=1
        if (System.getenv("ZYN_TEST_ZIG_DOWNLOAD") != "1") return
        val dir = kotlin.io.path.createTempDirectory("zyn-zig").toFile()
        val zig = ZigDownload.install(File(dir, "zig"), log = {})
        val p = ProcessBuilder(zig.path, "version").redirectErrorStream(true).start()
        assertEquals(ZigDownload.VERSION, p.inputStream.bufferedReader().readText().trim())
        // A second time, it's already there
        assertEquals(zig, ZigDownload.install(File(dir, "zig"), log = { throw AssertionError("downloaded again") }))
        dir.deleteRecursively()
    }

    @Test
    fun `command-line arguments`() {
        val args = listOf("one", "two words", "--flag", "ünïcödé")
        fun outputs(program: String, args: List<String>): List<String> {
            val results = mutableListOf<String>()
            val i = StringBuilder()
            assertEquals(0, Zyn.run(program, "test.zyn", { i.append(it) }, {}, args = args))
            results += i.toString()
            val c = StringBuilder()
            assertEquals(0, runCompiled(program, "test.zyn", { c.append(it) }, {}, programArgs = args))
            results += c.toString()
            if (hasZig) {
                val n = StringBuilder()
                assertEquals(0, runNative(program, "test.zyn", { n.append(it) }, {}, programArgs = args))
                results += n.toString()
            }
            return results
        }
        // fn main(argv: List<String>) and args() see the same list (a parameter named args would hide args())
        val withMain = "fn main(argv: List<String>) {\n    println(argv)\n    println(argv.size)\n    println(args() == argv)\n    println(argv[1].length)\n}\n"
        for (out in outputs(withMain, args)) assertEquals("[one, two words, --flag, ünïcödé]\n4\ntrue\n9\n", out)
        // A script reads them with args(); with none, the list is empty
        for (out in outputs("println(args())\nprintln(args().isEmpty())\n", emptyList())) assertEquals("[]\ntrue\n", out)
        // fn main() without parameters still works
        for (out in outputs("fn main() {\n    println(\"no args needed\")\n}\n", args)) assertEquals("no args needed\n", out)
    }

    @Test
    fun `main takes nothing or the arguments`() {
        for (bad in listOf("fn main(n: Int) {}", "fn main(a: List<String>, b: Int) {}", "fn main(args: List<Int>) {}")) {
            val err = StringBuilder()
            assertEquals(65, Zyn.run(bad, "test.zyn", {}, { err.append(it) }), bad)
            assertContains(err.toString(), "main() takes no parameters, or the command-line arguments: fn main(args: List<String>)")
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
