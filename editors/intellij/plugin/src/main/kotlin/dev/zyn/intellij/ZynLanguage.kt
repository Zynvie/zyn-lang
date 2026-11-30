package dev.zyn.intellij

import com.intellij.extapi.psi.PsiFileBase
import com.intellij.lang.Language
import com.intellij.openapi.fileTypes.LanguageFileType
import com.intellij.openapi.util.IconLoader
import com.intellij.psi.FileViewProvider
import javax.swing.Icon

/** The Zyn language, for .zyn files. */
object ZynLanguage : Language("Zyn")

object ZynIcons {
    @JvmField
    val FILE: Icon = IconLoader.getIcon("/icons/zyn.svg", ZynIcons::class.java)
}

object ZynFileType : LanguageFileType(ZynLanguage) {
    override fun getName() = "Zyn"
    override fun getDescription() = "Zyn source file"
    override fun getDefaultExtension() = "zyn"
    override fun getIcon(): Icon = ZynIcons.FILE
}

/** A .zyn file. Its contents are tokens only: checking and understanding code is the language server's job. */
class ZynFile(viewProvider: FileViewProvider) : PsiFileBase(viewProvider, ZynLanguage) {
    override fun getFileType() = ZynFileType
    override fun toString() = "Zyn file"
}
