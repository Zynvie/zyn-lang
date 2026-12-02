package zyndocs

import zyn.KEYWORDS

/** Syntax highlighting for code blocks, done when the site is built (so pages need no script for it). */
object Highlight {
    fun code(language: String, text: String): String = when (language) {
        "zyn" -> zyn(text)
        "bash", "sh", "shell" -> bash(text)
        else -> escape(text)
    }

    /** Text before a declared function's name: `fn ` or `fn Type.` */
    private val FN_NAME = Regex("""\bfn\s+([A-Za-z_][\w<>, ?]*\.)?$""")

    fun zyn(text: String): String {
        val out = StringBuilder()
        ZynHighlighter(text, out).run()
        return out.toString()
    }

    private class ZynHighlighter(val s: String, val out: StringBuilder) {
        var i = 0
        /** The previous word, to spot the name in `fn name`. */
        var lastWord = ""

        fun span(cls: String, text: String) {
            out.append("<span class=\"").append(cls).append("\">").append(escape(text)).append("</span>")
        }

        fun run() {
            while (i < s.length) token(stopAtBrace = false)
        }

        /** One token. Inside an interpolation, a `}` at depth 0 ends it (and is left for the caller). */
        fun token(stopAtBrace: Boolean): Boolean {
            val c = s[i]
            when {
                s.startsWith("//", i) -> {
                    val end = s.indexOf('\n', i).let { if (it < 0) s.length else it }
                    span("c", s.substring(i, end))
                    i = end
                }
                s.startsWith("/*", i) -> {
                    var depth = 0
                    val start = i
                    while (i < s.length) {
                        if (s.startsWith("/*", i)) { depth++; i += 2 }
                        else if (s.startsWith("*/", i)) { depth--; i += 2; if (depth == 0) break }
                        else i++
                    }
                    span("c", s.substring(start, i))
                }
                s.startsWith("\"\"\"", i) -> string("\"\"\"")
                c == '"' -> string("\"")
                c == '\'' -> {
                    val start = i
                    i++
                    while (i < s.length && s[i] != '\'' && s[i] != '\n') { if (s[i] == '\\') i++; i++ }
                    if (i < s.length && s[i] == '\'') i++
                    span("s", s.substring(start, i))
                }
                c.isDigit() -> {
                    val start = i
                    while (i < s.length && (s[i].isDigit() || s[i] == '_')) i++
                    if (i + 1 < s.length && s[i] == '.' && s[i + 1].isDigit()) {
                        i++
                        while (i < s.length && (s[i].isDigit() || s[i] == '_')) i++
                    }
                    if (i < s.length && (s[i] == 'e' || s[i] == 'E') && i + 1 < s.length && (s[i + 1].isDigit() || s[i + 1] == '-')) {
                        i += 2
                        while (i < s.length && s[i].isDigit()) i++
                    }
                    span("n", s.substring(start, i))
                }
                c == '@' && i + 1 < s.length && s[i + 1].isLetter() -> {
                    val start = i
                    i++
                    while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '_' || s[i] == '.')) i++
                    span("a", s.substring(start, i))
                }
                c.isLetter() || c == '_' -> word()
                stopAtBrace && c == '}' -> return false
                c == '{' && stopAtBrace -> {
                    // A block inside an interpolation: keep braces balanced
                    out.append('{'); i++
                    while (i < s.length && token(stopAtBrace = true)) { }
                    if (i < s.length) { out.append('}'); i++ }
                }
                else -> {
                    val op = listOf("|>", "->", "??", "?.", "..<", "..").firstOrNull { s.startsWith(it, i) }
                    if (op != null) {
                        span("o", op)
                        i += op.length
                    } else {
                        out.append(escape(c.toString()))
                        i++
                    }
                }
            }
            return true
        }

        fun word() {
            val start = i
            while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '_')) i++
            val w = s.substring(start, i)
            val next = s.substring(i).trimStart(' ').firstOrNull()
            val cls = when {
                w == "true" || w == "false" || w == "null" -> "l"
                w in KEYWORDS || (w == "init" && next == '{') -> "k"
                w[0].isUpperCase() -> "t"
                isFnName(start) -> "f"
                next == '(' -> "fc"
                else -> null
            }
            if (cls == null) out.append(escape(w)) else span(cls, w)
            lastWord = w
        }

        /** In `fn String.shout()`, `shout` is the declared name. */
        private fun isFnName(start: Int): Boolean {
            val before = s.substring(maxOf(0, start - 80), start)
            return FN_NAME.containsMatchIn(before)
        }

        fun string(quote: String) {
            val sb = StringBuilder()
            fun flush() {
                if (sb.isNotEmpty()) { span("s", sb.toString()); sb.clear() }
            }
            sb.append(quote)
            i += quote.length
            while (i < s.length) {
                if (s.startsWith(quote, i)) { sb.append(quote); i += quote.length; break }
                val c = s[i]
                if (quote == "\"" && c == '\n') break
                if (c == '\\' && i + 1 < s.length) {
                    flush()
                    span("e", s.substring(i, i + 2))
                    i += 2
                    continue
                }
                if (c == '{') {
                    flush()
                    span("i", "{")
                    i++
                    out.append("<span class=\"ie\">")
                    while (i < s.length && token(stopAtBrace = true)) { }
                    out.append("</span>")
                    if (i < s.length) { span("i", "}"); i++ }
                    continue
                }
                sb.append(c)
                i++
            }
            flush()
            lastWord = ""
        }
    }

    /** Shell commands: comments, and the command at the start of a line. */
    fun bash(text: String): String = text.lines().joinToString("\n") { line ->
        val comment = Regex("""(^|\s)#""").find(line)?.let { if (it.value.startsWith("#")) it.range.first else it.range.first + 1 }
        val code = if (comment != null) line.substring(0, comment) else line
        val rest = if (comment != null) "<span class=\"c\">" + escape(line.substring(comment)) + "</span>" else ""
        val m = Regex("""^(\s*)([^\s]+)(.*)$""").find(code)
        val body = if (m == null) escape(code) else {
            val (indent, command, args) = m.destructured
            escape(indent) + "<span class=\"f\">" + escape(command) + "</span>" + args.split(Regex("(?<=\\s)|(?=\\s)")).joinToString("") { part ->
                when {
                    part.startsWith("-") -> "<span class=\"k\">" + escape(part) + "</span>"
                    part.startsWith("\"") || part.startsWith("'") -> "<span class=\"s\">" + escape(part) + "</span>"
                    else -> escape(part)
                }
            }
        }
        body + rest
    }
}

fun escape(s: String): String {
    val sb = StringBuilder(s.length)
    for (c in s) {
        when (c) {
            '&' -> sb.append("&amp;")
            '<' -> sb.append("&lt;")
            '>' -> sb.append("&gt;")
            '"' -> sb.append("&quot;")
            else -> sb.append(c)
        }
    }
    return sb.toString()
}
