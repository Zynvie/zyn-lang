package zyn

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** zyn fmt: one style, and never a change to what the code means. */
class FormatterTest {
    private fun fmt(source: String) = Formatter.format(source.trimIndent())

    /** The program's tokens (with the lexer's line breaks), which formatting must never change. */
    private fun tokens(source: String) = Lexer(source).tokenize().map { it.type to it.text }

    @Test
    fun spacing() {
        assertEquals("let x = 1 + 2 * 3\n", fmt("let   x=1+2*3"))
        assertEquals("fn add(a: Int, b: Int): Int = a + b\n", fmt("fn add( a:Int,b :Int ):Int=a+b"))
        assertEquals("let xs = [1, 2, 3].map { it * 2 }\n", fmt("let xs=[1,2,3].map{it*2}"))
        assertEquals("let m = mutableListOf<String>()\nlet e: Map<String, List<Int>> = [:]\n", fmt("let m = mutableListOf < String > ( )\nlet e:Map<String,List<Int>> = [ : ]"))
        assertEquals("for i in 0..<10 {\n    println(-i)\n}\n", fmt("for i in 0 ..< 10{\nprintln( - i )\n}"))
        assertEquals("let ok = !done && a < b\n", fmt("let ok = ! done&&a<b"))
        assertEquals("let n = user?.name ?? \"none\"\n", fmt("let n=user ?. name??\"none\""))
        assertEquals("class Dog(name: String) : Animal(name), Pet {\n}\n", fmt("class Dog( name:String ):Animal( name ),Pet{\n}"))
        assertEquals("@Listen(level = 3)\nfn f(s: String?): Int? = s?.length\n", fmt("@ Listen( level=3 )\nfn f(s:String ?):Int ?=s?.length"))
        assertEquals("let f = { a: Int, b: Int -> a + b }\n", fmt("let f={a:Int,b:Int->a+b}"))
        assertEquals("let x = list[0] + (2 - 1)\n", fmt("let x = list [0]+( 2-1 )"))
        assertEquals("println(5 |> double |> addOne)\n", fmt("println(5|>double|>addOne)"))
        assertEquals("import geometry.{Point, distance}\n", fmt("import geometry.{ Point,distance }"))
        // Lined-up arrows in a match stay lined up
        val arms = "let s = match n {\n    0     -> \"zero\"\n    1..<9 -> \"small\"\n    _ -> \"big\"\n}\n"
        assertEquals(arms, Formatter.format(arms))
    }

    @Test
    fun indentation() {
        assertEquals(
            """
            fn sign(n: Int): String {
                if n > 0 {
                    return "positive"
                } else {
                    return match n {
                        0 -> "zero"
                        _ ->
                            "negative"
                    }
                }
            }
            """.trimIndent() + "\n",
            fmt("""
                fn sign(n: Int): String {
                if n > 0 {
                        return "positive"
                  } else {
                return match n {
                  0 -> "zero"
                  _ ->
                  "negative"
                }
                }
                }
            """),
        )
        // Lines inside brackets, and lines that continue the one before
        assertEquals(
            """
            let total = add(
                1,
                2,
            ) +
                3
            let evens = (1..20)
                |> filter { it % 2 == 0 }
                |> map { n ->
                    n * n
                }
            """.trimIndent() + "\n",
            fmt("""
                let total = add(
                1,
                      2,
                ) +
                3
                let evens = (1..20)
                |> filter { it % 2 == 0 }
                |> map { n ->
                n * n
                }
            """),
        )
    }

    @Test
    fun `comments and blank lines`() {
        assertEquals(
            """
            // A program


            import util.text


            fn f() {
                let a = 1   // aligned
                let bb = 2  // comments
                /* a block */
                println(a + bb)
                // done
            }


            // the end
            """.trimIndent() + "\n",
            fmt("""
                // A program


                import util.text
                fn_placeholder
            """.replace("fn_placeholder", "") + """

                fn f() {

                  let a = 1   // aligned
                  let bb = 2  // comments
                      /* a block */
                  println(a + bb)
                // done

                }



                // the end


            """),
        )
    }

    @Test
    fun `strings are left alone`() {
        val source = "let poem = \"\"\"\n        Keep  this\n          as it is {x+1}\n        \"\"\"\nprintln(\"a  {b+c}  d\")\n"
        assertEquals(source, Formatter.format(source))
    }

    @Test
    fun `code with a syntax error isn't formatted`() {
        assertFailsWith<ZynError> { Formatter.format("let x = (1 +") }
    }

    /** Every Zyn file of the repository, and every Zyn example in the docs. */
    private fun allZyn(): List<Pair<String, String>> {
        val files = listOf(File("examples"), File("src/test/resources")).flatMap { d ->
            d.walkTopDown().filter { it.isFile && it.name.endsWith(".zyn") }.toList()
        }.map { it.path to it.readText() }
        val docs = File("docs").listFiles { f -> f.name.endsWith(".md") }!!.flatMap { f ->
            Regex("```zyn([^\n]*)\n(.*?)\n```", RegexOption.DOT_MATCHES_ALL).findAll(f.readText())
                .filter { "ignore" !in it.groupValues[1] && "build" !in it.groupValues[1] }
                .mapIndexed { i, m -> "${f.name} #$i" to m.groupValues[2] + "\n" }.toList()
        }
        return files + docs
    }

    @Test
    fun `formatting never changes the program, and formatting twice changes nothing more`() {
        var count = 0
        for ((name, source) in allZyn()) {
            val formatted = try {
                Formatter.format(source)
            } catch (e: ZynError) {
                continue // examples of mistakes
            }
            assertEquals(tokens(source), tokens(formatted), "$name: the tokens changed:\n$formatted")
            assertEquals(formatted, Formatter.format(formatted), "$name: formatting again changed it")
            count++
        }
        assert(count > 100) { "Only $count files" }
    }
}
