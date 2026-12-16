package dev.zyn.intellij

import com.intellij.lexer.Lexer
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors as Default
import com.intellij.openapi.editor.HighlighterColors
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.editor.colors.TextAttributesKey.createTextAttributesKey
import com.intellij.openapi.fileTypes.SyntaxHighlighter
import com.intellij.openapi.fileTypes.SyntaxHighlighterBase
import com.intellij.openapi.fileTypes.SyntaxHighlighterFactory
import com.intellij.openapi.options.colors.AttributesDescriptor
import com.intellij.openapi.options.colors.ColorDescriptor
import com.intellij.openapi.options.colors.ColorSettingsPage
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType

object ZynColors {
    val KEYWORD = createTextAttributesKey("ZYN_KEYWORD", Default.KEYWORD)
    val IDENTIFIER = createTextAttributesKey("ZYN_IDENTIFIER", Default.IDENTIFIER)
    val TYPE = createTextAttributesKey("ZYN_TYPE", Default.CLASS_NAME)
    val NUMBER = createTextAttributesKey("ZYN_NUMBER", Default.NUMBER)
    val STRING = createTextAttributesKey("ZYN_STRING", Default.STRING)
    val ESCAPE = createTextAttributesKey("ZYN_ESCAPE", Default.VALID_STRING_ESCAPE)
    val BAD_ESCAPE = createTextAttributesKey("ZYN_BAD_ESCAPE", Default.INVALID_STRING_ESCAPE)
    val INTERPOLATION = createTextAttributesKey("ZYN_INTERPOLATION", Default.VALID_STRING_ESCAPE)
    val LINE_COMMENT = createTextAttributesKey("ZYN_LINE_COMMENT", Default.LINE_COMMENT)
    val BLOCK_COMMENT = createTextAttributesKey("ZYN_BLOCK_COMMENT", Default.BLOCK_COMMENT)
    val ANNOTATION = createTextAttributesKey("ZYN_ANNOTATION", Default.METADATA)
    val OPERATOR = createTextAttributesKey("ZYN_OPERATOR", Default.OPERATION_SIGN)
    val BRACES = createTextAttributesKey("ZYN_BRACES", Default.BRACES)
    val PARENTHESES = createTextAttributesKey("ZYN_PARENTHESES", Default.PARENTHESES)
    val BRACKETS = createTextAttributesKey("ZYN_BRACKETS", Default.BRACKETS)
    val COMMA = createTextAttributesKey("ZYN_COMMA", Default.COMMA)
    val DOT = createTextAttributesKey("ZYN_DOT", Default.DOT)
    val BAD_CHARACTER = createTextAttributesKey("ZYN_BAD_CHARACTER", HighlighterColors.BAD_CHARACTER)
}

class ZynSyntaxHighlighter : SyntaxHighlighterBase() {
    override fun getHighlightingLexer(): Lexer = ZynLexer()

    override fun getTokenHighlights(type: IElementType): Array<TextAttributesKey> = pack(
        when (type) {
            ZynTokens.KEYWORD -> ZynColors.KEYWORD
            ZynTokens.IDENTIFIER -> ZynColors.IDENTIFIER
            ZynTokens.TYPE_NAME -> ZynColors.TYPE
            ZynTokens.NUMBER -> ZynColors.NUMBER
            ZynTokens.STRING, ZynTokens.CHAR -> ZynColors.STRING
            ZynTokens.ESCAPE -> ZynColors.ESCAPE
            ZynTokens.BAD_ESCAPE -> ZynColors.BAD_ESCAPE
            ZynTokens.INTERPOLATION -> ZynColors.INTERPOLATION
            ZynTokens.LINE_COMMENT -> ZynColors.LINE_COMMENT
            ZynTokens.BLOCK_COMMENT -> ZynColors.BLOCK_COMMENT
            ZynTokens.ANNOTATION -> ZynColors.ANNOTATION
            ZynTokens.OPERATOR -> ZynColors.OPERATOR
            ZynTokens.LBRACE, ZynTokens.RBRACE -> ZynColors.BRACES
            ZynTokens.LPAREN, ZynTokens.RPAREN -> ZynColors.PARENTHESES
            ZynTokens.LBRACKET, ZynTokens.RBRACKET -> ZynColors.BRACKETS
            ZynTokens.COMMA -> ZynColors.COMMA
            ZynTokens.DOT -> ZynColors.DOT
            TokenType.BAD_CHARACTER -> ZynColors.BAD_CHARACTER
            else -> null
        },
    )
}

class ZynSyntaxHighlighterFactory : SyntaxHighlighterFactory() {
    override fun getSyntaxHighlighter(project: Project?, virtualFile: VirtualFile?): SyntaxHighlighter = ZynSyntaxHighlighter()
}

/** Settings → Editor → Color Scheme → Zyn, to change the colors. */
class ZynColorSettingsPage : ColorSettingsPage {
    private val descriptors = arrayOf(
        AttributesDescriptor("Keyword", ZynColors.KEYWORD),
        AttributesDescriptor("Identifier", ZynColors.IDENTIFIER),
        AttributesDescriptor("Type", ZynColors.TYPE),
        AttributesDescriptor("Number", ZynColors.NUMBER),
        AttributesDescriptor("String", ZynColors.STRING),
        AttributesDescriptor("Escape sequence", ZynColors.ESCAPE),
        AttributesDescriptor("Invalid escape sequence", ZynColors.BAD_ESCAPE),
        AttributesDescriptor("Interpolation braces", ZynColors.INTERPOLATION),
        AttributesDescriptor("Line comment", ZynColors.LINE_COMMENT),
        AttributesDescriptor("Block comment", ZynColors.BLOCK_COMMENT),
        AttributesDescriptor("Annotation", ZynColors.ANNOTATION),
        AttributesDescriptor("Operator", ZynColors.OPERATOR),
        AttributesDescriptor("Braces", ZynColors.BRACES),
        AttributesDescriptor("Parentheses", ZynColors.PARENTHESES),
        AttributesDescriptor("Brackets", ZynColors.BRACKETS),
        AttributesDescriptor("Comma", ZynColors.COMMA),
        AttributesDescriptor("Dot", ZynColors.DOT),
        AttributesDescriptor("Bad character", ZynColors.BAD_CHARACTER),
    )

    override fun getIcon() = ZynIcons.FILE
    override fun getHighlighter(): SyntaxHighlighter = ZynSyntaxHighlighter()
    override fun getDemoText() = """
        // A tour of Zyn's colors
        jimport java.util.UUID

        data User(name: String, age: Int)

        /* Block comments /* nest */ too */
        @Deprecated(since = "2")
        fn greet(user: User, loud: Bool = false): String {
            let text = "Hello, {user.name}!\n"
            return if loud { text.uppercase() } else { text }
        }

        let total = [1, 2, 3].map { it * 2 } |> sum
        println(greet(User("Ada", 36)) ?? 'x')
    """.trimIndent()

    override fun getAdditionalHighlightingTagToDescriptorMap(): Map<String, TextAttributesKey>? = null
    override fun getAttributeDescriptors() = descriptors
    override fun getColorDescriptors(): Array<ColorDescriptor> = ColorDescriptor.EMPTY_ARRAY
    override fun getDisplayName() = "Zyn"
}
