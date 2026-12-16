package zyndocs

import zyn.Checker
import zyn.Lexer
import zyn.Mode
import zyn.ModuleLoader
import zyn.Parser
import zyn.Zyn
import zyn.ZynError
import zyn.formatError
import zyn.preludeProgram

/**
 * A ```zyn code block in a page, and what to do with it. The words after `zyn` say how it's used:
 *
 *   ```zyn                 run it; it must succeed without warnings, and its output is shown
 *   ```zyn error           it must fail (before or while running); the error is shown
 *   ```zyn warning         it runs, and shows its warnings as well as its output
 *   ```zyn test            run its test blocks, like `zyn test`
 *   ```zyn check           only type-check it (for programs that wait for input, or never end)
 *   ```zyn ignore          not run at all (for pieces of programs)
 *   ```zyn file=lib/x.zyn  a file the later examples of the page can import; shown with its name
 *   ```zyn build           a build.zyn: it must be a correct build file (its dependencies aren't fetched)
 *   ```zyn build-error     a build.zyn with a mistake: the error is shown
 *   args="Ada 36"          command-line arguments for the program
 *   input="Ada\n36"        what the program reads with readLine and readInput (\n for a line break)
 *   no-output              run it, but don't show the output
 */
class CodeBlock(val info: String, val code: String) {
    val words = info.trim().split(Regex("\\s+(?=(?:[^\"]*\"[^\"]*\")*[^\"]*$)")).filter { it.isNotEmpty() }
    val language = words.firstOrNull() ?: ""
    private val flags = words.drop(1).filter { '=' !in it }.toSet()
    private val options = words.drop(1).filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=').trim('"') }

    val mode: String = (flags - "no-output").firstOrNull() ?: if (options.containsKey("file")) "file" else "run"
    val file: String? = options["file"]
    val args: List<String> = options["args"]?.split(' ')?.filter { it.isNotEmpty() } ?: emptyList()
    val input: String = options["input"]?.replace("\\n", "\n") ?: ""
    val showOutput = "no-output" !in flags

    init {
        val unknown = flags - setOf("error", "warning", "test", "check", "ignore", "no-output", "build", "build-error") + (options.keys - setOf("file", "args", "input"))
        require(language != "zyn" || unknown.isEmpty()) { "Unknown code block option: ${unknown.joinToString()}" }
        require(mode != "file" || file != null)
    }
}

/** What running an example gave. */
class Outcome(val code: Int, val output: String, val errors: String)

/** Runs a page's examples in order; files declared with `file=` are importable by the ones after them. */
class ExampleRunner(private val page: String) {
    private val files = linkedMapOf<String, String>()

    /** Runs [block]. Returns the outcome to show, or throws a [DocsProblem] if the block doesn't do what it says. */
    fun run(block: CodeBlock, line: Int): Outcome? {
        if (block.language != "zyn") return null
        val where = "$page:$line"
        val code = block.code
        return when (block.mode) {
            "ignore" -> null
            "file" -> {
                files[block.file!!] = code
                null
            }
            "build", "build-error" -> {
                val error = try {
                    zyn.Project.read(java.io.File("my-app"), code)
                    null
                } catch (e: ZynError) {
                    formatError(e, mapOf(zyn.Project.BUILD_FILE to code), zyn.Project.BUILD_FILE)
                }
                when {
                    block.mode == "build" && error != null -> throw DocsProblem("$where: this build file has a mistake:\n$error")
                    block.mode == "build-error" && error == null -> throw DocsProblem("$where: this build file should have a mistake, but it's fine")
                }
                error?.let { Outcome(65, "", it + "\n") }
            }
            "check" -> {
                val errors = check(code)
                if (errors.isNotEmpty()) throw DocsProblem("$where: this example has errors:\n$errors")
                null
            }
            else -> {
                val o = execute(code, if (block.mode == "test") Mode.TEST else Mode.RUN, block.args, block.input)
                when (block.mode) {
                    "error" -> if (o.code != 65 && o.code != 70) throw DocsProblem("$where: this example should fail, but it ended with exit code ${o.code}:\n${o.output}${o.errors}")
                    "test" -> if (o.code != 0 && o.code != 1) throw DocsProblem("$where: the tests couldn't run (exit code ${o.code}):\n${o.output}${o.errors}")
                    "warning" -> if (o.code != 0 || !o.errors.contains("Warning:")) throw DocsProblem("$where: this example should run with a warning:\n${o.output}${o.errors}")
                    else -> if (o.code != 0 || o.errors.isNotBlank()) throw DocsProblem("$where: this example failed (exit code ${o.code}):\n${o.output}${o.errors}")
                }
                o
            }
        }
    }

    private fun loader() = ModuleLoader(null, virtualFiles = files)

    fun execute(code: String, mode: Mode, args: List<String>, input: String = ""): Outcome {
        val out = StringBuilder()
        val err = StringBuilder()
        zyn.runtime.Zyn.input = input.byteInputStream(Charsets.UTF_8)
        val exit = try {
            Zyn.run(code, "main.zyn", { out.append(it) }, { err.append(it).append('\n') }, mode, loader(), args)
        } finally {
            zyn.runtime.Zyn.input = System.`in`
        }
        return Outcome(exit, out.toString(), err.toString().trimEnd() + if (err.isNotBlank()) "\n" else "")
    }

    /** Type errors in [code], formatted; empty if there are none. */
    private fun check(code: String): String {
        val loader = loader()
        return try {
            val program = Parser(Lexer(code, file = "main.zyn").tokenize()).parseProgram()
            Checker(loader).check(program, preludeProgram()).joinToString("\n\n") { formatError(it, mapOf("main.zyn" to code) + loader.sources, "main.zyn") }
        } catch (e: ZynError) {
            formatError(e, mapOf("main.zyn" to code) + loader.sources, "main.zyn")
        }
    }
}

class DocsProblem(message: String) : Exception(message)
