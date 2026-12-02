package dev.zyn.intellij

import com.intellij.execution.Executor
import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.actions.LazyRunConfigurationProducer
import com.intellij.execution.configurations.CommandLineState
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationType
import com.intellij.execution.configurations.ConfigurationTypeBase
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.configurations.RunConfigurationBase
import com.intellij.execution.configurations.RunConfigurationOptions
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.lineMarker.RunLineMarkerContributor
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessTerminatedListener
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.icons.AllIcons
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.util.Ref
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.ui.components.JBTextField
import com.intellij.util.execution.ParametersListUtil
import com.intellij.util.ui.FormBuilder
import javax.swing.JComponent

/*
 * Running Zyn programs and tests from the IDE: a "Zyn" run configuration (zyn run, or zyn test with --only for one
 * test), ▶ icons in the gutter next to `fn main` and each `test` block, and Run on a .zyn file's context menu.
 */

class ZynRunConfigurationType : ConfigurationTypeBase("ZynRunConfiguration", "Zyn", "Run a Zyn program or its tests", ZynIcons.FILE) {
    init {
        addFactory(ZynConfigurationFactory(this))
    }

    companion object {
        fun instance(): ZynRunConfigurationType = ConfigurationTypeUtil.findConfigurationType(ZynRunConfigurationType::class.java)
    }
}

class ZynConfigurationFactory(type: ConfigurationType) : ConfigurationFactory(type) {
    override fun getId() = "Zyn"
    override fun createTemplateConfiguration(project: Project): RunConfiguration = ZynRunConfiguration(project, this, "Zyn")
    override fun getOptionsClass() = ZynRunOptions::class.java
}

class ZynRunOptions : RunConfigurationOptions() {
    /** The .zyn file. */
    var file by string("")
    /** Empty: run the program. "*": all its tests. Otherwise: the test with this name. */
    var test by string("")
    /** Arguments for the program (when running it). */
    var programArguments by string("")
}

class ZynRunConfiguration(project: Project, factory: ConfigurationFactory, name: String) :
    RunConfigurationBase<ZynRunOptions>(project, factory, name) {

    public override fun getOptions(): ZynRunOptions = super.getOptions() as ZynRunOptions

    override fun getConfigurationEditor(): SettingsEditor<out RunConfiguration> = ZynRunSettingsEditor(project)

    override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState = object : CommandLineState(environment) {
        override fun startProcess(): ProcessHandler {
            val o = options
            val file = o.file.orEmpty()
            val command = GeneralCommandLine(zynCommand()).withCharset(Charsets.UTF_8)
            when (val test = o.test.orEmpty()) {
                "" -> {
                    command.addParameters("run", file)
                    command.addParameters(ParametersListUtil.parse(o.programArguments.orEmpty()))
                }
                "*" -> command.addParameters("test", file)
                else -> command.addParameters("test", "--only", test, file)
            }
            project.basePath?.let { command.withWorkDirectory(it) }
            val handler = KillableColoredProcessHandler(command)
            ProcessTerminatedListener.attach(handler)
            return handler
        }
    }
}

class ZynRunSettingsEditor(project: Project) : SettingsEditor<ZynRunConfiguration>() {
    private val file = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(project, FileChooserDescriptorFactory.createSingleFileDescriptor("zyn").withTitle("The Zyn File"))
    }
    private val test = JBTextField()
    private val arguments = JBTextField()

    override fun resetEditorFrom(c: ZynRunConfiguration) {
        file.text = c.options.file.orEmpty()
        test.text = c.options.test.orEmpty()
        arguments.text = c.options.programArguments.orEmpty()
    }

    override fun applyEditorTo(c: ZynRunConfiguration) {
        c.options.file = file.text
        c.options.test = test.text
        c.options.programArguments = arguments.text
    }

    override fun createEditor(): JComponent = FormBuilder.createFormBuilder()
        .addLabeledComponent("File:", file)
        .addLabeledComponent("Test (empty: run the program, *: all tests):", test)
        .addLabeledComponent("Program arguments:", arguments)
        .panel
}

/** The test declared on the line of [element] (`test "name" {`), if it's one; null for other lines. */
private fun testOnLine(element: PsiElement): String? {
    val line = lineOf(element) ?: return null
    return Regex("""^test\s+"((?:[^"\\]|\\.)*)"""").find(line)?.groupValues?.get(1)?.replace("\\\"", "\"")
}

/** The text of the line [element] starts, if it starts it (declarations at the top level of a file do). */
private fun lineOf(element: PsiElement): String? {
    val doc = PsiDocumentManager.getInstance(element.project).getDocument(element.containingFile ?: return null) ?: return null
    val offset = element.textRange.startOffset
    val line = doc.getLineNumber(offset)
    if (doc.getLineStartOffset(line) != offset) return null
    return doc.getText(TextRange(doc.getLineStartOffset(line), doc.getLineEndOffset(line)))
}

/** ▶ in the gutter next to `fn main` and each `test`. */
class ZynRunLineMarkerContributor : RunLineMarkerContributor() {
    override fun getInfo(element: PsiElement): Info? {
        if (element.firstChild != null) return null
        val word = element.text
        if (word != "fn" && word != "test") return null
        val line = lineOf(element) ?: return null
        val runnable = (word == "fn" && Regex("""^fn\s+main\s*\(""").containsMatchIn(line)) || (word == "test" && testOnLine(element) != null)
        return if (runnable) withExecutorActions(AllIcons.RunConfigurations.TestState.Run) else null
    }
}

/** Makes the run configuration for what's clicked: a test's line runs that test; anything else in a file runs it. */
class ZynRunConfigurationProducer : LazyRunConfigurationProducer<ZynRunConfiguration>() {
    override fun getConfigurationFactory(): ConfigurationFactory = ZynRunConfigurationType.instance().configurationFactories[0]

    override fun setupConfigurationFromContext(configuration: ZynRunConfiguration, context: ConfigurationContext, sourceElement: Ref<PsiElement>): Boolean {
        val element = context.psiLocation ?: return false
        val vf = element.containingFile?.virtualFile ?: return false
        if (!isZyn(vf)) return false
        val test = testOnLine(element)
        configuration.options.file = vf.path
        configuration.options.test = test.orEmpty()
        configuration.name = if (test != null) "Test: $test" else vf.name
        return true
    }

    override fun isConfigurationFromContext(configuration: ZynRunConfiguration, context: ConfigurationContext): Boolean {
        val element = context.psiLocation ?: return false
        val vf = element.containingFile?.virtualFile ?: return false
        return configuration.options.file == vf.path && configuration.options.test.orEmpty() == testOnLine(element).orEmpty()
    }
}
