package dev.zyn.intellij.debug

import com.intellij.execution.runners.ExecutionUtil
import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.platform.dap.xdebugger.DapXDebugProcess
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.jetbrains.dap.protocol.DapRequestFailedException
import com.jetbrains.dap.protocol.RequestType
import dev.zyn.intellij.ZynRunConfiguration
import dev.zyn.intellij.ZynSettings
import dev.zyn.intellij.isZyn
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/*
 * Hot reload: when a .zyn file is saved while a Zyn program is being debugged, `zyn dap` puts the new code into it, and
 * the program goes on without starting again. If the program can't go on with the change, a notification says why, and
 * offers to restart it. The debug console says what was reloaded.
 */

/** zyn dap's own request for it. The answer: `reloaded`, `broken` (the code has errors) and `message`. */
private val hotReload = RequestType("hotReload", JsonObject.serializer(), JsonObject.serializer())

/** The project's debugging sessions of Zyn programs. */
private fun zynSessions(project: Project): List<XDebugSession> =
    XDebuggerManager.getInstance(project).debugSessions.filter { !it.isStopped && it.runProfile is ZynRunConfiguration && it.debugProcess is DapXDebugProcess }

/** Reloads the project's programs. */
@Service(Service.Level.PROJECT)
class ZynHotReload(private val project: Project, private val scope: CoroutineScope) {
    private var next: Job? = null
    private val asked = AtomicBoolean()

    /**
     * Reloads them in a moment: saving everything changes several files, and one reload takes them all. [byAction]: with
     * the action, not because a file was saved, so there's always something to say.
     */
    @Synchronized
    fun reloadSoon(byAction: Boolean) {
        if (byAction) asked.set(true)
        next?.cancel()
        next = scope.launch {
            delay(100)
            val said = asked.getAndSet(false)
            for (session in zynSessions(project)) scope.launch { reload(session, said) }
        }
    }

    private suspend fun reload(session: XDebugSession, byAction: Boolean) {
        val program = (session.debugProcess as DapXDebugProcess).dapDebugSession
        val answer = try {
            program.withSession { endpoint.request(hotReload, JsonObject(emptyMap())).getOrThrow() }
        } catch (e: DapRequestFailedException) {
            // The program has ended, say
            if (byAction) say(session, e.message ?: "The program isn't running", NotificationType.WARNING)
            return
        }
        fun flag(name: String) = (answer[name] as? JsonPrimitive)?.booleanOrNull == true
        val message = (answer["message"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        when {
            flag("reloaded") -> if (message.isNotEmpty() || byAction) say(session, message.ifEmpty { "Nothing to reload" }, NotificationType.INFORMATION)
            // Code that isn't finished gets saved too, and the editor shows its errors
            flag("broken") -> if (byAction) say(session, message, NotificationType.WARNING)
            else -> say(session, message, NotificationType.WARNING, restart = true)
        }
    }

    private suspend fun say(session: XDebugSession, message: String, type: NotificationType, restart: Boolean = false) {
        val notification = NotificationGroupManager.getInstance().getNotificationGroup("Zyn Hot Reload")
            .createNotification(message.replace("&", "&amp;").replace("<", "&lt;").replace("\n", "<br>"), type)
        if (restart) {
            notification.addAction(NotificationAction.createSimpleExpiring("Restart") {
                session.executionEnvironment?.let { ExecutionUtil.restart(it) }
            })
        }
        withContext(Dispatchers.EDT) { notification.notify(project) }
    }
}

/** Reloads when .zyn files change: saved in the editor, or changed by something else, like a git checkout. */
class ZynSaveListener : BulkFileListener {
    override fun after(events: List<VFileEvent>) {
        if (events.none { it is VFileContentChangeEvent && isZyn(it.file) } || !ZynSettings.getInstance().state.hotReloadOnSave) return
        for (project in ProjectManager.getInstance().openProjects) {
            if (!project.isDisposed && zynSessions(project).isNotEmpty()) project.service<ZynHotReload>().reloadSoon(false)
        }
    }
}

/** "Reload Changed Zyn Code", in the debugger's toolbar and Run → Debugging Actions: saves the files, and reloads. */
class ZynHotReloadAction : DumbAwareAction("Reload Changed Zyn Code", "Save the files, and put their new code into the running program", AllIcons.Actions.RestartFrame) {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        e.presentation.isEnabledAndVisible = project != null && zynSessions(project).isNotEmpty()
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        FileDocumentManager.getInstance().saveAllDocuments()
        project.service<ZynHotReload>().reloadSoon(true)
    }
}
