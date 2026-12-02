package zyndocs

/** A heading in the page's outline ("On this page"). */
class Heading(val level: Int, val id: String, val text: String)

/** A part of a page, for search: the text under one heading. */
class Section(val id: String, val title: String) {
    val text = StringBuilder()
}

/** A link to another page of the docs, checked once every page is known. */
class Link(val page: String, val anchor: String?, val line: Int)

/**
 * Turns one page's Markdown into HTML. It knows what the docs use: headings, paragraphs, lists (nested by
 * indenting), tables, code blocks (Zyn ones are run, see [CodeBlock]), callouts (`> [!TIP]`, `[!NOTE]`,
 * `[!WARNING]`), `inline code`, **bold**, *italic*, [links](other-page.md#heading) and `{{directives}}`.
 */
class Markdown(
    private val page: String,
    private val runner: ExampleRunner,
    private val directive: (String) -> String,
) {
    var title = ""
    val headings = mutableListOf<Heading>()
    val links = mutableListOf<Link>()
    /** The page's text by section, for search. */
    val sections = mutableListOf(Section("", ""))
    /** Plain text of the current section. */
    val text: StringBuilder get() = sections.last().text
    private val ids = mutableSetOf<String>()

    fun render(source: String): String = blocks(source.lines(), 1)

    /** Markdown made by the generator (not from a page's file). */
    fun blocks(source: String): String = blocks(source.lines(), 0)

    private fun blocks(lines: List<String>, firstLine: Int): String {
        val html = StringBuilder()
        var i = 0
        val paragraph = mutableListOf<String>()
        fun flush() {
            if (paragraph.isNotEmpty()) {
                html.append("<p>").append(inline(paragraph.joinToString(" ") { it.trim() }, firstLine + i)).append("</p>\n")
                paragraph.clear()
            }
        }
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()
            val lineNo = firstLine + i
            when {
                trimmed.isEmpty() -> { flush(); i++ }
                trimmed.startsWith("```") -> {
                    flush()
                    val info = trimmed.removePrefix("```")
                    val code = mutableListOf<String>()
                    val indent = line.length - line.trimStart().length
                    i++
                    while (i < lines.size && lines[i].trim() != "```") {
                        code += lines[i].let { if (it.length >= indent && it.take(indent).isBlank()) it.drop(indent) else it.trimStart() }
                        i++
                    }
                    if (i >= lines.size) throw DocsProblem("$page:$lineNo: a code block isn't closed")
                    i++
                    val block = try {
                        CodeBlock(info, code.joinToString("\n"))
                    } catch (e: IllegalArgumentException) {
                        throw DocsProblem("$page:$lineNo: ${e.message}")
                    }
                    html.append(codeBlock(block, lineNo))
                }
                trimmed.startsWith("#") -> {
                    flush()
                    val level = trimmed.takeWhile { it == '#' }.length
                    val content = trimmed.drop(level).trim()
                    if (level == 1) {
                        title = content
                        html.append("<h1>").append(inline(content, lineNo)).append("</h1>\n")
                    } else {
                        val plain = plainText(content)
                        val id = uniqueId(slug(plain))
                        if (level <= 3) headings += Heading(level, id, plain)
                        sections += Section(id, plain)
                        html.append("<h$level id=\"$id\"><a class=\"anchor\" href=\"#$id\" aria-label=\"Link to this section\">#</a>")
                            .append(inline(content, lineNo)).append("</h$level>\n")
                    }
                    text.append(plainText(content)).append('\n')
                    i++
                }
                trimmed.startsWith(">") -> {
                    flush()
                    val quoted = mutableListOf<String>()
                    while (i < lines.size && lines[i].trim().startsWith(">")) {
                        quoted += lines[i].trim().removePrefix(">").removePrefix(" ")
                        i++
                    }
                    val kind = Regex("""^\[!(TIP|NOTE|WARNING)]\s*$""").find(quoted.first())?.groupValues?.get(1)
                    if (kind != null) {
                        val label = mapOf("TIP" to "Tip", "NOTE" to "Note", "WARNING" to "Watch out")[kind]
                        html.append("<div class=\"callout ${kind.lowercase()}\"><div class=\"callout-title\">$label</div>")
                            .append(blocks(quoted.drop(1), lineNo + 1)).append("</div>\n")
                    } else {
                        html.append("<blockquote>").append(blocks(quoted, lineNo)).append("</blockquote>\n")
                    }
                }
                trimmed.startsWith("|") -> {
                    flush()
                    val rows = mutableListOf<String>()
                    while (i < lines.size && lines[i].trim().startsWith("|")) { rows += lines[i].trim(); i++ }
                    html.append(table(rows, lineNo))
                }
                isListItem(trimmed) -> {
                    flush()
                    val start = i
                    val ordered = trimmed[0].isDigit()
                    val baseIndent = line.length - line.trimStart().length
                    val items = mutableListOf<MutableList<String>>()
                    while (i < lines.size) {
                        val l = lines[i]
                        val indent = l.length - l.trimStart().length
                        if (l.isBlank()) {
                            // A blank line ends the list, unless the list goes on after it
                            val next = lines.drop(i + 1).firstOrNull { it.isNotBlank() } ?: break
                            val nextIndent = next.length - next.trimStart().length
                            if (nextIndent > baseIndent || (nextIndent == baseIndent && isListItem(next.trim()))) { items.lastOrNull()?.add(""); i++; continue }
                            break
                        }
                        if (indent == baseIndent && isListItem(l.trim())) {
                            items += mutableListOf(l.trim().replaceFirst(Regex("""^([-*]|\d+\.)\s+"""), ""))
                        } else if (indent > baseIndent && items.isNotEmpty()) {
                            items.last() += l.drop(minOf(indent, baseIndent + (if (ordered) 3 else 2)))
                        } else break
                        i++
                    }
                    val tag = if (ordered) "ol" else "ul"
                    html.append("<$tag>\n")
                    for (item in items) {
                        val inner = blocks(item, firstLine + start)
                        // A one-paragraph item doesn't need the <p>
                        val simple = inner.startsWith("<p>") && inner.indexOf("<p>", 1) < 0 && inner.trimEnd().endsWith("</p>")
                        html.append("<li>").append(if (simple) inner.trim().removePrefix("<p>").removeSuffix("</p>") else inner).append("</li>\n")
                    }
                    html.append("</$tag>\n")
                }
                trimmed.startsWith("{{") && trimmed.endsWith("}}") -> {
                    flush()
                    html.append(directive(trimmed.removeSurrounding("{{", "}}").trim()))
                    i++
                }
                trimmed.startsWith("<") && !trimmed.startsWith("<http") -> {
                    // Raw HTML, up to a blank line
                    flush()
                    while (i < lines.size && lines[i].isNotBlank()) {
                        html.append(lines[i]).append('\n')
                        text.append(plainText(lines[i].replace(Regex("<[^>]+>"), " "))).append('\n')
                        i++
                    }
                }
                else -> { paragraph += line; i++ }
            }
        }
        flush()
        return html.toString()
    }

    private fun isListItem(t: String) = Regex("""^([-*]|\d+\.)\s+\S""").containsMatchIn(t)

    private fun uniqueId(base: String): String {
        var id = base.ifEmpty { "section" }
        var n = 2
        while (!ids.add(id)) id = "$base-${n++}"
        return id
    }

    private fun table(rows: List<String>, line: Int): String {
        fun cells(row: String) = row.trim().removePrefix("|").removeSuffix("|").split(Regex("""(?<!\\)\|""")).map { it.trim().replace("\\|", "|") }
        if (rows.size < 2 || !rows[1].replace(Regex("[|:\\-\\s]"), "").isEmpty()) throw DocsProblem("$page:$line: a table needs a header row and a |---| row")
        val head = cells(rows[0])
        val sb = StringBuilder("<div class=\"table-wrap\"><table>\n<thead><tr>")
        head.forEach { sb.append("<th>").append(inline(it, line)).append("</th>") }
        sb.append("</tr></thead>\n<tbody>\n")
        for (r in rows.drop(2)) {
            sb.append("<tr>")
            cells(r).forEachIndexed { index, c -> sb.append("<td data-label=\"").append(escape(plainText(head.getOrElse(index) { "" }))).append("\">").append(inline(c, line)).append("</td>") }
            sb.append("</tr>\n")
        }
        return sb.append("</tbody></table></div>\n").toString()
    }

    private fun codeBlock(block: CodeBlock, line: Int): String {
        val outcome = try {
            runner.run(block, line)
        } catch (e: IllegalArgumentException) {
            throw DocsProblem("$page:$line: ${e.message}")
        }
        val lang = block.language.ifEmpty { "text" }
        val sb = StringBuilder("<div class=\"example\">")
        val fileName = block.file ?: if (block.mode.startsWith("build")) "build.zyn" else null
        if (fileName != null) sb.append("<div class=\"file-name\">").append(escape(fileName)).append("</div>")
        sb.append("<div class=\"code\"><button class=\"copy\" type=\"button\" aria-label=\"Copy code\">Copy</button><pre><code class=\"lang-$lang\">")
            .append(Highlight.code(lang, block.code)).append("</code></pre></div>")
        text.append(block.code).append('\n')
        if (outcome != null && block.showOutput) {
            val command = when {
                block.mode == "test" -> "zyn test main.zyn"
                block.args.isNotEmpty() -> "zyn run main.zyn " + block.args.joinToString(" ")
                else -> null
            }
            val shown = when (block.mode) {
                "error", "build-error" -> outcome.output + outcome.errors
                "warning" -> outcome.errors + "\n" + outcome.output
                else -> outcome.output
            }.trimEnd()
            if (shown.isNotEmpty() || command != null) {
                val kind = if (block.mode == "error" || block.mode == "build-error") "error" else "output"
                val label = when (block.mode) {
                    "error", "build-error" -> "Error"
                    "warning" -> "Warning and output"
                    else -> "Output"
                }
                sb.append("<div class=\"result $kind\"><div class=\"result-label\"><span>").append(label).append("</span>")
                if (command != null) sb.append("<code class=\"command\">$ ").append(escape(command)).append("</code>")
                sb.append("</div><pre>").append(colorOutput(shown)).append("</pre></div>")
            }
        }
        return sb.append("</div>\n").toString()
    }

    /** Errors and warnings in program output: their first line stands out. */
    private fun colorOutput(text: String): String = text.lines().joinToString("\n") { l ->
        when {
            Regex("""^(Type error|Syntax error|Runtime error|Panic|Assertion failed|Import error|Warning|Error)\b[^:]*:""").containsMatchIn(l) ->
                "<span class=\"err-head\">" + escape(l) + "</span>"
            l.trimStart().startsWith("-->") -> "<span class=\"err-loc\">" + escape(l) + "</span>"
            Regex("""^\s*\|\s*\^""").containsMatchIn(l) -> "<span class=\"err-caret\">" + escape(l) + "</span>"
            l.trimStart().startsWith("✓") -> "<span class=\"pass\">" + escape(l) + "</span>"
            l.trimStart().startsWith("✗") -> "<span class=\"fail\">" + escape(l) + "</span>"
            else -> escape(l)
        }
    }

    /** Inline Markdown: `code`, links, **bold** and *italic*. */
    fun inline(s: String, line: Int): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '`') {
                val ticks = s.drop(i).takeWhile { it == '`' }.length
                val end = s.indexOf("`".repeat(ticks), i + ticks)
                if (end > 0) {
                    sb.append("<code>").append(escape(s.substring(i + ticks, end).trim())).append("</code>")
                    i = end + ticks
                    continue
                }
            }
            if (c == '[') {
                val m = Regex("""^\[([^\]]+)]\(([^)\s]+)\)""").find(s.substring(i))
                if (m != null) {
                    val (label, target) = m.destructured
                    sb.append(link(label, target, line))
                    i += m.value.length
                    continue
                }
            }
            if (s.startsWith("**", i)) {
                val end = s.indexOf("**", i + 2)
                if (end > 0) {
                    sb.append("<strong>").append(inline(s.substring(i + 2, end), line)).append("</strong>")
                    i = end + 2
                    continue
                }
            }
            if (c == '*' && i + 1 < s.length && s[i + 1] != ' ') {
                val end = s.indexOf('*', i + 1)
                if (end > 0) {
                    sb.append("<em>").append(inline(s.substring(i + 1, end), line)).append("</em>")
                    i = end + 1
                    continue
                }
            }
            if (c == '\\' && i + 1 < s.length && s[i + 1] in "`*[]\\|{}") {
                sb.append(escape(s[i + 1].toString()))
                i += 2
                continue
            }
            sb.append(escape(c.toString()))
            i++
        }
        return sb.toString()
    }

    private fun link(label: String, target: String, line: Int): String {
        val external = target.startsWith("http://") || target.startsWith("https://")
        val href = when {
            external -> target
            target.startsWith("#") -> {
                links += Link(page, target.drop(1), line)
                target
            }
            else -> {
                val file = target.substringBefore('#')
                val anchor = target.substringAfter('#', "").ifEmpty { null }
                if (!file.endsWith(".md")) throw DocsProblem("$page:$line: links to other pages end in .md: $target")
                links += Link(file.removeSuffix(".md"), anchor, line)
                file.removeSuffix(".md") + ".html" + (anchor?.let { "#$it" } ?: "")
            }
        }
        val attrs = if (external) " target=\"_blank\" rel=\"noopener\"" else ""
        return "<a href=\"${escape(href)}\"$attrs>${inline(label, line)}</a>"
    }

    companion object {
        fun slug(text: String): String = text.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')

        fun plainText(markdown: String): String = markdown
            .replace(Regex("""\[([^\]]+)]\([^)]+\)"""), "$1")
            .replace(Regex("[`*]"), "")
            .replace("\\", "")
    }
}
