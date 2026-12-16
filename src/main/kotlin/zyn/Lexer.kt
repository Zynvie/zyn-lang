package zyn

import zyn.TokenType.*

/**
 * Turns source text into tokens.
 *
 * Newlines end statements, so the lexer emits NEWLINE tokens, except where a line
 * clearly continues:
 *  - inside ( ) or [ ], unless a { } inside them starts its own lines
 *  - after an operator or comma, e.g. `let x = 1 +` followed by a new line
 *  - before a line starting with `.`, `|>`, `?.`, `??`, `&&` or `||`
 */
class Lexer(
    private val source: String,
    firstLine: Int = 1,
    firstCol: Int = 1, // lets string interpolations report positions in the enclosing file
    private val file: String = "",
    /**
     * Keep going after errors (for editors): each error is added to [errors], the bad part is skipped (an
     * unfinished string or character still becomes a token), and the rest of the file is still read.
     */
    private val tolerant: Boolean = false,
) {
    /** The errors found, when [tolerant]. */
    val errors = mutableListOf<ZynError>()

    private fun at(line: Int, col: Int) = Pos(line, col, file)

    private val tokens = mutableListOf<Token>()
    private var start = 0
    private var current = 0
    private var line = firstLine
    private var lineStart = -(firstCol - 1)
    private var startPos = at(1, 1)
    /** Open brackets. Newlines are ignored when the innermost one is ( or [. */
    private val brackets = ArrayDeque<Char>()
    /** The indentation of the line each open bracket is on. */
    private val bracketIndents = ArrayDeque<Int>()

    private fun open(bracket: Char) {
        brackets.addLast(bracket)
        var i = maxOf(lineStart, 0)
        while (i < source.length && (source[i] == ' ' || source[i] == '\t')) i++
        bracketIndents.addLast(i - maxOf(lineStart, 0))
    }

    fun tokenize(): List<Token> {
        while (!atEnd()) {
            start = current
            startPos = at(line, current - lineStart + 1)
            if (!tolerant) {
                scanToken()
                continue
            }
            try {
                scanToken()
            } catch (e: ZynError) {
                errors += e
                // A bad character is just skipped. An unfinished string or character skips the rest of the
                // line, and still counts as one, so the code around it keeps its shape.
                val quote = source[start]
                if (quote == '"' || quote == '\'') {
                    while (!atEnd() && peek() != '\n') advance()
                    add(if (quote == '"') STRING else CHAR, if (quote == '"') emptyList<StringPart>() else ' ')
                }
            }
        }
        startPos = at(line, current - lineStart + 1)
        if (tokens.isNotEmpty() && tokens.last().type != NEWLINE) {
            tokens += Token(NEWLINE, "\n", null, startPos)
        }
        tokens += Token(EOF, "", null, startPos)
        return tokens
    }

    private fun scanToken() {
        when (val c = advance()) {
            ' ', '\t', '\r' -> {}
            '\n' -> newline()
            '(' -> { open('('); add(LPAREN) }
            ')' -> { close('('); add(RPAREN) }
            '[' -> { open('['); add(LBRACKET) }
            ']' -> { close('['); add(RBRACKET) }
            '{' -> { open('{'); add(LBRACE) }
            '}' -> { close('{'); add(RBRACE) }
            ',' -> add(COMMA)
            ':' -> add(COLON)
            '@' -> add(AT)
            '.' -> when {
                match(".<") -> add(DOT_DOT_LT)
                match(".") -> add(DOT_DOT)
                else -> add(DOT)
            }
            '+' -> add(if (match("=")) PLUS_EQ else PLUS)
            '-' -> add(if (match(">")) ARROW else if (match("=")) MINUS_EQ else MINUS)
            '*' -> add(if (match("=")) STAR_EQ else STAR)
            '%' -> add(if (match("=")) PERCENT_EQ else PERCENT)
            '/' -> when {
                match("/") -> lineComment()
                match("*") -> blockComment()
                match("=") -> add(SLASH_EQ)
                else -> add(SLASH)
            }
            '=' -> add(if (match("=")) EQ_EQ else EQ)
            '!' -> add(if (match("=")) BANG_EQ else BANG)
            '<' -> add(if (match("=")) LT_EQ else LT)
            '>' -> add(if (match("=")) GT_EQ else GT)
            '&' -> if (match("&")) add(AND_AND) else throw syntaxError("Unexpected '&'. Did you mean '&&'?", startPos)
            '|' -> when {
                match(">") -> add(PIPE)
                match("|") -> add(OR_OR)
                else -> throw syntaxError("Unexpected '|'. Did you mean '||' or '|>'?", startPos)
            }
            '?' -> when {
                match(".") -> add(QUESTION_DOT)
                match("?") -> add(QUESTION_QUESTION)
                else -> add(QUESTION)
            }
            '"' -> string()
            '\'' -> char()
            else -> when {
                c.isDigit() -> number()
                c.isLetter() || c == '_' -> identifier()
                else -> {
                    // A character past 65535 is two JVM chars: name it whole, and skip both
                    if (c.isHighSurrogate() && !atEnd() && peek().isLowSurrogate()) {
                        throw syntaxError("Unexpected character '$c${advance()}'", startPos)
                    }
                    throw syntaxError("Unexpected character '$c'", startPos)
                }
            }
        }
    }

    /**
     * Closes the innermost [open] bracket, and any unclosed ones inside it: in `foo(a, }` the `}` also ends
     * the `(`, so an unfinished call doesn't swallow the line breaks of the rest of the file.
     */
    private fun close(open: Char) {
        if (open !in brackets) return
        while (brackets.isNotEmpty()) {
            bracketIndents.removeLastOrNull()
            if (brackets.removeLast() == open) break
        }
    }

    // ---- Newlines --------------------------------------------------------

    private val continuesOnNextLine = setOf(
        PLUS, MINUS, STAR, SLASH, PERCENT,
        EQ, PLUS_EQ, MINUS_EQ, STAR_EQ, SLASH_EQ, PERCENT_EQ,
        EQ_EQ, BANG_EQ, LT, LT_EQ, GT, GT_EQ, BANG, AND_AND, OR_OR,
        DOT_DOT, DOT_DOT_LT, PIPE, QUESTION_DOT, QUESTION_QUESTION,
        COMMA, DOT, COLON, ARROW,
    )

    private fun newline() {
        val pos = startPos
        val endedLineIndent = indentAt(maxOf(lineStart, 0))
        line++
        lineStart = current
        if (brackets.lastOrNull() == '(' || brackets.lastOrNull() == '[') {
            if (!tolerant || !abandonedBracket()) return
            // Unfinished code like `foo(a,` followed by the next statement: the ( ends at the line break
            while (brackets.lastOrNull() == '(' || brackets.lastOrNull() == '[') {
                brackets.removeLast()
                bracketIndents.removeLastOrNull()
            }
        }
        val last = tokens.lastOrNull() ?: return
        if (last.type == NEWLINE) return
        if (last.type in continuesOnNextLine) {
            // In tolerant mode, `let a = user.` followed by the next statement is unfinished code, not one
            // expression over two lines: a line only continues on a next line that's indented deeper.
            if (!tolerant || indentAt(nextLineStart()) > endedLineIndent) return
        }
        if (nextLineContinues()) return
        tokens += Token(NEWLINE, "\n", null, pos)
    }

    /** How far the line starting at [from] is indented. */
    private fun indentAt(from: Int): Int {
        var i = from
        while (i < source.length && (source[i] == ' ' || source[i] == '\t')) i++
        return i - from
    }

    /** Where the next non-blank line starts (the end of the source if there's none). */
    private fun nextLineStart(): Int {
        var lineBegin = current
        var i = current
        while (i < source.length) {
            when (source[i]) {
                ' ', '\t', '\r' -> i++
                '\n' -> { i++; lineBegin = i }
                else -> return lineBegin
            }
        }
        return source.length
    }

    /**
     * In tolerant mode: true if the innermost ( or [ looks unfinished, because the next line isn't indented deeper
     * than the line it opened on (arguments over several lines are indented), and doesn't close it.
     */
    private fun abandonedBracket(): Boolean {
        var i = current
        while (true) {
            var indent = 0
            while (i < source.length && (source[i] == ' ' || source[i] == '\t')) { i++; indent++ }
            if (i >= source.length) return true
            if (source[i] == '\n' || source[i] == '\r') { i++; continue }
            if (source[i] in ")]}.,|?&") return false
            return indent <= (bracketIndents.lastOrNull() ?: 0)
        }
    }

    /** True if the next non-blank line starts with an operator that continues the previous line. */
    private fun nextLineContinues(): Boolean {
        var i = current
        while (i < source.length && source[i] in " \t\r\n") i++
        val rest = source.substring(i, minOf(i + 2, source.length))
        if (rest in setOf("|>", "?.", "??", "&&", "||")) return true
        return rest.startsWith(".") && rest != ".."
    }

    // ---- Comments --------------------------------------------------------

    private fun lineComment() {
        while (!atEnd() && peek() != '\n') advance()
    }

    /** Block comments can be nested: / * outer / * inner * / still outer * / */
    private fun blockComment() {
        var depth = 1
        while (depth > 0) {
            if (atEnd()) throw syntaxError("Unterminated block comment", startPos)
            when {
                match("/*") -> depth++
                match("*/") -> depth--
                else -> if (advance() == '\n') { line++; lineStart = current }
            }
        }
    }

    // ---- Literals --------------------------------------------------------

    private fun number() {
        while (peek().isDigit() || peek() == '_') advance()
        var isFloat = false
        if (peek() == '.' && peekNext().isDigit()) {
            isFloat = true
            advance()
            while (peek().isDigit() || peek() == '_') advance()
        }
        val text = source.substring(start, current).replace("_", "")
        if (isFloat) {
            add(FLOAT, text.toDouble())
        } else {
            val value = text.toLongOrNull()
                ?: throw syntaxError("Number $text is too large for an Int", startPos)
            add(INT, value)
        }
    }

    /**
     * Strings can contain interpolations: "Hi {name}". The lexer only finds where each `{ }` starts
     * and ends; the parser lexes and parses the code inside it.
     *
     * Triple-quoted strings can span lines, and their common indentation is removed.
     */
    private fun string() {
        val triple = match("\"\"")
        val rawParts = mutableListOf<Any>() // raw text (escapes not processed yet) or CodePart
        val raw = StringBuilder()
        while (true) {
            if (atEnd()) throw syntaxError("Unterminated string", startPos)
            if (triple && match("\"\"\"")) break
            val c = peek()
            when {
                !triple && c == '"' -> { advance(); break }
                c == '\n' -> {
                    if (!triple) throw syntaxError("Unterminated string. Use \"\"\" for strings that span lines", startPos)
                    advance()
                    raw.append('\n')
                    line++
                    lineStart = current
                }
                c == '\\' -> {
                    advance()
                    if (atEnd() || peek() == '\n') throw syntaxError("Unterminated string", startPos)
                    raw.append('\\').append(advance())
                }
                c == '{' -> {
                    val bracePos = at(line, current - lineStart + 1)
                    advance()
                    val codePos = at(line, current - lineStart + 1)
                    val codeStart = current
                    skipInterpolation(bracePos)
                    val code = source.substring(codeStart, current)
                    advance() // the closing }
                    if (code.isBlank()) throw syntaxError("Empty {} in a string. Use \\{ for a literal brace", bracePos)
                    rawParts += raw.toString()
                    raw.clear()
                    rawParts += CodePart(code, codePos)
                }
                else -> raw.append(advance())
            }
        }
        rawParts += raw.toString()

        val parts = (if (triple) dedent(rawParts) else rawParts).mapNotNull {
            when (it) {
                is String -> if (it.isEmpty()) null else TextPart(unescape(it))
                else -> it as CodePart
            }
        }
        add(STRING, parts)
    }

    /** Moves to the `}` that closes an interpolation, skipping nested braces and strings. */
    private fun skipInterpolation(bracePos: Pos) {
        var depth = 0
        while (true) {
            if (atEnd()) throw syntaxError("Unclosed '{' in string", bracePos)
            when (peek()) {
                '{' -> depth++
                '}' -> if (depth == 0) return else depth--
                '"' -> { advance(); skipNestedString(bracePos); continue }
                '\n' -> { line++; lineStart = current + 1 }
            }
            advance()
        }
    }

    private fun skipNestedString(bracePos: Pos) {
        while (true) {
            if (atEnd() || peek() == '\n') throw syntaxError("Unterminated string inside '{ }'", bracePos)
            when (advance()) {
                '"' -> return
                '\\' -> advance()
                '{' -> { skipInterpolation(bracePos); advance() }
            }
        }
    }

    /**
     * Removes the first and last line if they're blank, and the indentation shared by all lines.
     * Interpolations are swapped for a marker character while measuring, then put back.
     */
    private fun dedent(rawParts: List<Any>): List<Any> {
        val marker = '\u0001'
        val codeParts = rawParts.filterIsInstance<CodePart>()
        val joined = rawParts.joinToString("") { if (it is String) it else marker.toString() }
        var lines = joined.split('\n')
        if (lines.size > 1 && lines.first().isBlank()) lines = lines.drop(1)
        if (lines.size > 1 && lines.last().isBlank()) lines = lines.dropLast(1)
        val indent = lines.filter { it.isNotBlank() }
            .minOfOrNull { l -> l.takeWhile { it == ' ' || it == '\t' }.length } ?: 0
        val text = lines.joinToString("\n") { if (it.isBlank()) "" else it.drop(indent) }

        val result = mutableListOf<Any>()
        val pieces = text.split(marker)
        pieces.forEachIndexed { i, piece ->
            result += piece
            if (i < codeParts.size) result += codeParts[i]
        }
        return result
    }

    private fun unescape(raw: String): String {
        if ('\\' !in raw) return raw
        val sb = StringBuilder()
        var i = 0
        while (i < raw.length) {
            val c = raw[i++]
            if (c != '\\') { sb.append(c); continue }
            sb.append(escapeChar(raw[i++]))
        }
        return sb.toString()
    }

    private fun escapeChar(c: Char): Char = when (c) {
        'n' -> '\n'
        't' -> '\t'
        'r' -> '\r'
        '0' -> '\u0000'
        '\\', '"', '\'', '{', '}' -> c
        else -> throw syntaxError("Unknown escape sequence '\\$c'", startPos)
    }

    private fun char() {
        if (atEnd() || peek() == '\n' || peek() == '\'') throw syntaxError("Empty character literal", startPos)
        val c = advance()
        val value = if (c == '\\') escape() else c
        if (!match("'")) throw syntaxError("A character literal holds exactly one character. Use \"double quotes\" for strings", startPos)
        add(CHAR, value)
    }

    private fun escape(): Char {
        if (atEnd() || peek() == '\n') throw syntaxError("Unterminated character literal", startPos)
        return escapeChar(advance())
    }

    private fun identifier() {
        while (peek().isLetterOrDigit() || peek() == '_') advance()
        val text = source.substring(start, current)
        add(KEYWORDS[text] ?: IDENTIFIER)
    }

    // ---- Helpers ---------------------------------------------------------

    private fun add(type: TokenType, literal: Any? = null) {
        tokens += Token(type, source.substring(start, current), literal, startPos)
    }

    private fun atEnd() = current >= source.length
    private fun advance() = source[current++]
    private fun peek() = if (atEnd()) '\u0000' else source[current]
    private fun peekNext() = if (current + 1 >= source.length) '\u0000' else source[current + 1]

    /** Consumes [expected] if the source continues with it. */
    private fun match(expected: String): Boolean {
        if (!source.startsWith(expected, current)) return false
        current += expected.length
        return true
    }
}
