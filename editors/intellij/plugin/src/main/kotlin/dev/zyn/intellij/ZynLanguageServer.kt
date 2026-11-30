package dev.zyn.intellij

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.PathEnvironmentVariableUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspServerSupportProvider
import com.intellij.platform.lsp.api.ProjectWideLspServerDescriptor

/**
 * Starts Zyn's language server (`zyn lsp`) for .zyn files, through IntelliJ's built-in LSP support. It gives
 * errors as you type, quick documentation with types, go to declaration, completion and the structure view.
 *
 * Uses the LSP class names from before 2026.1.4: they're deprecated since, but kept and working, so one
 * plugin runs from 2025.2.1 on.
 */
@Suppress("DEPRECATION")
class ZynLspServerSupportProvider : LspServerSupportProvider {
    override fun fileOpened(project: Project, file: VirtualFile, serverStarter: LspServerSupportProvider.LspServerStarter) {
        if (isZyn(file)) serverStarter.ensureServerStarted(ZynLspServerDescriptor(project))
    }
}

@Suppress("DEPRECATION")
class ZynLspServerDescriptor(project: Project) : ProjectWideLspServerDescriptor(project, "Zyn") {
    override fun isSupportedFile(file: VirtualFile) = isZyn(file)

    override fun createCommandLine(): GeneralCommandLine {
        val command = GeneralCommandLine(zynCommand(), "lsp").withCharset(Charsets.UTF_8)
        project.basePath?.let { command.withWorkDirectory(it) }
        return command
    }

    /** Settings for the server: the classpath for Java classes, like zyn's --classpath. */
    override fun createInitializationOptions(): Any = mapOf("classpath" to (ZynSettings.getInstance().state.classpath ?: ""))
}

fun isZyn(file: VirtualFile) = file.extension == "zyn"

/** The zyn command: from the settings, else found on the PATH, else just "zyn". */
fun zynCommand(): String {
    val configured = ZynSettings.getInstance().state.zynPath
    if (!configured.isNullOrBlank()) return configured
    val name = if (SystemInfo.isWindows) "zyn.bat" else "zyn"
    return PathEnvironmentVariableUtil.findInPath(name)?.path ?: name
}
