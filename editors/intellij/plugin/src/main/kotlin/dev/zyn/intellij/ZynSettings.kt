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
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.UIUtil
import javax.swing.JComponent
import javax.swing.JPanel

/** Settings → Languages & Frameworks → Zyn: where zyn is, the classpath for Java classes, and formatting as you type. */
@Service(Service.Level.APP)
@State(name = "ZynSettings", storages = [Storage("zyn.xml")])
class ZynSettings : SimplePersistentStateComponent<ZynSettings.Options>(Options()) {
    class Options : BaseState() {
        var zynPath by string("")
        var classpath by string("")
        var formatOnType by property(false)
        var hotReloadOnSave by property(true)
    }

    companion object {
        fun getInstance(): ZynSettings = service()
    }
}

class ZynConfigurable : Configurable {
    private val path = TextFieldWithBrowseButton()
    private val classpath = JBTextField()
    private val formatOnType = JBCheckBox("Format code as you type")
    private val hotReloadOnSave = JBCheckBox("While debugging, put saved code into the running program")

    override fun getDisplayName() = "Zyn"

    override fun createComponent(): JComponent {
        path.addActionListener {
            val descriptor = FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor().withTitle("The zyn Command")
            FileChooser.chooseFile(descriptor, null, null) { file -> path.text = file.path }
        }
        fun hint(text: String) = JBLabel(text, UIUtil.ComponentStyle.SMALL, UIUtil.FontColor.BRIGHTER)
        return FormBuilder.createFormBuilder()
            .addLabeledComponent("Zyn command:", path)
            .addComponentToRightColumn(hint("Empty: zyn from the PATH. For example /path/to/zyn-lang/compiler/build/zyn"))
            .addLabeledComponent("Java classpath:", classpath)
            .addComponentToRightColumn(hint("Jars with Java classes your programs import, like zyn's --classpath (for example libs/*)"))
            .addComponent(formatOnType)
            .addComponent(hint("Lines are formatted when you type } or press Enter. Off by default: Code → Reformat Code still formats on request"))
            .addComponent(hotReloadOnSave)
            .addComponent(hint("The program goes on without starting again. Run → Debugging Actions → Reload Changed Zyn Code does it on request"))
            .addComponentFillVertically(JPanel(), 0)
            .panel
    }

    override fun isModified(): Boolean {
        val s = ZynSettings.getInstance().state
        return path.text != (s.zynPath ?: "") || classpath.text != (s.classpath ?: "") || formatOnType.isSelected != s.formatOnType ||
            hotReloadOnSave.isSelected != s.hotReloadOnSave
    }

    override fun apply() {
        val s = ZynSettings.getInstance().state
        s.zynPath = path.text.trim()
        s.classpath = classpath.text.trim()
        s.formatOnType = formatOnType.isSelected
        s.hotReloadOnSave = hotReloadOnSave.isSelected
        // Start the language servers again with the new settings
        for (project in ProjectManager.getInstance().openProjects) {
            LspClientManager.getInstance(project).stopAndRestartClientsIfNeeded(ZynLspIntegrationProvider::class.java)
        }
    }

    override fun reset() {
        val s = ZynSettings.getInstance().state
        path.text = s.zynPath ?: ""
        classpath.text = s.classpath ?: ""
        formatOnType.isSelected = s.formatOnType
        hotReloadOnSave.isSelected = s.hotReloadOnSave
    }
}
