package zyn

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class DataTest {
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
    fun `data types`() {
        val program = """
            data User(name: String, age: Int)
            let ada = User("Ada", 36)
            println(ada)
            println(ada.name)
            let older = ada.copy(age = 37)
            println(older)
            println(ada == User("Ada", 36))
            println(ada == older)
        """
        assertEquals("User(name=Ada, age=36)\nAda\nUser(name=Ada, age=37)\ntrue\nfalse\n", run(program))
    }

    @Test
    fun `named arguments and defaults`() {
        val program = """
            data Config(host: String = "localhost", port: Int = 8080)
            println(Config())
            println(Config(port = 3000))
            fn greet(name: String, greeting: String = "Hello"): String = "{greeting}, {name}!"
            println(greet("Ada"))
            println(greet(greeting = "Hi", name = "Linus"))
        """
        assertEquals(
            "Config(host=localhost, port=8080)\nConfig(host=localhost, port=3000)\nHello, Ada!\nHi, Linus!\n",
            run(program),
        )
    }

    @Test
    fun `data as map keys and in lists`() {
        val program = """
            data Point(x: Int, y: Int)
            let visited = mutableMapOf()
            visited[Point(1, 2)] = "home"
            println(visited[Point(1, 2)])
            println([Point(1, 1), Point(1, 1), Point(2, 2)].distinct().size)
        """
        assertEquals("home\n2\n", run(program))
    }

    @Test
    fun `field types are checked`() {
        assertContains(runError("data User(name: String)\nUser(5)"), "Field 'name' of 'User' must be String, but got Int")
    }

    @Test
    fun `missing and unknown arguments`() {
        assertContains(runError("data User(name: String, age: Int)\nUser(\"Ada\")"), "'User' is missing the argument 'age'")
        assertContains(runError("data User(name: String)\nUser(nmae = \"Ada\")"), "'User' has no parameter named 'nmae'")
    }

    @Test
    fun `simple enums`() {
        val program = """
            enum Color { Red, Green, Blue }
            let c = Green
            println(c)
            println(c == Color.Green)
            println(Color.entries)
        """
        assertEquals("Green\ntrue\n[Red, Green, Blue]\n", run(program))
    }

    @Test
    fun `enums with data and match`() {
        val program = """
            enum Shape {
                Circle(radius: Float)
                Rect(width: Float, height: Float)
                Empty
            }

            fn area(shape: Shape): Float = match shape {
                Circle(r)  -> 3.0 * r * r
                Rect(w, h) -> w * h
                Empty      -> 0.0
            }

            fn describe(shape: Shape): String = match shape {
                Rect(w, h) if w == h -> "a square"
                Rect(_, _)           -> "a rectangle"
                Circle               -> "a circle"
                Empty                -> "nothing"
            }

            for s in [Circle(1.0), Rect(2.0, 2.0), Rect(2.0, 3.0), Empty] {
                println("{describe(s)}: {area(s)}")
            }
        """
        assertEquals("a circle: 3.0\na square: 4.0\na rectangle: 6.0\nnothing: 0.0\n", run(program))
    }

    @Test
    fun `match on values and ranges`() {
        val program = """
            fn ageGroup(age: Int): String = match age {
                0..<13  -> "child"
                13..<20 -> "teen"
                _       -> "adult"
            }
            fn describe(x: Int): String = match x {
                0 -> "zero"
                -1 -> "minus one"
                n if n % 2 == 0 -> "even {n}"
                n -> "odd {n}"
            }
            println(ageGroup(8))
            println(ageGroup(15))
            println(ageGroup(40))
            println(describe(0))
            println(describe(-1))
            println(describe(4))
            println(describe(7))
        """
        assertEquals("child\nteen\nadult\nzero\nminus one\neven 4\nodd 7\n", run(program))
    }

    @Test
    fun `match on strings and chars`() {
        val program = """
            fn kind(c: Char): String = match c {
                'a'..'z' -> "lower"
                'A'..'Z' -> "upper"
                _ -> "other"
            }
            println(kind('q'))
            println(kind('Q'))
            println(kind('1'))
        """
        assertEquals("lower\nupper\nother\n", run(program))
    }

    @Test
    fun `match without a subject`() {
        val program = """
            fn sign(x: Int): String = match {
                x > 0 -> "positive"
                x < 0 -> "negative"
                _ -> "zero"
            }
            println(sign(5))
            println(sign(0))
        """
        assertEquals("positive\nzero\n", run(program))
    }

    @Test
    fun `match arms can be blocks`() {
        val program = """
            let n = 3
            let message = match n {
                1 -> "one"
                _ -> {
                    let doubled = n * 2
                    "{n} doubled is {doubled}"
                }
            }
            println(message)
        """
        assertEquals("3 doubled is 6\n", run(program))
    }

    @Test
    fun `destructuring data types and nested patterns`() {
        val program = """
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
        """
        assertEquals("Tim (minor) logged in\nAda logged in\nsomeone logged out\n", run(program))
    }

    @Test
    fun `match branches can continue, return and assign`() {
        val program = """
            fn firstNegative(xs: List<Int>): Int {
                for x in xs {
                    match x {
                        0 -> continue
                        n if n < 0 -> return n
                        _ -> {}
                    }
                }
                return 0
            }
            println(firstNegative([0, 3, -2, -5]))
            var mode = "idle"
            match 1 {
                1 -> mode = "running"
                _ -> {}
            }
            println(mode)
        """
        assertEquals("-2\nrunning\n", run(program))
    }

    @Test
    fun `break in a match branch still needs a loop`() {
        assertContains(runError("match 1 {\n  _ -> break\n}"), "'break' can only be used inside a loop")
    }

    @Test
    fun `no matching branch`() {
        assertContains(runError("match 5 {\n  1 -> \"one\"\n}"), "'match' doesn't cover every Int. Add a '_ ->' branch")
    }

    @Test
    fun `wrong number of fields in a pattern`() {
        val program = """
            enum Shape { Circle(radius: Float) }
            match Circle(1.0) {
                Circle(a, b) -> 1
            }
        """
        assertContains(runError(program), "'Circle' has 1 field, but the pattern lists 2")
    }

    @Test
    fun `typo in a variant name`() {
        assertContains(runError("enum Color { Red }\nmatch Red {\n  Rde -> 1\n}"), "Unknown variant or type 'Rde'")
    }

    @Test
    fun `shared variant names must be qualified`() {
        val program = """
            enum Shape { Empty, Dot }
            enum Box { Empty, Full }
            println(Shape.Empty)
            println(Empty)
        """
        assertContains(runError(program), "'Empty' is a variant of Shape and Box. Write Shape.Empty or Box.Empty")
    }

    @Test
    fun `else is not a match branch`() {
        assertContains(runError("match 1 {\n  else -> 2\n}"), "Use '_'")
    }

    @Test
    fun `types can be used before they are declared`() {
        val program = """
            fn origin(): Point = Point(0, 0)
            println(origin())
            data Point(x: Int, y: Int)
        """
        assertEquals("Point(x=0, y=0)\n", run(program))
    }

    @Test
    fun `type annotations with user types`() {
        assertContains(runError("data A(x: Int)\ndata B(x: Int)\nlet a: A = B(1)"), "Expected a value of type A, but got B")
    }
}
