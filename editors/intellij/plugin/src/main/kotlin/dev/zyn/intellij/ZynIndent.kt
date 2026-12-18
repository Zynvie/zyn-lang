package dev.zyn.intellij

import com.intellij.application.options.IndentOptionsEditor
import com.intellij.application.options.SmartIndentOptionsEditor
import com.intellij.codeInsight.editorActions.TypedHandlerDelegate
import com.intellij.codeInsight.editorActions.enter.EnterHandlerDelegate
import com.intellij.lang.Language
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.editor.Caret
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.actionSystem.EditorActionHandler
import com.intellij.openapi.editor.actionSystem.EditorWriteActionHandler
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Ref
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.codeStyle.CodeStyleSettingsCustomizable
import com.intellij.psi.codeStyle.CommonCodeStyleSettings
import com.intellij.psi.codeStyle.LanguageCodeStyleSettingsProvider
import com.intellij.psi.tree.IElementType

/**
 * Indentation as in Java and Kotlin: 4 spaces that act like a tab. Tab puts in 4 spaces, Backspace in the
 * indentation takes out 4, Enter after `{`, `(` or `[` indents the new line, and a closing bracket typed on a
 * line of its own goes back to its opening bracket's indentation.
 */
const val ZYN_INDENT = 4

private val OPENERS = mapOf<IElementType, IElementType>(
    ZynTokens.LBRACE to ZynTokens.RBRACE,
    ZynTokens.LPAREN to ZynTokens.RPAREN,
    ZynTokens.LBRACKET to ZynTokens.RBRACKET,
)
private val CLOSERS = OPENERS.entries.associate { (open, close) -> close to open }

private fun isZyn(editor: Editor): Boolean =
    FileDocumentManager.getInstance().getFile(editor.document)?.fileType == ZynFileType

private fun indentOf(text: CharSequence): Int = text.takeWhile { it == ' ' }.length

private fun lineText(document: Document, line: Int): CharSequence =
    document.charsSequence.subSequence(document.getLineStartOffset(line), document.getLineEndOffset(line))

/** Sets the spaces at the start of [line] to [indent]. */
private fun setIndent(document: Document, line: Int, indent: Int) {
    val start = document.getLineStartOffset(line)
    val current = lineText(document, line).takeWhile { it == ' ' || it == '\t' }.length
    document.replaceString(start, start + current, " ".repeat(maxOf(0, indent)))
}

/** The default indentation: 4 spaces, never tabs. */
class ZynCodeStyleSettingsProvider : LanguageCodeStyleSettingsProvider() {
    override fun getLanguage(): Language = ZynLanguage

    override fun customizeDefaults(commonSettings: CommonCodeStyleSettings, indentOptions: CommonCodeStyleSettings.IndentOptions) {
        indentOptions.INDENT_SIZE = ZYN_INDENT
        indentOptions.TAB_SIZE = ZYN_INDENT
        indentOptions.CONTINUATION_INDENT_SIZE = ZYN_INDENT
        indentOptions.USE_TAB_CHARACTER = false
        indentOptions.SMART_TABS = false
    }

    override fun getIndentOptionsEditor(): IndentOptionsEditor = SmartIndentOptionsEditor()

    override fun customizeSettings(consumer: CodeStyleSettingsCustomizable, settingsType: SettingsType) {}

    override fun getCodeSample(settingsType: SettingsType): String = """
        fn greet(names: List<String>) {
            for name in names {
                println("Hello, {name}!")
            }
        }
    """.trimIndent()
}

/** Backspace in a line's indentation takes it back to the tab stop before, like deleting a tab. */
class ZynBackspaceHandler(private val original: EditorActionHandler) : EditorWriteActionHandler.ForEachCaret() {
    override fun executeWriteAction(editor: Editor, caret: Caret, dataContext: DataContext?) {
        if (isZyn(editor) && !caret.hasSelection()) {
            val document = editor.document
            val offset = caret.offset
            val start = document.getLineStartOffset(document.getLineNumber(offset))
            val before = document.charsSequence.subSequence(start, offset)
            if (before.isNotEmpty() && before.all { it == ' ' }) {
                val remove = (before.length - 1) % ZYN_INDENT + 1
                document.deleteString(offset - remove, offset)
                return
            }
        }
        original.execute(editor, caret, dataContext)
    }

    override fun isEnabledForCaret(editor: Editor, caret: Caret, dataContext: DataContext?) =
        original.isEnabled(editor, caret, dataContext)
}

/** Enter after an opening bracket indents the new line; between brackets, the closing one goes on the line after. */
class ZynEnterHandler : EnterHandlerDelegate {
    override fun preprocessEnter(
        file: PsiFile, editor: Editor, caretOffset: Ref<Int>, caretAdvance: Ref<Int>, dataContext: DataContext, originalHandler: EditorActionHandler?,
    ) = EnterHandlerDelegate.Result.Continue

    override fun postProcessEnter(file: PsiFile, editor: Editor, dataContext: DataContext): EnterHandlerDelegate.Result {
        if (file.fileType != ZynFileType) return EnterHandlerDelegate.Result.Continue
        indentAfterEnter(editor)
        PsiDocumentManager.getInstance(file.project).commitDocument(editor.document)
        return EnterHandlerDelegate.Result.Stop
    }
}

/** What Enter does in a Zyn file, once the line is broken: the caret is at the start of the new line's code. */
fun indentAfterEnter(editor: Editor) {
    val document = editor.document
    val caret = editor.caretModel
    val line = document.getLineNumber(caret.offset)
    if (line == 0) return
    val previous = lineText(document, line - 1)
    val baseIndent = indentOf(previous)
    val code = previous.trimEnd()
    val opens = code.isNotEmpty() && code.last() in "{([" || (code.endsWith("->") && code.contains('{'))
    if (!opens) return
    val lineStart = document.getLineStartOffset(line)
    val rest = document.charsSequence.subSequence(caret.offset, document.getLineEndOffset(line)).toString()
    val restCode = rest.trimStart()
    val inner = baseIndent + ZYN_INDENT
    if (restCode.isNotEmpty() && restCode.first() in "})]") {
        // `{|}`: the closing bracket goes on a line of its own, at the opening line's indentation
        document.replaceString(lineStart, document.getLineEndOffset(line), " ".repeat(inner) + "\n" + " ".repeat(baseIndent) + restCode)
    } else {
        setIndent(document, line, inner)
        // The platform may have put the closing bracket on the next line already
        if (restCode.isEmpty() && line + 1 < document.lineCount) {
            val next = lineText(document, line + 1).trimStart()
            if (next.isNotEmpty() && next.first() in "})]") setIndent(document, line + 1, baseIndent)
        }
    }
    caret.moveToOffset(document.getLineStartOffset(line) + inner)
}

/** A closing bracket typed on a line of its own goes back to its opening bracket's indentation. */
class ZynTypedHandler : TypedHandlerDelegate() {
    override fun charTyped(c: Char, project: Project, editor: Editor, file: PsiFile): Result {
        if (file.fileType != ZynFileType || c !in "})]") return Result.CONTINUE
        val document = editor.document
        val offset = editor.caretModel.offset
        val line = document.getLineNumber(offset)
        val lineStart = document.getLineStartOffset(line)
        if (offset - 1 < lineStart || document.charsSequence.subSequence(lineStart, offset - 1).any { it != ' ' && it != '\t' }) return Result.CONTINUE
        PsiDocumentManager.getInstance(project).commitDocument(document)
        val open = openingLine(editor, offset - 1) ?: return Result.CONTINUE
        val indent = indentOf(lineText(document, open))
        val before = offset - lineStart
        setIndent(document, line, indent)
        editor.caretModel.moveToOffset(offset - before + indent + 1)
        return Result.STOP
    }

    /** The line of the bracket that the one at [offset] closes, found with the editor's tokens (so brackets in strings don't count). */
    private fun openingLine(editor: Editor, offset: Int): Int? {
        val iterator = editor.highlighter.createIterator(offset)
        val closing = iterator.tokenType
        if (closing !in CLOSERS) return null
        var depth = 0
        while (!iterator.atEnd()) {
            val type = iterator.tokenType
            if (type in CLOSERS) depth++
            if (type in OPENERS) {
                depth--
                if (depth == 0) return editor.document.getLineNumber(iterator.start)
            }
            iterator.retreat()
        }
        return null
    }
}
