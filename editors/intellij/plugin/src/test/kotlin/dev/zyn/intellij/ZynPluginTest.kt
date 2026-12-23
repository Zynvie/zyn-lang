package dev.zyn.intellij

import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.platform.lsp.api.customization.LspOnTypeFormattingDisabled
import com.intellij.platform.lsp.api.customization.LspOnTypeFormattingSupport
import com.intellij.psi.TokenType
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** Runs in a headless IntelliJ. */
class ZynPluginTest : BasePlatformTestCase() {
    private fun tokens(text: String): List<Pair<String, String>> {
        val lexer = ZynLexer()
        lexer.start(text, 0, text.length, 0)
        val out = mutableListOf<Pair<String, String>>()
        var covered = 0
        while (lexer.tokenType != null) {
            assertEquals("tokens must cover the text with no gaps", covered, lexer.tokenStart)
            covered = lexer.tokenEnd
            if (lexer.tokenType != TokenType.WHITE_SPACE) out += text.substring(lexer.tokenStart, lexer.tokenEnd) to lexer.tokenType.toString()
            lexer.advance()
        }
        assertEquals(text.length, covered)
        return out
    }

    fun testZynFilesAreZyn() {
        myFixture.configureByText("app.zyn", "let x = 1")
        assertEquals(ZynFileType, myFixture.file.fileType)
        assertTrue(myFixture.file is ZynFile)
    }

    fun testLexer() {
        assertEquals(
            listOf(
                "@Deprecated" to "ANNOTATION", "fn" to "KEYWORD", "greet" to "IDENTIFIER", "(" to "(", "u" to "IDENTIFIER",
                ":" to "OPERATOR", "User" to "TYPE_NAME", ")" to ")", "=" to "OPERATOR",
                "\"" to "STRING", "Hi, " to "STRING", "{" to "INTERPOLATION", "u" to "IDENTIFIER", "." to ".",
                "name" to "IDENTIFIER", "}" to "INTERPOLATION", "\\n" to "ESCAPE", "\\q" to "BAD_ESCAPE", "\"" to "STRING",
                "/* a /* nested */ comment */" to "BLOCK_COMMENT", "|>" to "OPERATOR", "1_000" to "NUMBER", "2.5" to "NUMBER",
                "0" to "NUMBER", "..<" to "OPERATOR", "9" to "NUMBER", "// done" to "LINE_COMMENT",
            ),
            tokens("@Deprecated fn greet(u: User) = \"Hi, {u.name}\\n\\q\" /* a /* nested */ comment */ |> 1_000 2.5 0..<9 // done"),
        )
    }

    fun testBracesInsideInterpolation() {
        // A lambda's braces inside "{...}" are code; the string continues after the closing }
        val t = tokens("\"a {xs.map { it * 2 }} b\"")
        assertEquals(listOf("{" to "INTERPOLATION", "{" to "{", "}" to "}", "}" to "INTERPOLATION", " b" to "STRING"),
            t.filter { it.first in setOf("{", "}", " b") })
    }

    fun testInitIsAKeywordOnlyBeforeABrace() {
        assertEquals("KEYWORD", tokens("init {").first().second)
        assertEquals("IDENTIFIER", tokens("let init = 1")[1].second)
    }

    fun testBitWordsAreKeywordsOnlyBetweenOperands() {
        val t = tokens("let and = x and 0xFF shl 2")
        assertEquals("IDENTIFIER", t[1].second)
        assertEquals(listOf("and" to "KEYWORD", "0xFF" to "NUMBER", "shl" to "KEYWORD"), t.drop(4).filter { it.second != "OPERATOR" }.take(3))
    }

    fun testCommentToggling() {
        myFixture.configureByText("app.zyn", "let x = 1<caret>\n")
        myFixture.performEditorAction(IdeActions.ACTION_COMMENT_LINE)
        myFixture.checkResult("//let x = 1\n")
    }

    fun testHighlightingColors() {
        val h = ZynSyntaxHighlighter()
        assertEquals(ZynColors.KEYWORD, h.getTokenHighlights(ZynTokens.KEYWORD).single())
        assertEquals(ZynColors.INTERPOLATION, h.getTokenHighlights(ZynTokens.INTERPOLATION).single())
    }

    fun testLanguageServerCommand() {
        val settings = ZynSettings.getInstance().state
        settings.zynPath = "/opt/zyn/bin/zyn"
        settings.classpath = "libs/*"
        try {
            val descriptor = ZynLspClientDescriptor(project)
            assertEquals("/opt/zyn/bin/zyn lsp", descriptor.createCommandLine().commandLineString)
            assertEquals(mapOf("classpath" to "libs/*"), descriptor.createInitializationOptions())
        } finally {
            settings.zynPath = ""
            settings.classpath = ""
        }
    }

    fun testFormattingAsYouTypeIsOffUnlessTurnedOn() {
        val settings = ZynSettings.getInstance().state
        val customization = ZynLspClientDescriptor(project).lspCustomization
        assertFalse(settings.formatOnType)
        assertSame(LspOnTypeFormattingDisabled, customization.onTypeFormattingCustomizer)
        settings.formatOnType = true
        try {
            assertTrue(customization.onTypeFormattingCustomizer is LspOnTypeFormattingSupport)
        } finally {
            settings.formatOnType = false
        }
    }

    fun testTabPutsInFourSpaces() {
        myFixture.configureByText("app.zyn", "fn f() {\n<caret>\n}\n")
        myFixture.performEditorAction(IdeActions.ACTION_EDITOR_TAB)
        myFixture.checkResult("fn f() {\n    <caret>\n}\n")
    }

    fun testBackspaceTakesOutOneIndentation() {
        myFixture.configureByText("app.zyn", "fn f() {\n        <caret>x\n}\n")
        myFixture.performEditorAction(IdeActions.ACTION_EDITOR_BACKSPACE)
        myFixture.checkResult("fn f() {\n    <caret>x\n}\n")
        myFixture.configureByText("app.zyn", "      <caret>\n")
        myFixture.performEditorAction(IdeActions.ACTION_EDITOR_BACKSPACE)
        myFixture.checkResult("    <caret>\n")
        myFixture.configureByText("app.zyn", "let x = 1<caret>\n")
        myFixture.performEditorAction(IdeActions.ACTION_EDITOR_BACKSPACE)
        myFixture.checkResult("let x = <caret>\n")
    }

    fun testEnterBetweenBracketsIndents() {
        myFixture.configureByText("app.zyn", "fn f() {<caret>}\n")
        myFixture.type("\n")
        myFixture.checkResult("fn f() {\n    <caret>\n}\n")
        myFixture.configureByText("app.zyn", "    println(<caret>)\n")
        myFixture.type("\n")
        myFixture.checkResult("    println(\n        <caret>\n    )\n")
        myFixture.configureByText("app.zyn", "let xs = [<caret>\n")
        myFixture.type("\n")
        myFixture.checkResult("let xs = [\n    <caret>\n")
    }

    fun testEnterKeepsTheIndentation() {
        myFixture.configureByText("app.zyn", "fn f() {\n    let x = 1<caret>\n}\n")
        myFixture.type("\n")
        myFixture.checkResult("fn f() {\n    let x = 1\n    <caret>\n}\n")
    }

    fun testClosingBracketGoesBackToItsOpening() {
        myFixture.configureByText("app.zyn", "fn f() {\n    let x = 1\n    <caret>\n")
        myFixture.type("}")
        myFixture.checkResult("fn f() {\n    let x = 1\n}<caret>\n")
    }

    fun testRunConfigurationsMakeZynCommandLines() {
        fun args(command: String, file: String = "", test: String = "", options: String = "", program: String = ""): List<String> {
            val o = ZynRunOptions()
            o.command = command
            o.file = file
            o.test = test
            o.commandArguments = options
            o.programArguments = program
            return zynArguments(o)
        }
        assertEquals(listOf("run", "--jvm", "app.zyn", "a", "b c"), args("run", "app.zyn", options = "--jvm", program = "a \"b c\""))
        assertEquals(listOf("test", "--only", "adds", "app.zyn"), args("test", "app.zyn", test = "adds"))
        assertEquals(listOf("test", "app.zyn"), args("test", "app.zyn", test = "*"))
        // Older configurations: command run with a test's name
        assertEquals(listOf("test", "--only", "adds", "app.zyn"), args("run", "app.zyn", test = "adds"))
        assertEquals(listOf("build", "--native", "-o", "app"), args("build", options = "--native -o app"))
        assertEquals(listOf("profile", "--native", "app.zyn", "a"), args("profile", "app.zyn", options = "--native", program = "a"))
        assertEquals(listOf("deps", "--outdated"), args("deps", "app.zyn", options = "--outdated"))
        assertEquals(listOf("task", "generate"), args("task", options = "generate"))
        assertEquals(listOf("run"), args(""))
    }

}
