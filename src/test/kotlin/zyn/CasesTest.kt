package zyn

import java.io.File
import kotlin.test.Test
import kotlin.test.fail

/**
 * The programs in tests/ (see tests/run.zyn, which runs them with the Zyn-written compiler): zyn's interpreter
 * must end as their .expected files say, and programs compiled to JVM bytecode with the same exit code and output.
 */

/** Code that uses what only zyn-compiler knows (catching<E> { }, Java arrays), which this compiler is too old to run or compare. */
internal fun onlyZynCompilerKnows(source: String) =
    Regex("""(?m)^[^/"\n]*(\bcatching<|\b(Array<|(Byte|Short|Int|Long|Float|Double|Char|Bool)Array\b)|\.toArray\(\))""").containsMatchIn(source)

class CasesTest {
    private val root = File(System.getProperty("user.dir"))
    private val work = File(root, "build/cases").also { it.deleteRecursively(); it.mkdirs() }

    private class Ran(val code: Int, val out: String, val err: String)

    private class Case(val path: String, val isFolder: Boolean) {
        val file get() = if (isFolder) "main.zyn" else path.substringAfterLast('/') + ".zyn"
    }

    private fun cases(): List<Case> = File(root, "tests").listFiles()!!.filter { it.isDirectory }.sortedBy { it.name }.flatMap { group ->
        group.listFiles()!!.sortedBy { it.name }.mapNotNull { f ->
            when {
                f.name.endsWith(".zyn") && onlyZynCompilerKnows(f.readText()) -> null
                f.name.endsWith(".zyn") -> Case("${group.name}/${f.name.removeSuffix(".zyn")}", false)
                f.isDirectory && !File("${f.path}.command").exists() && !File("${f.path}.sh").exists() && (File("${f.path}.expected").exists() || File("${f.path}.test.expected").exists()) -> Case("${group.name}/${f.name}", true)
                else -> null
            }
        }
    }

    /** Runs `zyn [command...] FILE ARGS` in a new folder with the case's files. */
    private fun run(case: Case, command: List<String>): Ran {
        val dir = File(work, case.path).also { it.deleteRecursively(); it.mkdirs() }
        val source = File(root, "tests/${case.path}")
        if (case.isFolder) source.copyRecursively(dir) else File(source.path + ".zyn").copyTo(File(dir, case.file))
        val args = File(source.path + ".args").takeIf { it.exists() }?.readLines()?.filter { it.isNotEmpty() } ?: emptyList()
        val input = File(source.path + ".input").takeIf { it.exists() }?.readBytes() ?: ByteArray(0)
        val out = java.io.ByteArrayOutputStream()
        val err = java.io.ByteArrayOutputStream()
        val (savedOut, savedErr, savedDir) = Triple(System.out, System.err, currentDir)
        System.setOut(java.io.PrintStream(out, true, Charsets.UTF_8))
        System.setErr(java.io.PrintStream(err, true, Charsets.UTF_8))
        zyn.runtime.Zyn.input = input.inputStream()
        currentDir = dir
        val code = try {
            runCli(command + listOf(File(dir, case.file).path) + args)
        } finally {
            System.setOut(savedOut)
            System.setErr(savedErr)
            zyn.runtime.Zyn.input = System.`in`
            currentDir = savedDir
        }
        return Ran(code, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    private fun check(backend: String?) {
        val failures = mutableListOf<String>()
        var runs = 0
        for (case in cases()) for (mode in listOf("run", "test")) {
            val expectedFile = File(root, "tests/${case.path}" + if (mode == "run") ".expected" else ".test.expected")
            if (!expectedFile.exists()) continue
            val expected = parse(expectedFile.readText())
            if (backend != null && expected.code == 65) continue
            runs++
            val actual = run(case, listOfNotNull(mode, backend))
            val name = "${case.path} ($mode${backend?.let { " $it" } ?: ""})"
            when {
                actual.code != expected.code -> failures += "$name: exit code ${actual.code}, expected ${expected.code}\n${actual.err}"
                withoutCode(actual.out, mode) != withoutCode(expected.out, mode) -> failures += "$name: the output differs\n--- expected\n${expected.out}--- got\n${actual.out}"
                backend == null && actual.err != expected.err -> failures += "$name: the error output differs\n--- expected\n${expected.err}--- got\n${actual.err}"
            }
        }
        if (failures.isNotEmpty()) fail("${failures.size} of $runs failed:\n\n" + failures.joinToString("\n\n"))
    }

    /** Test results show failures with the code where they happened, which compiled programs don't know. */
    private fun withoutCode(output: String, mode: String) =
        if (mode != "test") output else output.split("\n").filterNot { it.startsWith("      ") }.joinToString("\n")

    /** An .expected file: see tests/run.zyn. */
    private fun parse(text: String): Ran {
        val lines = text.split("\n")
        val stderrAt = lines.indexOf("stderr")
        fun block(part: List<String>): String {
            val kept = part.filter { it.startsWith("|") }.map { if (it == "|") "" else it.removePrefix("| ") }
            if (kept.isEmpty()) return ""
            return kept.joinToString("\n") + if ("\\ no newline at end" in part) "" else "\n"
        }
        return Ran(lines[0].removePrefix("exit ").toInt(), block(lines.subList(2, stderrAt)), block(lines.subList(stderrAt + 1, lines.size)))
    }

    @Test
    fun `zyn's interpreter runs the programs in tests as expected`() = check(null)

    @Test
    fun `programs compiled to JVM bytecode run as expected`() = check("--jvm")
}
