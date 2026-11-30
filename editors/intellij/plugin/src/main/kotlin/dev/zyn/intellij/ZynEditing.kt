package dev.zyn.intellij

import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.lang.ASTNode
import com.intellij.lang.BracePair
import com.intellij.lang.Commenter
import com.intellij.lang.PairedBraceMatcher
import com.intellij.lang.ParserDefinition
import com.intellij.lang.PsiParser
import com.intellij.lexer.Lexer
import com.intellij.openapi.project.Project
import com.intellij.psi.FileViewProvider
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.IFileElementType
import com.intellij.psi.tree.TokenSet

/**
 * The file's structure for IntelliJ: just its tokens. That's enough for comments and brace matching;
 * errors, types, navigation and completion come from the language server.
 */
class ZynParserDefinition : ParserDefinition {
    companion object {
        val FILE = IFileElementType(ZynLanguage)
    }

    override fun createLexer(project: Project?): Lexer = ZynLexer()

    override fun createParser(project: Project?): PsiParser = PsiParser { root, builder ->
        val marker = builder.mark()
        while (!builder.eof()) builder.advanceLexer()
        marker.done(root)
        builder.treeBuilt
    }

    override fun getFileNodeType() = FILE
    override fun getCommentTokens(): TokenSet = ZynTokens.COMMENTS
    override fun getStringLiteralElements(): TokenSet = ZynTokens.STRINGS
    override fun createElement(node: ASTNode): PsiElement = ASTWrapperPsiElement(node)
    override fun createFile(viewProvider: FileViewProvider): PsiFile = ZynFile(viewProvider)
}

/** Ctrl+/ and Ctrl+Shift+/ */
class ZynCommenter : Commenter {
    override fun getLineCommentPrefix() = "//"
    override fun getBlockCommentPrefix() = "/*"
    override fun getBlockCommentSuffix() = "*/"
    override fun getCommentedBlockCommentPrefix(): String? = null
    override fun getCommentedBlockCommentSuffix(): String? = null
}

class ZynBraceMatcher : PairedBraceMatcher {
    private val pairs = arrayOf(
        BracePair(ZynTokens.LBRACE, ZynTokens.RBRACE, true),
        BracePair(ZynTokens.LPAREN, ZynTokens.RPAREN, false),
        BracePair(ZynTokens.LBRACKET, ZynTokens.RBRACKET, false),
    )

    override fun getPairs() = pairs
    override fun isPairedBracesAllowedBeforeType(lbraceType: IElementType, contextType: IElementType?) = true
    override fun getCodeConstructStart(file: PsiFile?, openingBraceOffset: Int) = openingBraceOffset
}
