package zyndocs

import zyn.ZYN_VERSION
import java.io.File

const val REPO_URL = "https://github.com/Zynvie/zyn-lang"

/** A page of the site, from docs/<slug>.md. */
class Page(val slug: String, val section: String, val source: String, val label: String? = null) {
    lateinit var markdown: Markdown
    var body = ""
    val title get() = markdown.title
}

/**
 * Builds the documentation site from the [docs] folder into [out]: the pages listed in docs/toc.txt (each
 * docs/<name>.md), the files in docs/assets, and a search index. Every example is run while building, and
 * every link between pages is checked. Returns the problems found; the site is only right if there are none.
 */
class Site(private val docs: File) {
    val problems = mutableListOf<String>()

    /** docs/toc.txt: section titles, each followed by its pages (indented). */
    fun pages(): List<Page> {
        val pages = mutableListOf<Page>()
        var section = ""
        for (line in File(docs, "toc.txt").readLines()) {
            if (line.isBlank() || line.trimStart().startsWith("#")) continue
            if (!line[0].isWhitespace()) { section = line.trim(); continue }
            val slug = line.substringBefore('|').trim()
            val label = line.substringAfter('|', "").trim().ifEmpty { null }
            val file = File(docs, "$slug.md")
            if (!file.isFile) { problems += "toc.txt names $slug, but there's no docs/$slug.md"; continue }
            pages += Page(slug, section, file.readText(), label)
        }
        val listed = pages.map { "${it.slug}.md" }.toSet()
        docs.listFiles { f -> f.name.endsWith(".md") && f.name !in listed }?.forEach { problems += "docs/${it.name} isn't in toc.txt" }
        return pages
    }

    fun build(out: File): List<Page> {
        val pages = pages()
        for (page in pages) {
            lateinit var md: Markdown
            md = Markdown(page.slug, ExampleRunner("docs/${page.slug}.md")) { name ->
                when (name) {
                    "stdlib" -> StdlibReference.html(md)
                    else -> throw DocsProblem("docs/${page.slug}.md: unknown directive {{$name}}")
                }
            }
            page.markdown = md
            try {
                page.body = md.render(page.source)
            } catch (e: DocsProblem) {
                problems += e.message!!
            }
            if (md.title.isEmpty()) problems += "docs/${page.slug}.md has no # title"
        }
        checkLinks(pages)
        if (problems.isNotEmpty()) return pages

        out.deleteRecursively()
        out.mkdirs()
        File(docs, "assets").copyRecursively(File(out, "assets"), overwrite = true)
        pages.forEachIndexed { i, page ->
            File(out, "${page.slug}.html").writeText(template(page, pages, pages.getOrNull(i - 1), pages.getOrNull(i + 1)))
        }
        File(out, "assets/search-index.js").writeText("window.ZYN_SEARCH = " + searchIndex(pages) + ";\n")
        File(out, "404.html").writeText(template(notFound(), pages, null, null))
        // GitHub Pages: serve the files as they are
        File(out, ".nojekyll").writeText("")
        return pages
    }

    private fun notFound(): Page {
        val page = Page("404", "", "# Page not found\n\nThere's no page here. Try the search, or start from the [overview](index.md).")
        page.markdown = Markdown("404", ExampleRunner("404")) { "" }
        page.body = page.markdown.render(page.source)
        return page
    }

    private fun checkLinks(pages: List<Page>) {
        val ids = pages.filter { it.body.isNotEmpty() }.associate { p ->
            p.slug to (Regex("""id="([^"]+)"""").findAll(p.body).map { it.groupValues[1] }.toSet())
        }
        for (page in pages) {
            for (link in page.markdown.links) {
                val target = ids[link.page]
                when {
                    target == null -> problems += "docs/${page.slug}.md:${link.line}: link to a page that doesn't exist: ${link.page}.md"
                    link.anchor != null && link.anchor !in target -> problems += "docs/${page.slug}.md:${link.line}: ${link.page}.md has no heading #${link.anchor}"
                }
            }
        }
    }

    private fun searchIndex(pages: List<Page>): String = zyn.Json.write(pages.map { p ->
        mapOf(
            "url" to "${p.slug}.html",
            "title" to p.title,
            "section" to p.section,
            "parts" to p.markdown.sections.map { s ->
                mapOf("id" to s.id, "title" to s.title, "text" to s.text.toString().replace(Regex("\\s+"), " ").trim().take(4000))
            },
        )
    })

    private fun template(page: Page, pages: List<Page>, prev: Page?, next: Page?): String {
        val sidebar = StringBuilder()
        for ((section, inSection) in pages.groupBy { it.section }) {
            sidebar.append("<div class=\"nav-section\"><div class=\"nav-title\">").append(escape(section)).append("</div><ul>")
            for (p in inSection) {
                val current = p.slug == page.slug
                sidebar.append("<li><a href=\"${p.slug}.html\"").append(if (current) " class=\"current\" aria-current=\"page\"" else "").append(">")
                    .append(escape(p.label ?: p.title)).append("</a></li>")
            }
            sidebar.append("</ul></div>")
        }
        val toc = page.markdown.headings.filter { it.level == 2 || it.level == 3 }.joinToString("") {
            "<li class=\"toc-h${it.level}\"><a href=\"#${it.id}\">${escape(it.text)}</a></li>"
        }
        val pager = buildString {
            if (prev != null) append("<a class=\"prev\" href=\"${prev.slug}.html\"><span>Previous</span>${escape(prev.label ?: prev.title)}</a>") else append("<span></span>")
            if (next != null) append("<a class=\"next\" href=\"${next.slug}.html\"><span>Next</span>${escape(next.title)}</a>")
        }
        val description = page.markdown.sections.first().text.toString().lines().drop(1).firstOrNull { it.isNotBlank() }?.take(160) ?: "The Zyn programming language"
        val title = if (page.slug == "index") "Zyn documentation" else "${page.title} | Zyn"
        val edit = if (page.slug == "404") "" else "<a href=\"$REPO_URL/edit/main/docs/${page.slug}.md\" target=\"_blank\" rel=\"noopener\">Edit this page on GitHub</a>"
        return """<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>${escape(title)}</title>
<meta name="description" content="${escape(description)}">
<link rel="icon" href="assets/logo.svg" type="image/svg+xml">
<link rel="preconnect" href="https://fonts.googleapis.com">
<link rel="preconnect" href="https://fonts.gstatic.com" crossorigin>
<link rel="stylesheet" href="https://fonts.googleapis.com/css2?family=Inter:wght@400;500;600;700&family=JetBrains+Mono:wght@400;500;700&display=swap">
<link rel="stylesheet" href="assets/style.css">
<script>try{var t=localStorage.getItem("zyn-theme");if(t)document.documentElement.setAttribute("data-theme",t)}catch(e){}</script>
</head>
<body>
<header class="topbar">
  <button class="menu-button" type="button" aria-label="Show the list of pages" aria-expanded="false"><span></span></button>
  <a class="brand" href="index.html"><img src="assets/logo.svg" alt="" width="26" height="26">Zyn<span class="version">$ZYN_VERSION</span></a>
  <nav class="top-links">
    <a href="index.html"${if (page.slug != "stdlib") " class=\"active\"" else ""}>Docs</a>
    <a href="stdlib.html"${if (page.slug == "stdlib") " class=\"active\"" else ""}>Standard library</a>
    <a href="$REPO_URL" target="_blank" rel="noopener">GitHub</a>
  </nav>
  <div class="search">
    <input id="search" type="search" placeholder="Search the docs" autocomplete="off" spellcheck="false" aria-label="Search the docs">
    <kbd>/</kbd>
    <div class="search-results" role="listbox" hidden></div>
  </div>
  <button class="theme-toggle" type="button" aria-label="Switch between light and dark"><span></span></button>
</header>
<div class="layout">
  <aside class="sidebar"><nav aria-label="Pages">$sidebar</nav></aside>
  <main class="content">
    <article>
${page.body}
    </article>
    <nav class="pager" aria-label="Previous and next page">$pager</nav>
    <footer class="page-footer">$edit<span>Zyn $ZYN_VERSION</span></footer>
  </main>
  <aside class="toc">${if (toc.isNotEmpty()) "<div class=\"toc-title\">On this page</div><ul>$toc</ul>" else ""}</aside>
</div>
<script src="assets/search-index.js"></script>
<script src="assets/site.js"></script>
</body>
</html>
"""
    }
}

/** `./gradlew docs`: builds the site. Arguments: the docs folder and the output folder. */
fun main(args: Array<String>) {
    val docs = File(args.getOrElse(0) { "docs" })
    val out = File(args.getOrElse(1) { "build/docs" })
    val site = Site(docs)
    val start = System.currentTimeMillis()
    val pages = site.build(out)
    if (site.problems.isNotEmpty()) {
        System.err.println("The docs have ${site.problems.size} problem${if (site.problems.size == 1) "" else "s"}:\n")
        site.problems.forEach { System.err.println(it + "\n") }
        kotlin.system.exitProcess(1)
    }
    val examples = pages.sumOf { Regex("```zyn").findAll(it.source).count() }
    println("Built ${pages.size} pages with $examples examples (all checked) in ${(System.currentTimeMillis() - start) / 1000.0} s: ${out.path}/index.html")
}
