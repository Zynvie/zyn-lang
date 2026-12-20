package dev.zyn.intellij

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.PathEnvironmentVariableUtil
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.LspIntegrationProvider
import com.intellij.platform.lsp.api.ProjectWideLspClientDescriptor
import com.intellij.platform.lsp.api.customization.LspCodeLensCustomizer
import com.intellij.platform.lsp.api.customization.LspCodeLensSupport
import com.intellij.platform.lsp.api.customization.LspCustomization
import com.intellij.platform.lsp.api.customization.LspOnTypeFormattingCustomizer
import com.intellij.platform.lsp.api.customization.LspOnTypeFormattingDisabled
import com.intellij.platform.lsp.api.customization.LspOnTypeFormattingSupport
import com.intellij.platform.lsp.api.lsWidget.LspClientWidgetItem
import com.google.gson.JsonPrimitive
import org.eclipse.lsp4j.Command
import java.awt.event.MouseEvent

/**
 * Starts Zyn's language server (`zyn lsp`) for .zyn files, through IntelliJ's built-in LSP support. IntelliJ asks it
 * for errors as you type, completion, quick documentation, navigation, find usages, rename, quick fixes, inlay hints,
 * the structure view, call and type hierarchies, and more.
 */
class ZynLspIntegrationProvider : LspIntegrationProvider {
    override fun fileOpened(project: Project, file: VirtualFile, clientStarter: LspIntegrationProvider.LspClientStarter) {
        if (isZyn(file)) clientStarter.ensureClientStarted(ZynLspClientDescriptor(project))
    }

    // Zyn in the status bar's language services, with a link to its settings
    override fun createWidgetItem(lspClient: LspClient, currentFile: VirtualFile?) =
        LspClientWidgetItem(lspClient, currentFile, ZynIcons.FILE, ZynConfigurable::class.java)
}

class ZynLspClientDescriptor(project: Project) : ProjectWideLspClientDescriptor(project, "Zyn") {
    override fun isSupportedFile(file: VirtualFile) = isZyn(file)

    override fun createCommandLine(): GeneralCommandLine {
        val command = GeneralCommandLine(zynCommand(), "lsp").withCharset(Charsets.UTF_8)
        project.basePath?.let { command.withWorkDirectory(it) }
        return command
    }

    /** Settings for the server: the classpath for Java classes, like zyn's --classpath. */
    override fun createInitializationOptions(): Any = mapOf("classpath" to (ZynSettings.getInstance().state.classpath ?: ""))

    override val lspCustomization: LspCustomization = object : LspCustomization() {
        // Formatting as you type only when it's turned on in the settings
        override val onTypeFormattingCustomizer: LspOnTypeFormattingCustomizer
            get() = if (ZynSettings.getInstance().state.formatOnType) LspOnTypeFormattingSupport() else LspOnTypeFormattingDisabled

        override val codeLensCustomizer: LspCodeLensCustomizer = object : LspCodeLensSupport() {
            // "N references" above a declaration: IntelliJ's usages popup, on the declaration's name; "N implementations":
            // its implementations popup
            override fun codeLensClicked(lspClient: LspClient, contextFile: VirtualFile, command: Command, mouseEvent: MouseEvent?) {
                val args = command.arguments.orEmpty().map { (it as? JsonPrimitive) }
                val actionId = when (command.command) {
                    "zyn.showReferences" -> "ShowUsages"
                    "zyn.showImplementations" -> "GotoImplementation"
                    else -> null
                }
                if (actionId == null || args.size < 3) {
                    super.codeLensClicked(lspClient, contextFile, command, mouseEvent)
                    return
                }
                val target = lspClient.descriptor.findFileByUri(args[0]?.asString ?: return) ?: return
                OpenFileDescriptor(project, target, args[1]?.asInt ?: 0, args[2]?.asInt ?: 0).navigate(true)
                val editor = FileEditorManager.getInstance(project).selectedTextEditor ?: return
                val action = ActionManager.getInstance().getAction(actionId) ?: return
                ActionManager.getInstance().tryToExecute(action, mouseEvent, editor.contentComponent, ActionPlaces.EDITOR_INLAY, true)
            }
        }
    }
}

fun isZyn(file: VirtualFile) = file.extension == "zyn"

/** The zyn command: from the settings, else found on the PATH, else just "zyn". */
fun zynCommand(): String {
    val configured = ZynSettings.getInstance().state.zynPath
    if (!configured.isNullOrBlank()) return configured
    val name = if (SystemInfo.isWindows) "zyn.exe" else "zyn"
    return PathEnvironmentVariableUtil.findInPath(name)?.path ?: name
}
