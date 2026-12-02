package zyn

import zyndocs.DocsProblem
import zyndocs.ExampleRunner
import zyndocs.Markdown
import zyndocs.Site
import zyndocs.StdlibReference
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The documentation site (docs/): every example in it runs as the page says, and every link works. */
class DocsTest {
    private fun render(markdown: String): String = Markdown("test", ExampleRunner("test.md")) { "" }.render(markdown.trimIndent())

    @Test
    fun `the docs build, with every example working`() {
        val out = kotlin.io.path.createTempDirectory("zyn-docs").toFile()
        val site = Site(File("docs"))
        val pages = site.build(out)
        assertEquals(emptyList(), site.problems, site.problems.joinToString("\n\n"))
        assertTrue(pages.size > 10)
        assertTrue(File(out, "index.html").isFile && File(out, "assets/search-index.js").isFile)
        out.deleteRecursively()
    }

    @Test
    fun `every built-in function is in the reference`() {
        val entries = StdlibReference.entries()
        assertEquals(emptyList(), entries.filter { it.description == null }.map { it.key })
        assertTrue(entries.any { it.key == "Iterable.map" } && entries.any { it.key == "Result.getOrElse" })
    }

    @Test
    fun `examples show what they print`() {
        val html = render("""
            ```zyn
            println(1 + 2)
            ```
        """)
        assertContains(html, "<pre>3</pre>")
    }

    @Test
    fun `examples that don't do what they say are problems`() {
        val wrong = assertFailsWith<DocsProblem> { render("```zyn\nprintln(nope)\n```") }
        assertContains(wrong.message!!, "Unknown variable 'nope'")
        assertFailsWith<DocsProblem> { render("```zyn error\nprintln(1)\n```") }
        assertFailsWith<DocsProblem> { render("```zyn\nfn f() {\n  var x = 1\n  println(x)\n}\nf()\n```") }   // a warning
        assertFailsWith<DocsProblem> { render("```zyn nonsense\nprintln(1)\n```") }
    }

    @Test
    fun `examples can import files declared before them`() {
        val html = render("""
            ```zyn file=lib/greet.zyn
            fn hi(name: String): String = "hi {name}"
            ```

            ```zyn args="Ada"
            import lib.greet.{hi}
            println(hi(args()[0]))
            ```
        """)
        assertContains(html, "lib/greet.zyn")
        assertContains(html, "<pre>hi Ada</pre>")
    }

    @Test
    fun `zyn code is highlighted`() {
        val html = zyndocs.Highlight.zyn("fn greet(name: String) = \"Hi {name.uppercase()}\" // done")
        assertContains(html, "<span class=\"k\">fn</span>")
        assertContains(html, "<span class=\"f\">greet</span>")
        assertContains(html, "<span class=\"t\">String</span>")
        assertContains(html, "<span class=\"i\">{</span><span class=\"ie\">name.<span class=\"fc\">uppercase</span>()</span>")
        assertContains(html, "<span class=\"c\">// done</span>")
    }
}
