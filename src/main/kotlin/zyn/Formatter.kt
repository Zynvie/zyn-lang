package zyn

import zyn.TokenType.*

/**
 * `zyn fmt`: Zyn's one code style, like Go's gofmt, so there's nothing to configure or argue about.
 *
 * It works on the program's tokens and the gaps between them (where comments are), and changes only spacing:
 * - 4 spaces of indentation per level; lines inside brackets one level deeper than the line that opened them,
 *   and a line that continues the one before (after an operator, or starting with `.`, `|>`, `?.`, `??`, `&&`,
 *   `||`) one more
 * - one space around operators and after commas and colons, inside `{ }` on one line, and between words;
 *   none in `0..10`, `List<Int>`, `foo(x)`, `list[0]`, `a.b`, `-x`, `!x`
 * - at most two blank lines in a row, none right after `{` or before `}`, and one line break at the end
 * - `import a.{B, C}` without spaces inside the braces
 *
 * It never changes the line breaks between tokens, comments (trailing comments keep their distance from the code,
 * so aligned comments stay aligned; so do aligned `->` in a match), or what's inside strings. Code with a syntax error isn't formatted.
 */
object Formatter {
    private const val INDENT = "    "

    /** Formats [source]. Throws the syntax error if it has one. */
    fun format(source: String, file: String = ""): String {
        val tokens = Lexer(source, file = file).tokenize()
        Parser(tokens).parseProgram() // only code that parses is formatted
        val code = tokens.filter { it.type != NEWLINE && it.type != EOF }
        if (code.isEmpty()) return formatGapOnly(source)

        // Where each line starts in the source, to turn token positions into offsets
        val lineStarts = mutableListOf(0)
        source.forEachIndexed { i, c -> if (c == '\n') lineStarts += i + 1 }
        fun offset(t: Token) = lineStarts[t.pos.line - 1] + t.pos.col - 1
        val generics = genericBrackets(code)

        val out = StringBuilder()
        val index = java.util.IdentityHashMap<Token, Int>()
        tokens.forEachIndexed { i, t -> index[t] = i }
        // For each open bracket: its kind, the indentation of the line it's on, and that line's number
        class Open(val type: TokenType, val indent: Int, val line: Int, val tight: Boolean)
        val open = ArrayDeque<Open>()
        var lineIndent = 0
        var prev: Token? = null
        var prevEnd = 0
        var classHeader = false // in `class A(...) : B`, the colon has a space before it

        for ((i, t) in code.withIndex()) {
            val gap = source.substring(prevEnd, offset(t))
            val p = prev
            if (p == null) {
                // Comments before the first token, then the token
                writeLeadingGap(out, gap, 0)
            } else if ('\n' !in gap) {
                // Same line: a block comment between them, if any, then the space this pair of tokens gets
                val comments = comments(gap)
                if (comments.isNotEmpty()) {
                    for (c in comments) out.append(' ').append(c.text)
                    out.append(' ')
                } else if (t.type == ARROW && gap.length > 1 && gap.isBlank()) {
                    out.append(gap) // match arms whose `->` are lined up stay lined up
                } else if (p.type == LBRACE && open.lastOrNull()?.tight == true || t.type == RBRACE && open.lastOrNull()?.tight == true) {
                    // import a.{B, C}
                } else if (spaced(p, t, code.getOrNull(i - 2), (i - 1) in generics, i in generics, classHeader)) {
                    out.append(' ')
                }
            } else {
                val closing = t.type == RBRACE || t.type == RPAREN || t.type == RBRACKET
                val inner = open.lastOrNull()
                var indent = when {
                    inner == null -> 0
                    closing -> inner.indent
                    else -> inner.indent + 1
                }
                // A line that continues the one before: after an operator, or starting with `.`, `|>`, ...
                // (the lexer put no NEWLINE between them). Not after a comma, nor after a lambda's `{ x ->`.
                val joined = tokens.getOrNull(index.getValue(p) + 1)?.type != NEWLINE
                val lambdaArrow = p.type == ARROW && inner?.type == LBRACE && inner.line == p.pos.line
                val continues = joined && !closing && p.type != COMMA && !lambdaArrow &&
                    (p.type in binary || startsContinuation(t))
                if (continues) indent++
                writeGap(out, gap, if (closing) indent + 1 else indent, p, t) // comments before `}` belong inside
                out.append(INDENT.repeat(indent))
                lineIndent = indent
            }
            out.append(t.text)

            when (t.type) {
                // Several brackets opened on one line indent their contents once: each remembers the line's indentation
                LBRACE, LPAREN, LBRACKET -> open.addLast(Open(t.type, lineIndent, t.pos.line + t.text.count { it == '\n' }, t.type == LBRACE && p?.type == DOT))
                RBRACE, RPAREN, RBRACKET -> open.removeLastOrNull()
                else -> {}
            }
            if (t.type == CLASS || t.type == INTERFACE) classHeader = true
            if (t.type == LBRACE || tokens.getOrNull(index.getValue(t) + 1)?.type == NEWLINE) classHeader = false
            prev = t
            prevEnd = offset(t) + t.text.length
        }
        // Comments after the last token
        val tail = source.substring(prevEnd)
        if (comments(tail).isNotEmpty()) writeGap(out, tail, 0, prev!!, null)
        return out.toString().trimEnd() + "\n"
    }

    /** A comment in a gap between tokens: its text, and how many line breaks come before it in the gap. */
    private class Comment(val text: String, val newLinesBefore: Int, val spaceBefore: String)

    private fun comments(gap: String): List<Comment> {
        val out = mutableListOf<Comment>()
        var i = 0
        var newLines = 0
        var spaceStart = 0
        while (i < gap.length) {
            when {
                gap[i] == '\n' -> { newLines++; i++; spaceStart = i }
                gap.startsWith("//", i) -> {
                    val end = gap.indexOf('\n', i).let { if (it < 0) gap.length else it }
                    out += Comment(gap.substring(i, end).trimEnd(), newLines, gap.substring(spaceStart, i))
                    newLines = 0
                    i = end
                    spaceStart = i
                }
                gap.startsWith("/*", i) -> {
                    var depth = 0
                    var j = i
                    while (j < gap.length) {
                        if (gap.startsWith("/*", j)) { depth++; j += 2 }
                        else if (gap.startsWith("*/", j)) { depth--; j += 2; if (depth == 0) break }
                        else j++
                    }
                    out += Comment(gap.substring(i, j), newLines, gap.substring(spaceStart, i))
                    newLines = 0
                    i = j
                    spaceStart = i
                }
                else -> i++
            }
        }
        return out
    }

    /**
     * Writes a gap with a line break: comments on the previous token's line stay there (with their distance),
     * comments on lines of their own get the [indent] of the next line, and blank lines shrink to two (none after
     * `{` or before `}`).
     */
    private fun writeGap(out: StringBuilder, gap: String, indent: Int, prev: Token, next: Token?) {
        val comments = comments(gap)
        val afterOpen = prev.type == LBRACE || prev.type == LPAREN || prev.type == LBRACKET
        val beforeClose = next?.type == RBRACE || next?.type == RPAREN || next?.type == RBRACKET
        var first = true
        for (c in comments) {
            if (first && c.newLinesBefore == 0) {
                // A comment at the end of the previous token's line
                out.append(c.spaceBefore.ifEmpty { " " }).append(c.text)
            } else {
                out.append(breaks(if (first && afterOpen) 1 else c.newLinesBefore)).append(INDENT.repeat(indent)).append(c.text)
            }
            first = false
        }
        val trailing = newLinesAfterLastComment(gap)
        if (next == null) return
        out.append(breaks(if (beforeClose || comments.isEmpty() && afterOpen) 1 else trailing))
    }

    private fun newLinesAfterLastComment(gap: String): Int {
        val lastEnd = run {
            var end = 0
            var i = 0
            while (i < gap.length) {
                when {
                    gap.startsWith("//", i) -> { i = gap.indexOf('\n', i).let { if (it < 0) gap.length else it }; end = i }
                    gap.startsWith("/*", i) -> {
                        var depth = 0
                        var j = i
                        while (j < gap.length) {
                            if (gap.startsWith("/*", j)) { depth++; j += 2 }
                            else if (gap.startsWith("*/", j)) { depth--; j += 2; if (depth == 0) break }
                            else j++
                        }
                        i = j
                        end = j
                    }
                    else -> i++
                }
            }
            end
        }
        return gap.substring(lastEnd).count { it == '\n' }
    }

    /** The comments at the very start of a file, each on its own line, blank lines kept (two at most). */
    private fun writeLeadingGap(out: StringBuilder, gap: String, indent: Int) {
        val comments = comments(gap)
        for ((i, c) in comments.withIndex()) {
            if (i > 0) out.append(breaks(c.newLinesBefore))
            out.append(INDENT.repeat(indent)).append(c.text)
        }
        if (comments.isNotEmpty()) out.append(breaks(newLinesAfterLastComment(gap)))
    }

    /** [n] line breaks, at most 3 (two blank lines), at least 1. */
    private fun breaks(n: Int) = "\n".repeat(n.coerceIn(1, 3))

    /** A file with no code: just its comments. */
    private fun formatGapOnly(source: String): String {
        val out = StringBuilder()
        writeLeadingGap(out, source, 0)
        return out.toString().trimEnd().let { if (it.isEmpty()) "" else it + "\n" }
    }

    /** A line starting with one of these continues the line before. */
    private fun startsContinuation(t: Token) = t.type == DOT || t.type == QUESTION_DOT || t.type == PIPE ||
        t.type == QUESTION_QUESTION || t.type == AND_AND || t.type == OR_OR

    private val binary = setOf(
        PLUS, MINUS, STAR, SLASH, PERCENT, EQ, PLUS_EQ, MINUS_EQ, STAR_EQ, SLASH_EQ, PERCENT_EQ,
        EQ_EQ, BANG_EQ, LT, LT_EQ, GT, GT_EQ, AND_AND, OR_OR, PIPE, QUESTION_QUESTION, ARROW,
    )

    /** Things after which `-` or `!` or `[` start something new (a unary minus, a list), not an operation. */
    private fun startsOperand(prev: Token) = prev.type in binary || prev.type in setOf(LPAREN, LBRACKET, LBRACE, COMMA, COLON, DOT_DOT, DOT_DOT_LT, BANG) ||
        prev.type in KEYWORDS.values && prev.type !in setOf(TRUE, FALSE, NULL, THIS, SUPER)

    /** The positions (in [code]) of `<` and `>` that are type arguments, like List<Int> or mutableListOf<String>(). */
    private fun genericBrackets(code: List<Token>): Set<Int> {
        val out = HashSet<Int>()
        for (i in code.indices) {
            if (code[i].type != LT || i == 0 || code[i - 1].type != IDENTIFIER) continue
            var depth = 0
            var j = i
            val found = mutableListOf<Int>()
            while (j < code.size) {
                val t = code[j]
                when (t.type) {
                    LT -> { depth++; found += j }
                    GT -> { depth--; found += j; if (depth == 0) break }
                    IDENTIFIER, COMMA, QUESTION, DOT, LPAREN, RPAREN, ARROW -> {}
                    else -> { found.clear(); break }
                }
                if (t.pos.line != code[i].pos.line) { found.clear(); break }
                j++
            }
            if (depth == 0 && found.isNotEmpty()) out += found
        }
        return out
    }

    /**
     * True if there's a space between [a] and [b] (on one line). [beforeA] is the token before [a]; [aGeneric] and
     * [bGeneric] say if they're the < > of type arguments.
     */
    private fun spaced(a: Token, b: Token, beforeA: Token?, aGeneric: Boolean, bGeneric: Boolean, classHeader: Boolean): Boolean {
        val ai = a.type
        val bi = b.type
        // Type arguments: List<Int>, mutableListOf<String>(), fn first<T>(...)
        if (bGeneric) return false
        if (aGeneric) return ai == GT && bi !in setOf(LPAREN, RPAREN, COMMA, DOT, QUESTION, GT, RBRACKET, QUESTION_DOT, LT)
        return when {
            ai == AT -> false                                         // @Annotation
            bi == COMMA || bi == RPAREN || bi == RBRACKET -> false
            ai == LPAREN || ai == LBRACKET -> false
            bi == DOT || bi == QUESTION_DOT || ai == DOT || ai == QUESTION_DOT -> false
            ai == DOT_DOT || ai == DOT_DOT_LT || bi == DOT_DOT || bi == DOT_DOT_LT -> false
            bi == QUESTION -> false                                   // String?
            bi == COLON -> ai == RPAREN && classHeader || ai == IDENTIFIER && classHeader && beforeA?.type in setOf(CLASS, INTERFACE)
            ai == COLON -> bi != RBRACKET                             // [:]
            ai == LBRACE -> true                                      // { x -> ... }
            bi == RBRACE -> true
            bi == LPAREN -> !(ai == IDENTIFIER || ai == RPAREN || ai == RBRACKET || ai == THIS || ai == SUPER || ai == GT || ai == QUESTION)
            bi == LBRACKET -> !(ai == IDENTIFIER || ai == RPAREN || ai == RBRACKET || ai == STRING || ai == THIS)
            (ai == MINUS || ai == BANG) && (beforeA == null || startsOperand(beforeA)) -> false  // -x, !done
            ai == BANG -> false
            ai == QUESTION -> bi !in setOf(RPAREN, COMMA, RBRACKET, GT)
            else -> true
        }
    }

}
