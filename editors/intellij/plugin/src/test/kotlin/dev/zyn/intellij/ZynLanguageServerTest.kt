package dev.zyn.intellij

import com.intellij.codeInsight.daemon.impl.HighlightInfo
import com.intellij.platform.lsp.api.LspServerManager
import com.intellij.platform.lsp.api.LspServerState
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.fixtures.TempDirTestFixture
import com.intellij.testFramework.fixtures.impl.TempDirTestFixtureImpl

/**
 * IntelliJ's LSP client talking to the real `zyn lsp`: an error the server reports shows up in the editor.
 * Needs a built zyn (the build passes its path in the zyn.command property); skipped without one.
 */
class ZynLanguageServerTest : BasePlatformTestCase() {
    // Real files on disk: language servers work with files, not IntelliJ's in-memory test files
    override fun createTempDirTestFixture(): TempDirTestFixture = TempDirTestFixtureImpl()

    fun testErrorsFromTheLanguageServerShowInTheEditor() {
        val zyn = System.getProperty("zyn.command") ?: return
        val settings = ZynSettings.getInstance().state
        settings.zynPath = zyn
        try {
            // Language servers work on the project's files: make the folder part of the project
            PsiTestUtil.addContentRoot(module, myFixture.tempDirFixture.getFile("")!!)
            myFixture.configureByText("app.zyn", "let count = 3\nprintln(cout)\n")
            // Test editors don't send IntelliJ's "file opened" event, so start the server the way it would
            @Suppress("DEPRECATION")
            val manager = LspServerManager.getInstance(project)
            @Suppress("DEPRECATION")
            manager.ensureServerStarted(ZynLspServerSupportProvider::class.java, ZynLspServerDescriptor(project))
            val started = System.currentTimeMillis() + 60_000
            while (System.currentTimeMillis() < started) {
                val state = manager.getServersForProvider(ZynLspServerSupportProvider::class.java).firstOrNull()?.state
                if (state != null && state != LspServerState.Initializing) break
                PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
                Thread.sleep(100)
            }
            val server = manager.getServersForProvider(ZynLspServerSupportProvider::class.java).single()
            assertEquals(LspServerState.Running, server.state)
            assertEquals("zyn", server.initializeResult?.serverInfo?.name)
            assertTrue(server.initializeResult!!.capabilities.hoverProvider.left)

            var infos = emptyList<HighlightInfo>()
            val deadline = System.currentTimeMillis() + 90_000
            while (System.currentTimeMillis() < deadline) {
                infos = myFixture.doHighlighting()
                if (infos.any { it.description?.contains("Unknown variable 'cout'") == true }) break
                PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
                Thread.sleep(250)
            }
            val error = infos.firstOrNull { it.description?.contains("Unknown variable 'cout'") == true }
            assertNotNull("No error from the language server. Highlights: ${infos.map { it.description }}", error)
            assertTrue(error!!.description.contains("Did you mean 'count'?"))
            // On the misspelled name
            assertEquals("cout", myFixture.editor.document.text.substring(error.startOffset, error.endOffset))
        } finally {
            settings.zynPath = ""
        }
    }
}
