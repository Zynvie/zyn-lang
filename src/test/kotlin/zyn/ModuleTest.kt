package zyn

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class ModuleTest {
    private class Result(val code: Int, val out: String, val err: String)

    private fun run(source: String, files: Map<String, String> = emptyMap(), mode: Mode = Mode.RUN): Result {
        val out = StringBuilder()
        val err = StringBuilder()
        val code = Backends.run(source.trimIndent(), "main.zyn", { out.append(it) }, { err.append(it) }, mode,
            ModuleLoader(null, files.mapValues { it.value.trimIndent() }))
        return Result(code, out.toString(), err.toString())
    }

    private val geometry = """
        data Point(x: Float, y: Float)
        let origin = Point(0.0, 0.0)
        fn distance(a: Point, b: Point): Float = sqrt(pow(b.x - a.x, 2) + pow(b.y - a.y, 2))
        enum Direction { North, South }
        fn Point.moved(dx: Float): Point = Point(x + dx, y)
    """

    @Test
    fun `import names from a module`() {
        val r = run("""
            import geometry.{Point, distance, origin}
            println(distance(origin, Point(3.0, 4.0)))
        """, mapOf("geometry.zyn" to geometry))
        assertEquals(0, r.code, r.err)
        assertEquals("5.0\n", r.out)
    }

    @Test
    fun `import a whole module`() {
        val r = run("""
            import geometry
            println(geometry.distance(geometry.origin, geometry.Point(0.0, 2.0)))
        """, mapOf("geometry.zyn" to geometry))
        assertEquals(0, r.code, r.err)
        assertEquals("2.0\n", r.out)
    }

    @Test
    fun `importing an enum brings its variants`() {
        val r = run("""
            import geometry.{Direction}
            let d = North
            println(match d {
                North -> "up"
                South -> "down"
            })
        """, mapOf("geometry.zyn" to geometry))
        assertEquals(0, r.code, r.err)
        assertEquals("up\n", r.out)
    }

    @Test
    fun `importing extension functions`() {
        val r = run("""
            import geometry.{Point, moved}
            println(Point(1.0, 1.0).moved(2.0))
        """, mapOf("geometry.zyn" to geometry))
        assertEquals(0, r.code, r.err)
        assertEquals("Point(x=3.0, y=1.0)\n", r.out)
    }

    @Test
    fun `modules in folders and modules importing modules`() {
        val files = mapOf(
            "utils/text.zyn" to "import utils.chars.{isVowel}\nfn vowels(s: String): Int = s.toList().count { isVowel(it) }",
            "utils/chars.zyn" to "fn isVowel(c: Char): Bool = \"aeiou\".contains(c)",
        )
        val r = run("import utils.text.{vowels}\nprintln(vowels(\"programming\"))", files)
        assertEquals(0, r.code, r.err)
        assertEquals("3\n", r.out)
    }

    @Test
    fun `a module runs once`() {
        val files = mapOf(
            "counter.zyn" to "println(\"loading counter\")\nlet start = 10",
            "a.zyn" to "import counter.{start}\nlet a = start + 1",
        )
        val r = run("import counter.{start}\nimport a.{a}\nprintln(a + start)", files)
        assertEquals(0, r.code, r.err)
        assertEquals("loading counter\n21\n", r.out)
    }

    @Test
    fun `type errors in a module point at that module`() {
        val r = run("import broken.{f}\nprintln(f())", mapOf("broken.zyn" to "fn f(): Int = \"oops\""))
        assertEquals(65, r.code)
        assertContains(r.err, "--> broken.zyn:1:15")
        assertContains(r.err, "fn f(): Int = \"oops\"")
    }

    @Test
    fun `missing names and modules`() {
        assertContains(run("import geometry.{nope}", mapOf("geometry.zyn" to geometry)).err, "'geometry' has nothing named 'nope'")
        assertContains(run("import nowhere").err, "Can't find the module 'nowhere'")
    }

    @Test
    fun `circular imports`() {
        val r = run("import a.{x}", mapOf("a.zyn" to "import b.{y}\nlet x = 1", "b.zyn" to "import a.{x}\nlet y = 2"))
        assertContains(r.err, "import each other in a circle: a.zyn -> b.zyn -> a.zyn")
    }

    @Test
    fun `imports must come first`() {
        assertContains(run("let x = 1\nimport geometry", mapOf("geometry.zyn" to geometry)).err, "Imports must come at the top of the file")
    }

    // ---- Tests ----

    private val withTests = """
        fn double(x: Int): Int = x * 2

        println("this is skipped by zyn test")

        test "doubling works" {
            assertEq(double(2), 4)
        }

        test "this one fails" {
            assertEq(double(3), 7)
        }

        test "assert with a message" {
            assert(double(1) == 2, "one doubled is two")
        }

        test "a crash fails only its own test" {
            let xs = [1]
            println(xs[5])
        }
    """

    @Test
    fun `zyn test runs the test blocks`() {
        val r = run(withTests, mode = Mode.TEST)
        assertEquals(1, r.code)
        assertContains(r.out, "Running 4 tests in main.zyn")
        assertContains(r.out, "✓ doubling works")
        assertContains(r.out, "✗ this one fails")
        assertContains(r.out, "Assertion failed: expected 7, but got 6")
        assertContains(r.out, "✓ assert with a message")
        assertContains(r.out, "✗ a crash fails only its own test")
        assertContains(r.out, "Index 5 is out of bounds")
        assertContains(r.out, "2 passed, 2 failed")
        assert("this is skipped" !in r.out)
    }

    @Test
    fun `zyn run skips the tests`() {
        val r = run(withTests)
        assertEquals(0, r.code, r.err)
        assertEquals("this is skipped by zyn test\n", r.out)
    }

    @Test
    fun `asserts work outside tests too`() {
        val r = run("assertEq(\"1\", \"2\")")
        assertEquals(70, r.code)
        assertContains(r.err, "Assertion failed: expected \"2\", but got \"1\"")
    }

    @Test
    fun `test bodies are type checked`() {
        val r = run("test \"bad\" {\n  assertEq(1, \"one\")\n}", mode = Mode.TEST)
        assertEquals(65, r.code)
        assertContains(r.err, "Argument 'expected' of 'assertEq' must be Int, but got String")
    }

    @Test
    fun `no tests`() {
        assertContains(run("let x = 1", mode = Mode.TEST).out, "No tests in main.zyn")
    }

    @Test
    fun `fields of a type that isn't imported can be read`() {
        val r = run("""
            import shapes.{Box}
            println(Box(Inner(4)).inner.size)
        """.replace("Box(Inner(4))", "make()").replace("{Box}", "{Box, make}"), mapOf("shapes.zyn" to """
            data Inner(size: Int)
            data Box(inner: Inner)
            fn make(): Box = Box(Inner(4))
        """))
        assertEquals(0, r.code, r.err)
        assertEquals("4\n", r.out)
    }

    @Test
    fun `an extension function on an enum whose variants have a field of the same name`() {
        val r = run("""
            import nodes.{Node, Pos, pos}
            let n: Node = Leaf(Pos(7))
            println(n.pos().line)
            println(Pair(Leaf(Pos(1)), Pos(9)).pos())
        """, mapOf("nodes.zyn" to """
            data Pos(line: Int)
            enum Node {
                Leaf(pos: Pos)
                Pair(first: Node, pos: Pos)
            }
            fn Node.pos(): Pos = match this {
                Leaf(p) -> p
                Pair(_, p) -> p
            }
        """))
        assertEquals(0, r.code, r.err)
        assertEquals("7\nPos(line=9)\n", r.out)
    }
}
