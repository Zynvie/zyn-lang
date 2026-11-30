package zyn

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class CollectionTest {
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

    /** Evaluates one expression and returns how it prints. */
    private fun eval(expr: String) = run("println($expr)").trimEnd('\n')

    @Test
    fun `list literals and indexing`() {
        assertEquals("[1, 2, 3]", eval("[1, 2, 3]"))
        assertEquals("[]", eval("[]"))
        assertEquals("2", eval("[1, 2, 3][1]"))
        assertEquals("3", eval("[1, 2, 3].size"))
        assertEquals("[a, b]", eval("[\"a\", \"b\"]"))
    }

    @Test
    fun `lists can span lines with a trailing comma`() {
        val program = """
            let names = [
                "Ada",
                "Linus",
            ]
            println(names)
        """
        assertEquals("[Ada, Linus]\n", run(program))
    }

    @Test
    fun `map literals and lookup`() {
        assertEquals("[Ada: 36, Linus: 54]", eval("[\"Ada\": 36, \"Linus\": 54]"))
        assertEquals("[:]", eval("[:]"))
        assertEquals("36", eval("[\"Ada\": 36][\"Ada\"]"))
        assertEquals("null", eval("[\"Ada\": 36][\"Bob\"]"))
        assertEquals("0", eval("[\"Ada\": 36][\"Bob\"] ?? 0"))
        assertEquals("[Ada]", eval("[\"Ada\": 36].keys"))
    }

    @Test
    fun `out of bounds`() {
        assertContains(runError("println([1, 2][5])"), "Index 5 is out of bounds for a List of size 2")
    }

    @Test
    fun `literals are read-only`() {
        assertContains(runError("let xs = [1]\nxs.add(2)"), "read-only")
        assertContains(runError("let xs = [1]\nxs[0] = 2"), "read-only")
    }

    @Test
    fun `mutable lists`() {
        val program = """
            let names = mutableListOf<String>()
            names.add("Ada")
            names.add("Linus")
            names.insert(0, "Grace")
            names[1] = "ADA"
            names.removeAt(2)
            println(names)
            let numbers = [3, 1, 2].toMutableList()
            numbers[0] += 10
            println(numbers)
        """
        assertEquals("[Grace, ADA]\n[13, 1, 2]\n", run(program))
    }

    @Test
    fun `mutable maps`() {
        val program = """
            let scores = mutableMapOf()
            scores["Ada"] = 10
            scores["Ada"] += 5
            scores["Bob"] = 3
            scores.remove("Bob")
            println(scores)
            println(scores.containsKey("Ada"))
        """
        assertEquals("[Ada: 15]\ntrue\n", run(program))
    }

    @Test
    fun `for loops over collections`() {
        val program = """
            for x in [10, 20] { print("{x} ") }
            println()
            for i, x in ["a", "b"] { print("{i}={x} ") }
            println()
            for name, age in ["Ada": 36, "Linus": 54] { print("{name} is {age}. ") }
            println()
        """
        assertEquals("10 20 \n0=a 1=b \nAda is 36. Linus is 54. \n", run(program))
    }

    @Test
    fun `map, filter and friends`() {
        assertEquals("[2, 4, 6]", eval("[1, 2, 3].map { it * 2 }"))
        assertEquals("[2, 4]", eval("(1..5).filter { it % 2 == 0 }"))
        assertEquals("3", eval("[1, 2, 3].count()"))
        assertEquals("2", eval("[1, 2, 3].count { it > 1 }"))
        assertEquals("true", eval("[1, 2, 3].any { it > 2 }"))
        assertEquals("false", eval("[1, 2, 3].all { it > 2 }"))
        assertEquals("2", eval("[1, 2, 3].find { it > 1 }"))
        assertEquals("null", eval("[1, 2, 3].find { it > 5 }"))
        assertEquals("6", eval("[1, 2, 3].sum()"))
        assertEquals("2.0", eval("[1, 2, 3].average()"))
        assertEquals("1", eval("[3, 1, 2].min()"))
        assertEquals("[1, 2, 3]", eval("[3, 1, 2].sorted()"))
        assertEquals("[3, 2, 1]", eval("[3, 1, 2].sortedDescending()"))
        assertEquals("[b, ccc]", eval("[\"ccc\", \"b\"].sortedBy { it.length }"))
        assertEquals("[1, 2]", eval("[1, 2, 3].take(2)"))
        assertEquals("[3]", eval("[1, 2, 3].drop(2)"))
        assertEquals("[1, 2]", eval("[1, 1, 2].distinct()"))
        assertEquals("1-2-3", eval("[1, 2, 3].joinToString(\"-\")"))
        assertEquals("10", eval("[1, 2, 3, 4].fold(0) { acc, x -> acc + x }"))
        assertEquals("24", eval("[1, 2, 3, 4].reduce { acc, x -> acc * x }"))
        assertEquals("[odd: [1, 3], even: [2]]", eval("[1, 2, 3].groupBy { if it % 2 == 0 { \"even\" } else { \"odd\" } }"))
        assertEquals("[[1, 2], [3]]", eval("[1, 2, 3].chunked(2)"))
        assertEquals("[1, 2, 3, 4]", eval("[1, 2] + [3, 4]"))
    }

    @Test
    fun `the tour's pipe example`() {
        val program = """
            let evens = (1..20)
                |> filter { it % 2 == 0 }
                |> map { it * it }
                |> take(3)
            println(evens)
        """
        assertEquals("[4, 16, 36]\n", run(program))
    }

    @Test
    fun `methods work as plain functions too`() {
        assertEquals("[2, 4]", eval("map([1, 2]) { it * 2 }"))
        assertEquals("HI", eval("\"hi\" |> uppercase"))
    }

    @Test
    fun `map lambdas get key and value`() {
        val program = """
            let ages = ["Ada": 36, "Linus": 54, "Tim": 12]
            println(ages.filter { name, age -> age > 18 }.keys)
            println(ages.map { name, age -> "{name}:{age}" })
        """
        assertEquals("[Ada, Linus]\n[Ada:36, Linus:54, Tim:12]\n", run(program))
    }

    @Test
    fun `strings`() {
        assertEquals("[a, b, c]", eval("\"a,b,c\".split(\",\")"))
        assertEquals("e", eval("\"hey\"[1]"))
        assertEquals("yeh", eval("\"hey\".reversed()"))
        assertEquals("42", eval("\"42\".toIntOrNull()"))
        assertEquals("null", eval("\"x\".toIntOrNull()"))
        assertEquals("ell", eval("\"hello\".substring(1, 4)"))
    }

    @Test
    fun `null, safe calls and defaults`() {
        val program = """
            let name: String? = null
            println(name?.length)
            println(name?.uppercase())
            println(name ?? "nobody")
            let other: String? = "zyn"
            println(other?.uppercase() ?? "nobody")
        """
        assertEquals("null\nnull\nnobody\nZYN\n", run(program))
    }

    @Test
    fun `null needs a nullable type`() {
        assertContains(runError("let name: String = null"), "Expected a value of type String, but got null")
        assertContains(runError("let x: String? = null\nprintln(x.length)"), "Use '?.length'")
    }

    @Test
    fun `nullable var can be assigned`() {
        assertEquals("hi\n", run("var x: String? = null\nx = \"hi\"\nprintln(x)"))
    }

    @Test
    fun `comparison still works with generics-like syntax`() {
        assertEquals("true\n", run("let a = 1\nlet b = 2\nlet c = 3\nprintln(a < b && c > b)"))
    }

    @Test
    fun `multi-line lambda inside a call`() {
        val program = """
            let result = [1, 2, 3].map({ x ->
                let doubled = x * 2
                doubled + 1
            })
            println(result)
        """
        assertEquals("[3, 5, 7]\n", run(program))
    }

    @Test
    fun `math functions`() {
        assertEquals("5.0", eval("sqrt(25)"))
        assertEquals("3", eval("abs(-3)"))
        assertEquals("2", eval("minOf(2, 7)"))
    }
}
