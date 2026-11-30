package zyn

import zyn.TokenType.*

/**
 * Turns source text into tokens.
 *
 * Newlines end statements, so the lexer emits NEWLINE tokens, except where a line
 * clearly continues:
 *  - inside ( ) or [ ]
 *  - after an operator or comma, e.g. `let x = 1 +` followed by a new line
 *  - before a line starting with `.`, `|>`, `?.`, `??`, `&&` or `||`
 */
class Lexer(private val source: String) {
    private val tokens = mutableListOf<Token>()
    private var start = 0
    private var current = 0
    private var line = 1
    private var lineStart = 0
    private var startPos = Pos(1, 1)
    private var nesting = 0 // depth of ( and [

    fun tokenize(): List<Token> {
        while (!atEnd()) {
            start = current
            startPos = Pos(line, current - lineStart + 1)
            scanToken()
        }
        startPos = Pos(line, current - lineStart + 1)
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
            '(' -> { nesting++; add(LPAREN) }
            ')' -> { nesting = (nesting - 1).coerceAtLeast(0); add(RPAREN) }
            '[' -> { nesting++; add(LBRACKET) }
            ']' -> { nesting = (nesting - 1).coerceAtLeast(0); add(RBRACKET) }
            '{' -> add(LBRACE)
            '}' -> add(RBRACE)
            ',' -> add(COMMA)
            ':' -> add(COLON)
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
                else -> throw syntaxError("Unexpected character '$c'", startPos)
            }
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
        line++
        lineStart = current
        if (nesting > 0) return
        val last = tokens.lastOrNull() ?: return
        if (last.type == NEWLINE || last.type in continuesOnNextLine) return
        if (nextLineContinues()) return
        tokens += Token(NEWLINE, "\n", null, pos)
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

    private fun string() {
        if (match("\"\"")) throw syntaxError("Multi-line strings (\"\"\") are not supported yet", startPos)
        val sb = StringBuilder()
        while (true) {
            if (atEnd() || peek() == '\n') throw syntaxError("Unterminated string", startPos)
            val c = advance()
            when (c) {
                '"' -> break
                '\\' -> sb.append(escape())
                '{' -> throw syntaxError(
                    "String interpolation is not supported yet. Use \\{ for a literal brace",
                    Pos(line, current - lineStart),
                )
                else -> sb.append(c)
            }
        }
        add(STRING, sb.toString())
    }

    private fun char() {
        if (atEnd() || peek() == '\n' || peek() == '\'') throw syntaxError("Empty character literal", startPos)
        val c = advance()
        val value = if (c == '\\') escape() else c
        if (!match("'")) throw syntaxError("A character literal holds exactly one character. Use \"double quotes\" for strings", startPos)
        add(CHAR, value)
    }

    private fun escape(): Char {
        val pos = Pos(line, current - lineStart)
        if (atEnd()) throw syntaxError("Unterminated string", startPos)
        return when (val c = advance()) {
            'n' -> '\n'
            't' -> '\t'
            'r' -> '\r'
            '0' -> '\u0000'
            '\\', '"', '\'', '{', '}' -> c
            else -> throw syntaxError("Unknown escape sequence '\\$c'", pos)
        }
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
