package zyn

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * The compiler written in Zyn (compiler/) must work exactly like this one: the same tokens, and the same errors.
 * It's built as a native executable (so these tests need Zig), then run on every Zyn file in the repository,
 * every example in the docs, the prelude and the cases below, and its output is compared with this compiler's.
 */
class SelfHostTest {
    companion object {
        private val root = File(".").canonicalFile
        private val work by lazy { kotlin.io.path.createTempDirectory("zyn-selfhost").toFile() }

        /** The Zyn-written compiler, built once for all tests. */
        private val compiler: File by lazy {
            val saved = currentDir
            currentDir = File(root, "compiler")
            val code = try { runCli(listOf("build", "--native")) } finally { currentDir = saved }
            assertEquals(0, code, "The Zyn-written compiler didn't build")
            File(root, "compiler/build/" + if (File.separatorChar == '\\') "zyn-compiler.exe" else "zyn-compiler")
        }

        /** Zyn files to compare on: (name, source). */
        val corpus: List<Pair<String, String>> by lazy {
            val files = root.walkTopDown()
                .onEnter { it == root || !(it.name.startsWith(".") || it.name == "build" || it.name == "node_modules") }
                .filter { it.isFile && it.extension == "zyn" }
                .map { it.relativeTo(root).path to it.readText() }
                .sortedBy { it.first }
                .toList()
            val docs = File(root, "docs").listFiles { f -> f.extension == "md" }!!.sortedBy { it.name }.flatMap { md ->
                Regex("```zyn[^\\n]*\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(md.readText())
                    .mapIndexed { i, m -> "docs/${md.nameWithoutExtension}-${i + 1}.zyn" to m.groupValues[1] }.toList()
            }
            files + docs + listOf("prelude.zyn" to PRELUDE)
        }
    }

    private fun hasZig() = NativeBuild.findZig() != null

    /** Runs the Zyn-written compiler: (exit code, stdout, stderr). */
    private fun runCompiler(vararg args: String): Triple<Int, String, String> {
        val process = ProcessBuilder(compiler.path, *args).start()
        val out = process.inputStream.bufferedReader(Charsets.UTF_8)
        val err = process.errorStream.bufferedReader(Charsets.UTF_8)
        val errText = StringBuilder()
        val errThread = Thread { errText.append(err.readText()) }.also { it.start() }
        val outText = out.readText()
        errThread.join()
        if (!process.waitFor(60, TimeUnit.SECONDS)) fail("The compiler didn't finish: ${args.toList()}")
        return Triple(process.exitValue(), outText, errText.toString())
    }

    /** The source's tokens, written as the Zyn-written compiler's `tokens` command writes them. */
    private fun dumpTokens(source: String, file: String): String = buildString {
        for (t in Lexer(source, file = file).tokenize()) {
            append("${t.pos.line}:${t.pos.col} ${t.type} ${quote(t.text)}")
            when (t.type) {
                TokenType.INT -> append(" ${t.literal}")
                TokenType.CHAR -> append(" ${(t.literal as Char).code}")
                TokenType.STRING -> {
                    @Suppress("UNCHECKED_CAST")
                    val parts = t.literal as List<StringPart>
                    append(" ")
                    append(parts.joinToString(" ") {
                        when (it) {
                            is TextPart -> "T" + quote(it.text)
                            is CodePart -> "C${it.pos.line}:${it.pos.col}" + quote(it.source)
                        }
                    })
                }
                else -> {}
            }
            append("\n")
        }
    }

    private fun quote(text: String): String = buildString {
        append('"')
        for (c in text) {
            when {
                c == '\\' -> append("\\\\")
                c == '"' -> append("\\\"")
                c == '\n' -> append("\\n")
                c == '\r' -> append("\\r")
                c == '\t' -> append("\\t")
                c.code < 32 -> append("\\x${c.code}")
                else -> append(c)
            }
        }
        append('"')
    }

    /** What this compiler's lexer gives for a file: (exit code, output, error output) as the CLI would. */
    private fun expectedTokens(source: String, path: String): Triple<Int, String, String> = try {
        Triple(0, dumpTokens(source, path), "")
    } catch (e: ZynError) {
        Triple(65, "", formatError(e, source, path) + "\n")
    }

    /** Writes each (name, source) to a file and compares what both compilers make of it with [command]. */
    private fun compare(command: String, cases: List<Pair<String, String>>, expected: (String, String) -> Triple<Int, String, String>) {
        assumeTrue(hasZig(), "Zig is not installed")
        val failures = mutableListOf<String>()
        for ((name, source) in cases) {
            val file = File(work, name).also { it.parentFile.mkdirs(); it.writeText(source) }
            val want = expected(source, file.path)
            val got = runCompiler(command, file.path)
            if (want != got) {
                val (wantLines, gotLines) = (want.second + want.third).lines() to (got.second + got.third).lines()
                val at = wantLines.indices.firstOrNull { wantLines[it] != gotLines.getOrNull(it) } ?: wantLines.size
                failures += "$name (exit ${want.first} expected, ${got.first} got), first difference at line ${at + 1}:\n" +
                    "  expected: ${wantLines.getOrNull(at)}\n  got:      ${gotLines.getOrNull(at)}"
            }
        }
        if (failures.isNotEmpty()) fail("${failures.size} of ${cases.size} files differ:\n\n" + failures.take(10).joinToString("\n\n"))
    }

    @Test
    fun `the same tokens for every Zyn file`() {
        compare("tokens", corpus, ::expectedTokens)
    }

    @Test
    fun `the same tokens and lexer errors for tricky cases`() {
        val cases = listOf(
            "1_000 2.5 3.0_1 1.x 9223372036854775807",
            "9223372036854775808",
            "'a' '\\n' '\\'' '\\\\' 'é' '✓'",
            "''",
            "'ab'",
            "'\\q'",
            "\"a{b}c{d.e(\"x{y}\")}f\" \"\\{not}\" \"tab\\there\"",
            "\"{}\"",
            "\"unterminated",
            "\"line\nbreak\"",
            "\"{unclosed\"",
            "\"\"\"\n    first\n      second {x}\n    third\n    \"\"\"",
            "\"\"\"\n\tTab\n\t\tdeeper\n\"\"\"",
            "\"\"\"no end",
            "a & b",
            "a | b",
            "a # b",
            "/* outer /* inner */ still */ x",
            "/* never ends",
            "f(a,\n  b)\nlet x = [1,\n2]\nfoo {\n  bar\n}",
            "let x = 1 +\n  2\nlet y = list\n  .map { it }\n  ?.size ?? 0\nlet z = a\n  || b\n  && c\n  |> d",
            "x\n..y",
            "match x {\n  1..<3 -> a\n  _ -> b\n}",
            "a += 1; b -= 2\nc *= 3 /= 4 %= 5\nd == e != f <= g >= h < i > j\n!k @l ?m",
            "ünïcödé = ğüşçöı\n",
            "\"emoji 😀 {x} ok\" y",
            "x\r\ny\r\n",
            "\"\\x\"",
            "\"a\\",
            "\"{\"nested\n\"}\"",
            "",
            "\n\n// only a comment",
            "\"a{f(\n  1)} b\" c",
            "\"\"\"\n  x {g(\n    2,\n  3)} y\n  \"\"\" z",
        )
        compare("tokens", cases.mapIndexed { i, s -> "case-${i + 1}.zyn" to s }, ::expectedTokens)
    }
}
