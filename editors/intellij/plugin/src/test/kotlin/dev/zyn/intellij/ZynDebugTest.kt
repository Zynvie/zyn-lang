package dev.zyn.intellij

import com.intellij.execution.RunManager
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.fixtures.TempDirTestFixture
import com.intellij.testFramework.fixtures.impl.TempDirTestFixtureImpl
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.XDebuggerUtil
import com.intellij.xdebugger.breakpoints.XLineBreakpointType
import dev.zyn.intellij.debug.ZynLineBreakpointType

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
