package dev.zyn.intellij

import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.platform.lsp.api.LspServerManager
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.UIUtil
import javax.swing.JComponent
import javax.swing.JPanel

/** Settings → Languages & Frameworks → Zyn: where zyn is, and the classpath for Java classes. */
@Service(Service.Level.APP)
@State(name = "ZynSettings", storages = [Storage("zyn.xml")])
class ZynSettings : SimplePersistentStateComponent<ZynSettings.Options>(Options()) {
    class Options : BaseState() {
        var zynPath by string("")
        var classpath by string("")
    }

    companion object {
        fun getInstance(): ZynSettings = service()
    }
}

class ZynConfigurable : Configurable {
    private val path = TextFieldWithBrowseButton()
    private val classpath = JBTextField()

    override fun getDisplayName() = "Zyn"

    override fun createComponent(): JComponent {
        path.addActionListener {
            val descriptor = FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor().withTitle("The zyn Command")
            FileChooser.chooseFile(descriptor, null, null) { file -> path.text = file.path }
        }
        fun hint(text: String) = JBLabel(text, UIUtil.ComponentStyle.SMALL, UIUtil.FontColor.BRIGHTER)
        return FormBuilder.createFormBuilder()
            .addLabeledComponent("Zyn command:", path)
            .addComponentToRightColumn(hint("Empty: zyn from the PATH. For example /path/to/zyn-lang/build/install/zyn/bin/zyn"))
            .addLabeledComponent("Java classpath:", classpath)
            .addComponentToRightColumn(hint("Jars with Java classes your programs import, like zyn's --classpath (for example libs/*)"))
            .addComponentFillVertically(JPanel(), 0)
            .panel
    }

    override fun isModified(): Boolean {
        val s = ZynSettings.getInstance().state
        return path.text != (s.zynPath ?: "") || classpath.text != (s.classpath ?: "")
    }

    override fun apply() {
        val s = ZynSettings.getInstance().state
        s.zynPath = path.text.trim()
        s.classpath = classpath.text.trim()
        // Start the language servers again with the new settings
        for (project in ProjectManager.getInstance().openProjects) {
            @Suppress("DEPRECATION")
            LspServerManager.getInstance(project).stopAndRestartIfNeeded(ZynLspServerSupportProvider::class.java)
        }
    }

    override fun reset() {
        val s = ZynSettings.getInstance().state
        path.text = s.zynPath ?: ""
        classpath.text = s.classpath ?: ""
    }
}
