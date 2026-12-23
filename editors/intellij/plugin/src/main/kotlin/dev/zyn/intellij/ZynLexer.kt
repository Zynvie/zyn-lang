package dev.zyn.intellij

import com.intellij.lexer.LexerBase
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.TokenSet

class ZynTokenType(debugName: String) : IElementType(debugName, ZynLanguage)

object ZynTokens {
    @JvmField val KEYWORD = ZynTokenType("KEYWORD")
    @JvmField val IDENTIFIER = ZynTokenType("IDENTIFIER")
    @JvmField val TYPE_NAME = ZynTokenType("TYPE_NAME")
    @JvmField val NUMBER = ZynTokenType("NUMBER")
    @JvmField val STRING = ZynTokenType("STRING")
    @JvmField val CHAR = ZynTokenType("CHAR")
    @JvmField val ESCAPE = ZynTokenType("ESCAPE")
    @JvmField val BAD_ESCAPE = ZynTokenType("BAD_ESCAPE")
    @JvmField val INTERPOLATION = ZynTokenType("INTERPOLATION") // the { and } of "Hello {name}"
    @JvmField val LINE_COMMENT = ZynTokenType("LINE_COMMENT")
    @JvmField val BLOCK_COMMENT = ZynTokenType("BLOCK_COMMENT")
    @JvmField val ANNOTATION = ZynTokenType("ANNOTATION")
    @JvmField val OPERATOR = ZynTokenType("OPERATOR")
    @JvmField val LBRACE = ZynTokenType("{")
    @JvmField val RBRACE = ZynTokenType("}")
    @JvmField val LPAREN = ZynTokenType("(")
    @JvmField val RPAREN = ZynTokenType(")")
    @JvmField val LBRACKET = ZynTokenType("[")
    @JvmField val RBRACKET = ZynTokenType("]")
    @JvmField val COMMA = ZynTokenType(",")
    @JvmField val DOT = ZynTokenType(".")

    @JvmField val COMMENTS: TokenSet = TokenSet.create(LINE_COMMENT, BLOCK_COMMENT)
    @JvmField val STRINGS: TokenSet = TokenSet.create(STRING, CHAR)

    /** Zyn's keywords (the same as the compiler's lexer). `init` is one only before `{`. */
    val KEYWORDS = setOf(
        "let", "var", "fn", "return", "if", "else", "while", "for", "in", "break", "continue", "match", "enum",
        "data", "class", "interface", "open", "override", "private", "protected", "import", "jimport", "cimport", "test", "try", "true", "false", "null", "is",
        "this", "super",
    )

    /** Soft keywords: bit operators between two operands (`flags and MASK`), names anywhere else. */
    val BIT_WORDS = setOf("and", "or", "xor", "shl", "shr", "ushr")
}

/**
 * Splits Zyn code into tokens for highlighting, brace matching and comments. It knows strings with
 * {interpolation} (the code inside is highlighted as code), escapes, and nested block comments.
 *
 * The editor only restarts lexing where the state is 0, which is outside strings, so the whole range is
 * tokenized up front.
 */
class ZynLexer : LexerBase() {
    private var buffer: CharSequence = ""
    private var endOffset = 0
    private val starts = ArrayList<Int>()
    private val ends = ArrayList<Int>()
    private val types = ArrayList<IElementType>()
    private val states = ArrayList<Int>()
    private var index = 0

    override fun start(buffer: CharSequence, startOffset: Int, endOffset: Int, initialState: Int) {
        this.buffer = buffer
        this.endOffset = endOffset
        starts.clear(); ends.clear(); types.clear(); states.clear()
        index = 0
        tokenize(startOffset, endOffset)
    }

    override fun getState() = if (index < states.size) states[index] else 0
    override fun getTokenType(): IElementType? = if (index < types.size) types[index] else null
    override fun getTokenStart() = if (index < starts.size) starts[index] else endOffset
    override fun getTokenEnd() = if (index < ends.size) ends[index] else endOffset
    override fun advance() { index++ }
    override fun getBufferSequence() = buffer
    override fun getBufferEnd() = endOffset

    private fun tokenize(from: Int, to: Int) {
        var i = from
        var inString = false
        // For each "{...}" we're inside: how many plain braces are open in it
        val interpolations = ArrayDeque<Int>()
        fun emit(type: IElementType, start: Int, end: Int) {
            starts += start; ends += end; types += type
            states += if (inString || interpolations.isNotEmpty()) 1 else 0
        }
        fun at(k: Int) = if (k < to) buffer[k] else '\u0000'

        while (i < to) {
            val c = buffer[i]
            if (inString) {
                when (c) {
                    '"' -> { emit(ZynTokens.STRING, i, i + 1); i++; inString = false }
                    '\\' -> {
                        // \u{1F600}: the braces are part of the escape
                        val close = if (at(i + 1) == 'u' && at(i + 2) == '{') (i + 3 until to).firstOrNull { buffer[it] == '}' || buffer[it] == '"' || buffer[it] == '\n' } else null
                        val unicode = close != null && buffer[close] == '}' && close - i - 3 in 1..6 && (i + 3 until close).all { buffer[it].isLetterOrDigit() && buffer[it].lowercaseChar() in "0123456789abcdef" }
                        val good = unicode || at(i + 1) in "ntr0\\\"'{}"
                        val end = if (unicode) close!! + 1 else minOf(i + 2, to)
                        emit(if (good) ZynTokens.ESCAPE else ZynTokens.BAD_ESCAPE, i, end)
                        i = end
                    }
                    '{' -> { inString = false; emit(ZynTokens.INTERPOLATION, i, i + 1); interpolations.addLast(0); i++ }
                    '\n' -> inString = false // an unterminated string ends with the line
                    else -> {
                        val start = i
                        while (i < to && buffer[i] !in "\"\\{\n") i++
                        emit(ZynTokens.STRING, start, i)
                    }
                }
                continue
            }
            val start = i
            when {
                c.isWhitespace() -> {
                    while (i < to && buffer[i].isWhitespace()) i++
                    emit(TokenType.WHITE_SPACE, start, i)
                }
                c == '/' && at(i + 1) == '/' -> {
                    while (i < to && buffer[i] != '\n') i++
                    emit(ZynTokens.LINE_COMMENT, start, i)
                }
                c == '/' && at(i + 1) == '*' -> {
                    var depth = 0
                    while (i < to) {
                        if (buffer[i] == '/' && at(i + 1) == '*') { depth++; i += 2; continue }
                        if (buffer[i] == '*' && at(i + 1) == '/') { depth--; i += 2; if (depth == 0) break; continue }
                        i++
                    }
                    emit(ZynTokens.BLOCK_COMMENT, start, i)
                }
                c == '"' -> { emit(ZynTokens.STRING, i, i + 1); i++; inString = true }
                c == '\'' -> {
                    i++
                    if (at(i) == '\\' && at(i + 1) == 'u' && at(i + 2) == '{') {
                        i += 3
                        while (i < to && buffer[i] != '}' && buffer[i] != '\'' && buffer[i] != '\n') i++
                        if (at(i) == '}') i++
                    } else if (at(i) == '\\') i += 2 else if (i < to && buffer[i] != '\n') i++
                    if (at(i) == '\'') i++
                    emit(ZynTokens.CHAR, start, minOf(i, to))
                }
                c == '0' && at(i + 1).lowercaseChar() in "xbo" -> {
                    // 0xFF, 0b1010, 0o17
                    i += 2
                    while (i < to && (buffer[i].isLetterOrDigit() || buffer[i] == '_')) i++
                    emit(ZynTokens.NUMBER, start, i)
                }
                c.isDigit() -> {
                    while (i < to && (buffer[i].isDigit() || buffer[i] == '_')) i++
                    if (at(i) == '.' && at(i + 1).isDigit()) {
                        i++
                        while (i < to && (buffer[i].isDigit() || buffer[i] == '_')) i++
                    }
                    if ((at(i) == 'e' || at(i) == 'E') && (at(i + 1).isDigit() || ((at(i + 1) == '+' || at(i + 1) == '-') && at(i + 2).isDigit()))) {
                        i += if (at(i + 1).isDigit()) 1 else 2
                        while (i < to && (buffer[i].isDigit() || buffer[i] == '_')) i++
                    }
                    emit(ZynTokens.NUMBER, start, i)
                }
                c.isLetter() || c == '_' -> {
                    while (i < to && (buffer[i].isLetterOrDigit() || buffer[i] == '_')) i++
                    val word = buffer.subSequence(start, i).toString()
                    val type = when {
                        word in ZynTokens.KEYWORDS -> ZynTokens.KEYWORD
                        word == "init" && nextNonSpace(i, to) == '{' -> ZynTokens.KEYWORD
                        word == "typealias" && nextNonSpace(i, to).let { it.isLetter() || it == '_' } -> ZynTokens.KEYWORD
                        word == "table" && nextNonSpace(i, to) == '<' -> ZynTokens.KEYWORD
                        word == "from" && nextNonSpace(i, to) == '"' -> ZynTokens.KEYWORD
                        word in ZynTokens.BIT_WORDS && afterOperand(start) -> ZynTokens.KEYWORD
                        word[0].isUpperCase() -> ZynTokens.TYPE_NAME
                        else -> ZynTokens.IDENTIFIER
                    }
                    emit(type, start, i)
                }
                c == '@' && (at(i + 1).isLetter() || at(i + 1) == '_') -> {
                    i++
                    while (i < to && (buffer[i].isLetterOrDigit() || buffer[i] == '_' || (buffer[i] == '.' && at(i + 1).isLetter()))) i++
                    emit(ZynTokens.ANNOTATION, start, i)
                }
                c == '{' -> {
                    if (interpolations.isNotEmpty()) interpolations.addLast(interpolations.removeLast() + 1)
                    emit(ZynTokens.LBRACE, i, i + 1); i++
                }
                c == '}' -> {
                    if (interpolations.isNotEmpty() && interpolations.last() == 0) {
                        // The end of "{...}": back in the string
                        interpolations.removeLast()
                        emit(ZynTokens.INTERPOLATION, i, i + 1)
                        inString = true
                    } else {
                        if (interpolations.isNotEmpty()) interpolations.addLast(interpolations.removeLast() - 1)
                        emit(ZynTokens.RBRACE, i, i + 1)
                    }
                    i++
                }
                c == '(' -> { emit(ZynTokens.LPAREN, i, i + 1); i++ }
                c == ')' -> { emit(ZynTokens.RPAREN, i, i + 1); i++ }
                c == '[' -> { emit(ZynTokens.LBRACKET, i, i + 1); i++ }
                c == ']' -> { emit(ZynTokens.RBRACKET, i, i + 1); i++ }
                c == ',' -> { emit(ZynTokens.COMMA, i, i + 1); i++ }
                c == '.' && at(i + 1) == '.' -> { i += if (at(i + 2) == '<') 3 else 2; emit(ZynTokens.OPERATOR, start, i) }
                c == '.' -> { emit(ZynTokens.DOT, i, i + 1); i++ }
                c in "+-*/%=!<>&|?:" -> {
                    val two = "" + c + at(i + 1)
                    i += if (two in setOf("|>", "??", "?.", "->", "==", "!=", "<=", ">=", "&&", "||", "+=", "-=", "*=", "/=", "%=")) 2 else 1
                    emit(ZynTokens.OPERATOR, start, i)
                }
                else -> { emit(TokenType.BAD_CHARACTER, i, i + 1); i++ }
            }
        }
    }

    /** Whether the last token ends an operand on the same line, so a bit word after it is an operator. */
    private fun afterOperand(start: Int): Boolean {
        var last = types.lastIndex
        if (last >= 0 && types[last] == TokenType.WHITE_SPACE) last--
        if (last < 0) return false
        for (k in ends[last] until start) if (buffer[k] == '\n') return false
        return types[last] in setOf(ZynTokens.IDENTIFIER, ZynTokens.TYPE_NAME, ZynTokens.NUMBER, ZynTokens.STRING, ZynTokens.CHAR, ZynTokens.RPAREN, ZynTokens.RBRACKET) ||
            (types[last] == ZynTokens.KEYWORD && buffer.subSequence(starts[last], ends[last]).toString() in setOf("true", "false", "null", "this"))
    }

    private fun nextNonSpace(from: Int, to: Int): Char {
        var k = from
        while (k < to && (buffer[k] == ' ' || buffer[k] == '\t')) k++
        return if (k < to) buffer[k] else '\u0000'
    }
}
