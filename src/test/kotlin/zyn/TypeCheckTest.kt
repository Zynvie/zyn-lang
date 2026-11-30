package zyn

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class TypeCheckTest {
    private fun run(source: String): String {
        val out = StringBuilder()
        val err = StringBuilder()
        val code = Backends.run(source.trimIndent(), "test.zyn", { out.append(it) }, { err.append(it) })
        assertEquals(0, code, "Program failed:\n$err")
        return out.toString()
    }

    /** Returns the type errors. Also checks that nothing ran. */
    private fun typeError(source: String): String {
        val out = StringBuilder()
        val err = StringBuilder()
        val code = Backends.run(source.trimIndent(), "test.zyn", { out.append(it) }, { err.append(it) })
        assertEquals(65, code, "Expected a type error, but got exit code $code. Output: $out $err")
        assertEquals("", out.toString(), "Nothing should run when there are type errors")
        assertContains(err, "Type error")
        return err.toString()
    }

    // ---- Errors are found before running ----

    @Test
    fun `errors are found before anything runs`() {
        val error = typeError("println(\"this would print first\")\nlet x: Int = \"oops\"")
        assertContains(error, "Expected a value of type Int, but got String")
    }

    @Test
    fun `errors in functions that are never called are found`() {
        assertContains(typeError("fn neverCalled(): Int = \"oops\"\nprintln(1)"), "'neverCalled' must return Int, but got String")
    }

    @Test
    fun `several errors are reported at once`() {
        val error = typeError("let a: Int = true\nlet b: String = 5")
        assertContains(error, "Bool")
        assertContains(error, "but got Int")
    }

    // ---- Inference ----

    @Test
    fun `types are inferred`() {
        assertContains(typeError("let x = 5\nlet y: String = x"), "Expected a value of type String, but got Int")
        assertContains(typeError("let xs = [1, 2, 3]\nlet s: String = xs[0]"), "but got Int")
        assertContains(typeError("let names = [\"a\"].map { it.length }\nlet s: List<String> = names"), "but got List<Int>")
    }

    @Test
    fun `empty collections learn their types from later use`() {
        val program = """
            let counts = mutableMapOf()
            for word in ["a", "b", "a"] {
                counts[word] = (counts[word] ?? 0) + 1
            }
            println(counts)
        """
        assertEquals("[a: 2, b: 1]\n", run(program))
        assertContains(typeError("let counts = mutableMapOf()\ncounts[\"a\"] = 1\ncounts[2] = 1"), "Map key must be String, but got Int")
    }

    @Test
    fun `function return types are inferred from expression bodies`() {
        assertContains(typeError("fn double(x: Int) = x * 2\nlet s: String = double(2)"), "but got Int")
    }

    @Test
    fun `list items must have one type`() {
        assertContains(typeError("let xs = [1, \"two\"]"), "List items have different types: Int and String")
    }

    // ---- Null safety ----

    @Test
    fun `nullable values can't be used directly`() {
        val error = typeError("let name: String? = null\nprintln(name.length)")
        assertContains(error, "Use '?.length'")
    }

    @Test
    fun `smart casts after a null check`() {
        val program = """
            fn describe(name: String?): String {
                if name != null {
                    return "{name} has {name.length} letters"
                }
                return "no name"
            }
            fn shout(name: String?): String {
                if name == null { return "silence" }
                return name.uppercase()
            }
            fn both(a: String?, b: String?): Int {
                if a != null && b != null {
                    return a.length + b.length
                }
                return 0
            }
            println(describe("Ada"))
            println(describe(null))
            println(shout("hi"))
            println(both("ab", "c"))
        """
        assertEquals("Ada has 3 letters\nno name\nHI\n3\n", run(program))
    }

    @Test
    fun `no smart cast for var`() {
        assertContains(typeError("var x: String? = \"a\"\nif x != null {\n  println(x.length)\n}"), "might be null")
    }

    @Test
    fun `null can't go where it isn't allowed`() {
        assertContains(typeError("fn f(s: String): Int = s.length\nf(null)"), "Argument 's' of 'f' must be String, but got null")
        assertContains(typeError("let x = null"), "Can't tell the type from null alone")
    }

    @Test
    fun `map lookups might be null`() {
        assertContains(typeError("let ages = [\"Ada\": 36]\nlet age: Int = ages[\"Ada\"]"), "Expected a value of type Int, but got Int?")
        assertEquals("36\n", run("let ages = [\"Ada\": 36]\nlet age: Int = ages[\"Ada\"] ?? 0\nprintln(age)"))
    }

    // ---- Generics ----

    @Test
    fun `generic functions`() {
        val program = """
            fn firstOrNull<T>(items: List<T>): T? {
                if items.isEmpty() { return null }
                return items[0]
            }
            fn twice<T>(x: T, f: (T) -> T): T = f(f(x))
            let n: Int? = firstOrNull([1, 2])
            let s: String? = firstOrNull(["a"])
            println(n)
            println(s)
            println(twice(3) { it * 10 })
            println(twice("ab") { it + "!" })
        """
        assertEquals("1\na\n300\nab!!\n", run(program))
        assertContains(typeError("fn id<T>(x: T): T = x\nlet s: String = id(5)"), "but got Int")
    }

    @Test
    fun `generic data types and enums`() {
        val program = """
            data Box<T>(value: T)
            enum Option<T> {
                Some(value: T)
                None
            }
            fn orElse<T>(o: Option<T>, fallback: T): T = match o {
                Some(v) -> v
                None -> fallback
            }
            let b = Box(42)
            let n: Int = b.value
            println(n)
            println(orElse(Some("yes"), "no"))
            println(orElse(None, "no"))
        """
        assertEquals("42\nyes\nno\n", run(program))
        assertContains(typeError("data Box<T>(value: T)\nlet s: String = Box(1).value"), "but got Int")
    }

    @Test
    fun `explicit type arguments`() {
        assertContains(typeError("let names = mutableListOf<String>()\nnames.add(5)"), "Argument 'item' of 'add' must be String, but got Int")
    }

    // ---- match ----

    @Test
    fun `match must cover every variant`() {
        val program = """
            enum Shape {
                Circle(radius: Float)
                Rect(w: Float, h: Float)
                Empty
            }
            fn area(s: Shape): Float = match s {
                Circle(r) -> r * r
            }
        """
        assertContains(typeError(program), "Missing: Rect, Empty")
    }

    @Test
    fun `guards don't count toward covering`() {
        val program = """
            enum Sign { Plus, Minus }
            fn f(s: Sign, x: Int): Int = match s {
                Plus if x > 0 -> 1
                Minus -> 2
            }
        """
        assertContains(typeError(program), "Missing: Plus")
    }

    @Test
    fun `match on Bool and nullable values`() {
        assertContains(typeError("fn f(b: Bool): Int = match b {\n  true -> 1\n}"), "Missing: false")
        assertContains(typeError("enum C { A }\nfn f(c: C?): Int = match c {\n  A -> 1\n}"), "Missing: null")
        val program = """
            fn describe(name: String?): String = match name {
                null -> "nobody"
                n -> "{n} ({n.length})"
            }
            println(describe(null))
            println(describe("Ada"))
        """
        assertEquals("nobody\nAda (3)\n", run(program))
    }

    @Test
    fun `match branches must agree when the value is used`() {
        assertContains(typeError("let x = match 1 {\n  1 -> \"one\"\n  _ -> 2\n}"), "The branches of 'match' have different types")
        // ...but not when the value is thrown away
        assertEquals("one\n", run("match 1 {\n  1 -> println(\"one\")\n  _ -> 2\n}"))
    }

    @Test
    fun `patterns must fit the value`() {
        assertContains(typeError("match \"hi\" {\n  1 -> 1\n  _ -> 2\n}"), "The pattern 1 is Int, so it can't match a String")
        assertContains(typeError("enum A { X }\nenum B { Y }\nmatch X {\n  Y -> 1\n  _ -> 2\n}"), "'Y' is a B, but the value being matched is a A")
    }

    @Test
    fun `fields of enum values need match`() {
        assertContains(typeError("enum S { Circle(r: Float) }\nlet s = Circle(1.0)\nprintln(s.r)"), "Use match")
    }

    // ---- is ----

    @Test
    fun `is checks types and variants`() {
        val program = """
            enum Result { Ok(value: Int), Err(message: String) }
            let r = Err("bad")
            println(r is Err)
            println(r is Result.Ok)
            let x: Any = "text"
            println(x is String)
            println(x is Int)
        """
        assertEquals("true\nfalse\ntrue\nfalse\n", run(program))
    }

    // ---- Other checks ----

    @Test
    fun `operators need the right types`() {
        assertContains(typeError("let x = \"a\" - 1"), "Cannot use '-' on String and Int")
        assertContains(typeError("let x = 1 < \"a\""), "Cannot compare Int and String")
        assertContains(typeError("let x = 1 == \"a\""), "is always false")
        assertContains(typeError("let x = !5"), "'!' needs a Bool")
    }

    @Test
    fun `read-only collections can't be changed`() {
        assertContains(typeError("let xs = [1, 2]\nxs.add(3)"), "read-only")
        assertContains(typeError("let m = [\"a\": 1]\nm[\"b\"] = 2"), "read-only")
    }

    @Test
    fun `lambda parameter types come from where the lambda is used`() {
        assertContains(typeError("let xs = [1, 2].map { it.uppercase() }"), "Int has no member 'uppercase'")
        assertEquals("[A, B]\n", run("println([\"a\", \"b\"].map { it.uppercase() })"))
    }

    @Test
    fun `numbers for sum and sqrt`() {
        assertContains(typeError("let x = [\"a\"].sum()"), "needs Int or Float")
        assertEquals("6\n2.5\n", run("println([1, 2, 3].sum())\nprintln([2.0, 3.0].average())"))
    }

    @Test
    fun `unit functions can't return values`() {
        assertContains(typeError("fn f() {\n  return 5\n}"), "has no return type, so it can't return a value")
    }
}
