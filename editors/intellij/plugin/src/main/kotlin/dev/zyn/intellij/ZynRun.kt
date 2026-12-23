package dev.zyn.intellij

import com.intellij.execution.DefaultExecutionResult
import com.intellij.execution.ExecutionResult
import com.intellij.execution.Executor
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.runners.ProgramRunner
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
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.util.Ref
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.ui.components.JBTextField
import com.intellij.util.execution.ParametersListUtil
import com.intellij.util.ui.FormBuilder
import java.io.OutputStream
import javax.swing.JComponent

/*
 * Running Zyn from the IDE: a "Zyn" run configuration for any zyn command (run, test with --only for one test, build,
 * deps, publish, a project task, ...), ▶ icons in the gutter next to `fn main` and each `test` block, and Run on a
 * .zyn file's context menu.
 */

class ZynRunConfigurationType : ConfigurationTypeBase("ZynRunConfiguration", "Zyn", "Run a Zyn program, its tests, or another zyn command", ZynIcons.FILE) {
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

/** The zyn commands the run configuration offers (any other can be typed in). */
val ZYN_COMMANDS = listOf("run", "test", "build", "check", "bench", "profile", "deps", "publish", "clean", "prepare", "task", "tasks", "doc", "fmt")

/** The commands that take a .zyn file (in a project it can be left out). */
private val FILE_COMMANDS = setOf("run", "test", "build", "check", "bench", "profile", "fmt")

class ZynRunOptions : RunConfigurationOptions() {
    /** The zyn command: run, test, build, ... (empty: run, as before there was a choice). */
    var command by string("run")
    /** The .zyn file (empty in a project: its main file). */
    var file by string("")
    /** For run: empty runs the program. For test (and run, for older configurations): "*" or empty runs all the
     * tests, otherwise the test with this name. */
    var test by string("")
    /** The command's own options, like `--native -o app` for build, or a task's name for task. */
    var commandArguments by string("")
    /** Arguments for the program (when running or profiling it). */
    var programArguments by string("")
    /** Where zyn runs (empty: the project's folder). */
    var workingDirectory by string("")
}

class ZynRunConfiguration(project: Project, factory: ConfigurationFactory, name: String) :
    RunConfigurationBase<ZynRunOptions>(project, factory, name) {

    public override fun getOptions(): ZynRunOptions = super.getOptions() as ZynRunOptions

    override fun getConfigurationEditor(): SettingsEditor<out RunConfiguration> = ZynRunSettingsEditor(project)

    override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState {
        // Debugging (the optional debug part of the plugin): zyn dap runs the program, so nothing starts here
        if (executor.id == DefaultDebugExecutor.EXECUTOR_ID) return DebuggedState(project)
        return object : CommandLineState(environment) {
            override fun startProcess(): ProcessHandler {
                val command = GeneralCommandLine(zynCommand()).withCharset(Charsets.UTF_8)
                command.addParameters(zynArguments(options))
                zynWorkingDirectory(project, options)?.let { command.withWorkDirectory(it) }
                val handler = KillableColoredProcessHandler(command)
                ProcessTerminatedListener.attach(handler)
                return handler
            }
        }
    }
}

/** Where zyn runs for a run configuration's options: its working directory, or the project's folder. */
fun zynWorkingDirectory(project: Project, o: ZynRunOptions?): String? = o?.workingDirectory.orEmpty().ifBlank { project.basePath }

/** What Debug runs in place of the program: a console, and a process that ends with the debugging session. */
private class DebuggedState(private val project: Project) : RunProfileState {
    override fun execute(executor: Executor, runner: ProgramRunner<*>): ExecutionResult {
        val handler = DebuggedProcessHandler()
        val console = TextConsoleBuilderFactory.getInstance().createBuilder(project).console
        console.attachToProcess(handler)
        return DefaultExecutionResult(console, handler)
    }
}

private class DebuggedProcessHandler : ProcessHandler() {
    override fun destroyProcessImpl() = notifyProcessTerminated(0)
    override fun detachProcessImpl() = notifyProcessDetached()
    override fun detachIsDefault() = false
    override fun getProcessInput(): OutputStream? = null
}

/** What comes after `zyn` for [o]: the command, its options, the file, and for run and profile the program's arguments. */
fun zynArguments(o: ZynRunOptions): List<String> {
    val file = o.file.orEmpty()
    val test = o.test.orEmpty()
    var command = o.command.orEmpty().trim().ifEmpty { "run" }
    // Older configurations ran a test with command run and a test name
    if (command == "run" && test.isNotEmpty()) command = "test"
    val args = mutableListOf(command)
    // The command's options go before the file: after it, run's arguments are the program's
    args += ParametersListUtil.parse(o.commandArguments.orEmpty())
    if (command == "test" && test.isNotEmpty() && test != "*") args += listOf("--only", test)
    if (command in FILE_COMMANDS && file.isNotEmpty()) args += file
    if (command == "run" || command == "profile") args += ParametersListUtil.parse(o.programArguments.orEmpty())
    return args
}

class ZynRunSettingsEditor(project: Project) : SettingsEditor<ZynRunConfiguration>() {
    private val command = ComboBox(ZYN_COMMANDS.toTypedArray()).apply { isEditable = true }
    private val file = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(project, FileChooserDescriptorFactory.createSingleFileDescriptor("zyn").withTitle("The Zyn File"))
    }
    private val test = JBTextField()
    private val commandArguments = JBTextField()
    private val arguments = JBTextField()
    private val folder = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(project, FileChooserDescriptorFactory.createSingleFolderDescriptor().withTitle("Working Directory"))
    }

    override fun resetEditorFrom(c: ZynRunConfiguration) {
        val o = c.options
        val chosen = o.command.orEmpty().ifEmpty { "run" }
        command.selectedItem = if (chosen == "run" && o.test.orEmpty().isNotEmpty()) "test" else chosen
        file.text = o.file.orEmpty()
        test.text = o.test.orEmpty()
        commandArguments.text = o.commandArguments.orEmpty()
        arguments.text = o.programArguments.orEmpty()
        folder.text = o.workingDirectory.orEmpty()
    }

    override fun applyEditorTo(c: ZynRunConfiguration) {
        val o = c.options
        o.command = (command.editor.item as? String ?: command.selectedItem as? String ?: "run").trim()
        o.file = file.text
        o.test = if (o.command == "test") test.text else ""
        o.commandArguments = commandArguments.text
        o.programArguments = arguments.text
        o.workingDirectory = folder.text
    }

    override fun createEditor(): JComponent = FormBuilder.createFormBuilder()
        .addLabeledComponent("Command:", command)
        .addLabeledComponent("File (empty in a project: its main file):", file)
        .addLabeledComponent("Test (for test; empty: all of them):", test)
        .addLabeledComponent("Command options (like --native -o app, or a task's name):", commandArguments)
        .addLabeledComponent("Program arguments (for run):", arguments)
        .addLabeledComponent("Working directory (empty: the project's):", folder)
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
        configuration.options.command = if (test != null) "test" else "run"
        configuration.options.file = vf.path
        configuration.options.test = test.orEmpty()
        configuration.name = if (test != null) "Test: $test" else vf.name
        return true
    }

    override fun isConfigurationFromContext(configuration: ZynRunConfiguration, context: ConfigurationContext): Boolean {
        val element = context.psiLocation ?: return false
        val vf = element.containingFile?.virtualFile ?: return false
        val test = testOnLine(element)
        val command = configuration.options.command.orEmpty().ifEmpty { "run" }
        val wanted = if (test != null) "test" else "run"
        return configuration.options.file == vf.path && configuration.options.test.orEmpty() == test.orEmpty() &&
            (command == wanted || command == "run" && test != null) && configuration.options.commandArguments.orEmpty().isEmpty()
    }
}
