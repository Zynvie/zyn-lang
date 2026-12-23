package dev.zyn.intellij

import com.intellij.execution.RunManager
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.fixtures.TempDirTestFixture
import com.intellij.testFramework.fixtures.impl.TempDirTestFixtureImpl
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.XDebuggerUtil
import com.intellij.xdebugger.breakpoints.XLineBreakpointType
import dev.zyn.intellij.debug.ZynLineBreakpointType
import java.io.File

/**
 * Debugging through IntelliJ's DAP client and the real `zyn dap`: Debug on a run configuration stops at a breakpoint.
 * Needs a built zyn (the build passes its path in the zyn.command property); skipped without one.
 */
class ZynDebugTest : BasePlatformTestCase() {
    override fun createTempDirTestFixture(): TempDirTestFixture = TempDirTestFixtureImpl()

    fun testTheDebugPartIsLoaded() {
        val type = XDebuggerUtil.getInstance().findBreakpointType(ZynLineBreakpointType::class.java)
        assertNotNull("Zyn's line breakpoints aren't registered: the debug module didn't load", type)
        val file = myFixture.configureByText("app.zyn", "let x = 1\nprintln(x)\n").virtualFile
        assertTrue(type!!.canPutAt(file, 1, project))
    }

    /** Saving the file while the program runs puts its new code into it. */
    fun testSavingReloadsTheCode() {
        val zyn = System.getProperty("zyn.command") ?: return
        val settings = ZynSettings.getInstance().state
        settings.zynPath = zyn
        var session: XDebugSession? = null
        fun waitFor(what: String, isThere: () -> Boolean) {
            val deadline = System.currentTimeMillis() + 60_000
            while (!isThere()) {
                assertTrue("No $what in time", System.currentTimeMillis() < deadline)
                PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
                Thread.sleep(50)
            }
        }
        val notified = mutableListOf<String>()
        project.messageBus.connect(testRootDisposable).subscribe(Notifications.TOPIC, object : Notifications {
            override fun notify(notification: Notification) {
                if (notification.groupId == "Zyn Hot Reload") notified.add("${notification.content} ${notification.actions.map { it.templateText }}")
            }
        })
        try {
            val code = "import std.fs.writeFile\nimport std.time.{milliseconds, sleep}\n\nfn greet(n: Int): String = \"hello {n}\"\n\nfn main() {\n    for n in 1..2000 {\n        writeFile(\"out.txt\", greet(n))\n        sleep(50.milliseconds)\n    }\n}\n"
            val file = myFixture.configureByText("app.zyn", code).virtualFile
            val settingsOfRun = RunManager.getInstance(project).createConfiguration("app", ZynRunConfigurationType.instance().configurationFactories[0])
            val configuration = settingsOfRun.configuration as ZynRunConfiguration
            configuration.options.command = "run"
            configuration.options.file = file.path
            configuration.options.workingDirectory = file.parent.path
            ExecutionEnvironmentBuilder.create(DefaultDebugExecutor.getDebugExecutorInstance(), settingsOfRun).buildAndExecute()
            waitFor("debugging session") { XDebuggerManager.getInstance(project).debugSessions.firstOrNull()?.also { session = it } != null }
            fun output(): String = File(file.parent.path, "out.txt").let { if (it.exists()) it.readText() else "" }
            waitFor("output") { "hello" in output() }

            fun save(text: String) {
                com.intellij.openapi.application.runWriteAction {
                    val document = FileDocumentManager.getInstance().getDocument(file)!!
                    document.setText(text)
                    FileDocumentManager.getInstance().saveDocument(document)
                }
            }
            save(code.replace("hello", "goodbye"))
            waitFor("new code") { "goodbye" in output() }
            waitFor("notification") { notified.isNotEmpty() }
            assertEquals(listOf("Reloaded: greet() []"), notified)

            // The program can't go on with this one
            save(code.replace("greet(n: Int)", "greet(n: Int, times: Int = 1)"))
            waitFor("second notification") { notified.size == 2 }
            assertTrue(notified[1], notified[1].startsWith("Not reloaded: main() is running") && notified[1].endsWith("[Restart]"))
        } finally {
            session?.stop()
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            settings.zynPath = ""
        }
    }

    fun testDebugStopsAtABreakpoint() {
        val zyn = System.getProperty("zyn.command") ?: return
        val settings = ZynSettings.getInstance().state
        settings.zynPath = zyn
        var session: XDebugSession? = null
        try {
            val file = myFixture.configureByText("app.zyn", "var total = 0\nfor i in 1..3 {\n    total += i\n}\nprintln(total)\n").virtualFile
            @Suppress("UNCHECKED_CAST")
            val type = XDebuggerUtil.getInstance().findBreakpointType(ZynLineBreakpointType::class.java) as XLineBreakpointType<Nothing?>
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            com.intellij.openapi.application.runWriteAction {
                XDebuggerManager.getInstance(project).breakpointManager.addLineBreakpoint(type, file.url, 2, type.createBreakpointProperties(file, 2))
            }

            val settingsOfRun = RunManager.getInstance(project).createConfiguration("app", ZynRunConfigurationType.instance().configurationFactories[0])
            val configuration = settingsOfRun.configuration as ZynRunConfiguration
            configuration.options.command = "run"
            configuration.options.file = file.path
            configuration.options.workingDirectory = file.parent.path
            ExecutionEnvironmentBuilder.create(DefaultDebugExecutor.getDebugExecutorInstance(), settingsOfRun).buildAndExecute()

            val deadline = System.currentTimeMillis() + 90_000
            while (System.currentTimeMillis() < deadline) {
                session = XDebuggerManager.getInstance(project).currentSession
                if (session?.isSuspended == true && session.currentPosition != null) break
                PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
                Thread.sleep(100)
            }
            assertNotNull("No debugging session started", session)
            assertTrue("The program didn't stop", session!!.isSuspended)
            val position = session.currentPosition!!
            assertEquals("app.zyn", position.file.name)
            // Lines from 0: the breakpoint's line, `total += i`
            assertEquals(2, position.line)

            // Resumed, the program runs to its end, and the session ends with it
            session.resume()
            val ended = System.currentTimeMillis() + 60_000
            while (System.currentTimeMillis() < ended && !session.isStopped) {
                if (session.isSuspended) session.resume()
                PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
                Thread.sleep(100)
            }
            assertTrue("The session didn't end with the program", session.isStopped)
        } finally {
            session?.stop()
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            settings.zynPath = ""
        }
    }
}
