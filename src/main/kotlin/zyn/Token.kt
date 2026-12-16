package zyn

/** A position in a source file. Lines and columns start at 1. [file] is empty for code that isn't from a file. */
data class Pos(val line: Int, val col: Int, val file: String = "")

enum class TokenType {
    // Literals
    INT, FLOAT, STRING, CHAR, IDENTIFIER,

    // Keywords
    LET, VAR, FN, RETURN, IF, ELSE, WHILE, FOR, IN, BREAK, CONTINUE,
    MATCH, ENUM, DATA, CLASS, INTERFACE, OPEN, OVERRIDE, IMPORT, JIMPORT, TEST, TRY,
    TRUE, FALSE, NULL, IS, THIS, SUPER,

    // Punctuation
    LPAREN, RPAREN, LBRACE, RBRACE, LBRACKET, RBRACKET,
    COMMA, DOT, COLON, ARROW, AT,

    // Operators
    PLUS, MINUS, STAR, SLASH, PERCENT,
    EQ, PLUS_EQ, MINUS_EQ, STAR_EQ, SLASH_EQ, PERCENT_EQ,
    EQ_EQ, BANG_EQ, LT, LT_EQ, GT, GT_EQ,
    BANG, AND_AND, OR_OR,
    DOT_DOT, DOT_DOT_LT, PIPE,
    QUESTION, QUESTION_DOT, QUESTION_QUESTION,

    // Structure
    NEWLINE, EOF,
}

/** A piece of a string literal: plain text, or the source code inside `{ }`. */
sealed interface StringPart
data class TextPart(val text: String) : StringPart
data class CodePart(val source: String, val pos: Pos) : StringPart

/** For STRING tokens, [literal] is a List<StringPart>. */
data class Token(
    val type: TokenType,
    val text: String,
    val literal: Any?,
    val pos: Pos,
) {
    /** How the token is shown in error messages. */
    fun describe(): String = when (type) {
        TokenType.NEWLINE -> "end of line"
        TokenType.EOF -> "end of file"
        TokenType.STRING -> "string"
        else -> "'$text'"
    }
}

val KEYWORDS: Map<String, TokenType> = mapOf(
    "let" to TokenType.LET,
    "var" to TokenType.VAR,
    "fn" to TokenType.FN,
    "return" to TokenType.RETURN,
    "if" to TokenType.IF,
    "else" to TokenType.ELSE,
    "while" to TokenType.WHILE,
    "for" to TokenType.FOR,
    "in" to TokenType.IN,
    "break" to TokenType.BREAK,
    "continue" to TokenType.CONTINUE,
    "match" to TokenType.MATCH,
    "enum" to TokenType.ENUM,
    "data" to TokenType.DATA,
    "class" to TokenType.CLASS,
    "interface" to TokenType.INTERFACE,
    "open" to TokenType.OPEN,
    "override" to TokenType.OVERRIDE,
    "import" to TokenType.IMPORT,
    "jimport" to TokenType.JIMPORT,
    "test" to TokenType.TEST,
    "try" to TokenType.TRY,
    "true" to TokenType.TRUE,
    "false" to TokenType.FALSE,
    "null" to TokenType.NULL,
    "is" to TokenType.IS,
    "this" to TokenType.THIS,
    "super" to TokenType.SUPER,
)
