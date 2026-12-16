package zyn

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertContains
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The compiler written in Zyn (compiler/) must work exactly like this one: the same tokens, and the same errors.
 * It's built as a native executable (so these tests need Zig), then run on every Zyn file in the repository,
 * every example in the docs, the prelude, the programs in the other tests and the cases below, and its output is
 * compared with this compiler's.
 */
class SelfHostTest {
    companion object {
        private val root = File(".").canonicalFile
        private val work by lazy {
            kotlin.io.path.createTempDirectory("zyn-selfhost").toFile().also { dir ->
                Runtime.getRuntime().addShutdownHook(Thread { dir.deleteRecursively() })
            }
        }

        /** The Zyn-written compiler, built once for all tests. */
        private val compiler: File by lazy {
            val saved = currentDir
            currentDir = File(root, "compiler")
            // Built by this compiler's code generator (stage 1), not by an earlier build of itself
            System.setProperty("zyn.nativeCodegen", "kotlin")
            val code = try { runCli(listOf("build", "--native")) } finally {
                currentDir = saved
                System.clearProperty("zyn.nativeCodegen")
            }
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

        /**
         * The programs in this compiler's tests, many of them with mistakes on purpose: each string literal that is
         * the first argument of a call, like run("...") or typeError("""..."""), in src/test/kotlin.
         */
        val testPrograms: List<Pair<String, String>> by lazy {
            val literal = Regex("""\(\s*(\"\"\"(.*?)\"\"\"|"((?:\\.|[^"\\\n])*)")""", RegexOption.DOT_MATCHES_ALL)
            val seen = HashSet<String>()
            File(root, "src/test/kotlin/zyn").listFiles { f -> f.name.endsWith("Test.kt") && f.name != "SelfHostTest.kt" }!!
                .sortedBy { it.name }.flatMap { file ->
                    literal.findAll(file.readText()).mapNotNull { m ->
                        val raw = m.groups[2]?.value
                        val text = raw?.trimIndent() ?: unescapeKotlin(m.groupValues[3])
                        text?.takeIf { '$' !in it && it.isNotBlank() && seen.add(it) }
                    }.mapIndexed { i, text -> "tests/${file.nameWithoutExtension}-${i + 1}.zyn" to text }.toList()
                }
        }

        /** The value of a Kotlin string literal's text, or null if it has escapes this doesn't know. */
        private fun unescapeKotlin(text: String): String? {
            val sb = StringBuilder()
            var i = 0
            while (i < text.length) {
                val c = text[i++]
                if (c != '\\') { sb.append(c); continue }
                if (i >= text.length) return null
                when (text[i++]) {
                    'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r')
                    '"' -> sb.append('"'); '\\' -> sb.append('\\'); '\'' -> sb.append('\''); '$' -> sb.append('$')
                    else -> return null
                }
            }
            return sb.toString()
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

    private fun quote(text: String) = TreeDump.quote(text)

    /** What this compiler's lexer gives for a file: (exit code, output, error output) as the CLI would. */
    private fun expectedTokens(source: String, path: String): Triple<Int, String, String> = try {
        Triple(0, dumpTokens(source, path), "")
    } catch (e: ZynError) {
        Triple(65, "", formatError(e, source, path) + "\n")
    }

    /** What this compiler's parser gives for a file: (exit code, tree, error output) as the CLI would. */
    private fun expectedTree(source: String, path: String): Triple<Int, String, String> = try {
        Triple(0, TreeDump().program(Parser(Lexer(source, file = path).tokenize()).parseProgram()), "")
    } catch (e: ZynError) {
        Triple(65, "", formatError(e, source, path) + "\n")
    }

    /** What this compiler's tolerant parser gives for a file, as `zyn-compiler tolerant` prints it. */
    private fun expectedTolerant(source: String, path: String): Triple<Int, String, String> {
        val lexer = Lexer(source, file = path, tolerant = true)
        val parser = Parser(lexer.tokenize(), tolerant = true)
        val tree = TreeDump().program(parser.parseProgram())
        val errors = (lexer.errors + parser.errors).joinToString("") { "${it.pos!!.line}:${it.pos!!.col} ${it.kind}: ${it.message}\n" }
        return Triple(0, tree + "errors:\n" + errors, "")
    }

    /** Writes each (name, source) to a file and compares what both compilers make of it with [command]. */
    private fun compare(command: String, cases: List<Pair<String, String>>, expected: (String, String) -> Triple<Int, String, String>?) {
        assumeTrue(hasZig(), "Zig is not installed")
        val failures = mutableListOf<String>()
        for ((name, source) in cases) {
            val file = File(work, name).also { it.parentFile.mkdirs(); it.writeText(source) }
            val want = expected(source, file.path) ?: continue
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

    /** Code as it is while being typed: every test program cut off in a few ways, and broken snippets. */
    private val unfinished: List<Pair<String, String>> by lazy {
        // Every test program, and the same cut off in the middle: at half its lines, and partway into a line
        val cut = testPrograms.flatMap { (name, source) ->
            val lines = source.lines()
            listOf(
                name.replace(".zyn", "-half.zyn") to lines.take(lines.size / 2).joinToString("\n"),
                name.replace(".zyn", "-cut.zyn") to source.take(source.length * 2 / 3),
                name.replace(".zyn", "-gap.zyn") to lines.filterIndexed { i, _ -> i % 7 != 3 }.joinToString("\n"),
            )
        }
        val broken = listOf(
            "data User(name: String, age: Int)\nfn greet(u: User): String {\n    let a = u.\n    if u.age > 3\n    foo(u.name,\n    let ok = u.name.length\n    println(&)\n    return \"hi\"\n}\nlet x =\nfn after(): Int = 4\n",
            "let a = \"never closed\nlet b = 'x\nlet c = \"a {b.} c\"\nlet d = \"{}\"\nlet e = \"{x\n",
            "fn f() {\n    let x = [1, 2\n    let y = (3 +\n    g(x, y = 2, 3)\n}\n",
            "import a.b\nlet x = 1\nimport c.d\nfn g() { import e }\nbreak\nreturn 1\nclass C {\n    fn m() {\n",
            "let m = [1: 2, 3\nlet n = list[0\nmatch x {\n    1 -> \n    _ ->\n}\nwhile true\nfor i in\n",
            "fn f(a: Int, b: ) = a\nlet f2 = { x -> x + }\nx.?y\n@ann\nlet z = 1 ?? \n|| 2\n",
            "/* never closed\nlet x = 1",
            "let x = 1 & 2\nlet y = 2 | 3\nlet c = ''\nlet n = 99999999999999999999\nlet q = $\n",
        ).mapIndexed { i, s -> "broken$i.zyn" to s }
        cut + broken
    }

    @Test
    fun `the same trees and syntax errors as editors parse, for finished and unfinished code`() {
        compare("tolerant", corpus + unfinished, ::expectedTolerant)
    }

    /**
     * What this compiler's language server finds in a file, as `zyn-compiler analyze` prints it: every problem, then
     * the checker's tables for editors (outside the prelude). Null if it uses Java.
     */
    private fun expectedAnalysis(source: String, path: String): Triple<Int, String, String>? {
        val file = File(path)
        val loader = ModuleLoader(file.parentFile, tolerant = true)
        val diagnostics = mutableListOf<ZynError>()
        var checker: Checker? = null
        try {
            val lexer = Lexer(source, file = file.name, tolerant = true)
            val parser = Parser(lexer.tokenize(), tolerant = true)
            val program = parser.parseProgram()
            diagnostics += lexer.errors + parser.errors
            val c = Checker(loader)
            diagnostics += c.check(program, preludeProgram())
            if (c.usesJava) return null
            diagnostics += c.warnings
            diagnostics += loader.syntaxErrors
            checker = c
        } catch (e: ZynError) {
            diagnostics += e
        }
        val out = StringBuilder("diagnostics:\n")
        for (d in diagnostics.distinctBy { Triple(it.pos, it.message, it.kind) }) out.append("${place(d.pos!!)} ${d.kind}: ${d.message}\n")
        val c = checker ?: return Triple(0, out.toString(), "")
        fun section(name: String, lines: List<Pair<Pos, String>>) {
            out.append("$name:\n")
            lines.filter { it.first.file != PRELUDE_FILE }.map { "${place(it.first)} ${it.second}" }.distinct().sorted().forEach { out.append(it + "\n") }
        }
        fun posOf(node: Any): Pos = when (node) {
            is Expr -> node.pos
            is TypeRef -> node.pos
            is Pattern -> node.pos
            else -> error("A definition for a ${node::class.simpleName}")
        }
        section("definitions", c.definitions.map { (k, v) -> posOf(k) to "-> ${place(v)}" })
        section("params", c.paramTypes.map { (k, v) -> k.pos to show(v) })
        section("for", c.forTypes.map { (k, v) -> k.pos to v.joinToString(", ") { show(it) } })
        section("missing cases", c.missingCases.map { (k, v) -> k to v.joinToString(", ") })
        section("missing members", c.missingMembers.map { (k, v) -> k to v.joinToString(" | ") })
        return Triple(0, out.toString(), "")
    }

    private fun place(p: Pos) = "${p.file}:${p.line}:${p.col}"

    @Test
    fun `the same problems and definitions as editors find, for finished and unfinished code`() {
        compare("analyze", corpus + testPrograms + unfinished, ::expectedAnalysis)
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

    @Test
    fun `the same syntax tree for every Zyn file`() {
        compare("ast", corpus, ::expectedTree)
    }

    @Test
    fun `the same syntax trees and syntax errors for tricky cases`() {
        val cases = listOf(
            "fn String.shout(): String = uppercase() + \"!\"\nfn List<T>.second<T>(): T = this[1]\nfn (Int) -> Int.x() {}",
            "fn f<T, T>() {}",
            "let a = b < c\nlet d = listOf<Int>(1)\nlet e = f < g > (h)\nlet m = mutableMapOf<String, List<Int?>>()",
            "let f = { x: Int, y -> x + y }\nlet g = { it * 2 }\nlet h = { -> 1 }\nlet i = { a: (Int) -> Int -> a(1) }",
            "items.map { it }.filter { x -> x > 1 }\nfoo(1, b = 2) { 3 }\nx |> f |> g(1) |> h { it }",
            "if a { 1 } else if b { 2 }\nelse { 3 }\nwhile list.any({ it > 3 }) { break }",
            "for k, v in m { continue }\nfor x in 0..<10 { }\nlet r = 1..10",
            "match x {\n  0 -> \"zero\"\n  -1 -> \"minus\"\n  1..<5 -> \"few\"\n  'a'..'z' -> \"letter\"\n  Circle(r) if r > 1.5 -> big\n  Shape.Rect(_, h) -> h\n  Color.Red -> red\n  null -> n\n  name -> name\n}",
            "match {\n  x > 0 -> 1, _ -> 2\n}",
            "data User(name: String, age: Int = 0)\ndata Box<T>(value: T)\nenum Shape { Circle(r: Float), Empty }\nenum Opt<T> {\n  Some(v: T)\n  None\n}",
            "open class Animal(let name: String, var age: Int, plain: Int) : Base(name, x = 1), Speaker {\n  let a = 1\n  var b: Int? = null\n  init { println(a) }\n  open fn speak(): String = \"...\"\n  override fn toString(): String { return name }\n}",
            "interface Speaker {\n  fn speak(): String\n  fn loud(): String = speak().uppercase()\n}",
            "@EventHandler\nfn onJoin(e: Event) {}\n@Deprecated(since = \"2\", \"x\") @A.B\nclass C",
            "import a.b.c\nimport geometry.{Point, distance,}\nlet x = 1",
            "let x = 1\nimport late",
            "test \"adds\" { assertEq(1 + 1, 2) }",
            "let s = \"a {b + \"c{d}\"} e\" + \"\"\"\n  multi {x}\n  \"\"\"",
            "x = 1\nx.y += 2\nitems[0] -= 3\na?.b = 4",
            "f(x) = 3",
            "let t = try parse(s)\nlet u = -x + !y * z % w\nlet v = a ?? b ?? c\nlet w = q is Shape.Circle\nlet z = r is List<Int>?",
            "let m = [\"a\": 1, \"b\": 2,]\nlet e = [:]\nlet l = [1, 2,]\nlet n = []",
            "fn f() {\n  return\n}\nfn g(): Int = super.x()",
            "return 1",
            "break",
            "let f = { return 1 }",
            "{ a }",
            "fn f(a: Int, a: Int) {}",
            "data X(a: Int) { }",
            "data class Y(a: Int)",
            "enum E { }",
            "enum E { A, A }",
            "class C(let a: Int, let a: Int)",
            "interface I(x: Int)",
            "interface I { let x = 1 }",
            "class C { open let x = 1 }",
            "class C { fn String.ext() {} }",
            "class C { 42 }",
            "fn f() { data D(x: Int) }",
            "let x",
            "let = 1",
            "fn f(x) {}",
            "fn f()",
            "foo(a = 1, 2)",
            "foo(a = 1, a = 2)",
            "let x = (1 + 2",
            "let x = [1, 2",
            "match x { else -> 1 }",
            "match x { }",
            "match x { 1 -> let y = 2 }",
            "match x { -\"a\" -> 1 }",
            "match x { \"{y}\" -> 1 }",
            "test \"{x}\" { }",
            "let x = super",
            "@A let x = 1\n@B while true { }",
            "open fn f() {}",
            "x?.y = 1",
            "1 + 2 3",
            "}",
            "fn f() = 1 + 2\nfn g(): Unit {\n  if x { y } else { z }\n}",
            "let x = \"{1 2}\"",
            "let x = \"{ }\"",
            "let x = if a\n{ 1 }",
        )
        compare("ast", cases.mapIndexed { i, s -> "parse-${i + 1}.zyn" to s }, ::expectedTree)
    }

    // ---- The type checker ----

    /** What this compiler's checker gives for a file: (exit code, "", error output) as `zyn run` shows it; null if it uses Java. */
    private fun expectedCheck(source: String, path: String): Triple<Int, String, String>? {
        val file = File(path)
        val loader = ModuleLoader(file.parentFile)
        val sources = { mapOf(path to source) + loader.sources }
        return try {
            val program = Parser(Lexer(source, file = path).tokenize()).parseProgram()
            val checker = Checker(loader)
            val errors = checker.check(program, preludeProgram())
            if (checker.usesJava) return null
            val err = StringBuilder()
            if (errors.isEmpty() && checker.warnings.isNotEmpty()) {
                val sorted = checker.warnings.distinctBy { it.pos to it.message }
                    .sortedWith(compareBy({ it.pos?.file }, { it.pos?.line }, { it.pos?.col }))
                err.append(sorted.joinToString("\n\n") { formatError(it, sources(), path) } + "\n\n")
            }
            if (errors.isNotEmpty()) {
                err.append(errors.take(10).joinToString("\n\n") { formatError(it, sources(), path) } + "\n")
                if (errors.size > 10) err.append("\n... and ${errors.size - 10} more errors\n")
            }
            Triple(if (errors.isEmpty()) 0 else 65, "", err.toString())
        } catch (e: ZynError) {
            Triple(65, "", formatError(e, sources(), path) + "\n")
        }
    }

    @Test
    fun `the same type errors and warnings for every Zyn file`() {
        compare("check", corpus, ::expectedCheck)
    }

    @Test
    fun `the same type errors and warnings for the programs in the tests`() {
        compare("check", testPrograms, ::expectedCheck)
    }

    // ---- The C generator ----

    /** Programs this compiler made C for, and programs it crashed on (nothing to compare with). */
    private var compiledToC = 0
    private val crashes = mutableListOf<String>()

    /**
     * What `c` should print for a file: the C this compiler makes for it, or the error it stops with, and its warnings
     * or type errors as `check` shows them. Null if it uses Java, or this compiler crashes on it.
     */
    private fun expectedC(source: String, path: String, testMode: Boolean): Triple<Int, String, String>? {
        val checked = expectedCheck(source, path) ?: return null
        if (checked.first != 0) return checked
        val loader = ModuleLoader(File(path).parentFile)
        val sources = { mapOf(path to source) + loader.sources }
        return try {
            val (c, _) = compileToC(source, path, loader, testMode)
            Triple(0, c!!, checked.third).also { compiledToC++ }
        } catch (e: ZynError) {
            Triple(65, "", formatError(e, sources(), path) + "\n")
        } catch (e: RuntimeException) {
            crashes += "$path: $e"
            null
        }
    }

    private fun compareC(command: String, cases: List<Pair<String, String>>, testMode: Boolean) {
        compare(command, cases) { source, path -> expectedC(source, path, testMode) }
        println("$command: compared the C for $compiledToC of ${cases.size} files; this compiler crashed on ${crashes.size}")
        crashes.forEach { println("  $it") }
    }

    @Test
    fun `the same C for every Zyn file`() {
        compareC("c", corpus, false)
    }

    @Test
    fun `the same C for the programs in the tests`() {
        compareC("c", testPrograms, false)
    }

    @Test
    fun `the same C for running tests`() {
        val withTests = (corpus + testPrograms).filter { "test \"" in it.second }
        compareC("c-test", withTests, true)
    }

    // ---- Compiling itself ----

    /**
     * The bootstrap: this compiler builds the Zyn-written one (stage 1), which compiles its own source to C (stage 2).
     * That C must be what this compiler makes of the same source, and once built, it must compile the source to the
     * very same C again (stage 3): the Zyn-written compiler then reproduces itself.
     */
    @Test
    fun `the Zyn-written compiler compiles itself to the same C, twice`() {
        assumeTrue(hasZig(), "Zig is not installed")
        val main = File(root, "compiler/src/main.zyn")
        val stage2 = runCompiler("c", main.path)
        assertEquals(0, stage2.first, "Stage 2 failed:\n${stage2.third}")
        val (expected, _) = compileToC(main.readText(), main.path, ModuleLoader(main.parentFile))
        assertEquals(expected, stage2.second, "The Zyn-written compiler's C for itself differs from this compiler's")

        val dir = File(work, "bootstrap")
        val exe = File(dir, "zyn-compiler-stage2")
        NativeBuild.compile(stage2.second, dir, exe, null)?.let { fail("Stage 2 didn't build:\n$it") }
        val process = ProcessBuilder(exe.path, "c", main.path).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val stage3 = process.inputStream.bufferedReader(Charsets.UTF_8).readText()
        assertEquals(0, process.waitFor(), "Stage 3 failed")
        assertEquals(stage2.second, stage3, "The compiler built from stage 2 makes different C (stage 3)")
    }

    /** Runs a zyn command in this process: (exit code, stdout, stderr). */
    private fun captureCli(run: () -> Int): Triple<Int, String, String> {
        val out = java.io.ByteArrayOutputStream()
        val err = java.io.ByteArrayOutputStream()
        val (savedOut, savedErr) = System.out to System.err
        System.setOut(java.io.PrintStream(out, true, Charsets.UTF_8))
        System.setErr(java.io.PrintStream(err, true, Charsets.UTF_8))
        val code = try { run() } finally {
            System.setOut(savedOut)
            System.setErr(savedErr)
        }
        return Triple(code, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    @Test
    fun `zyn build --native uses the Zyn-written compiler`() {
        assumeTrue(hasZig(), "Zig is not installed")
        val dir = File(work, "native-build").also { it.mkdirs() }
        File(dir, "shapes.zyn").writeText("data Point(x: Int, y: Int)\nfn Point.sum(): Int = x + y\n")
        val main = File(dir, "main.zyn").also {
            it.writeText("import shapes.{Point, sum}\nfn main() {\n    let unused = 1\n    println(\"sum: {Point(2, 3).sum()}\")\n}\n")
        }
        val (code, _, err) = captureCli { runCli(listOf("build", main.path, "--native")) }
        assertEquals(0, code, err)
        assertTrue(SelfHosted.cachedExecutable(SelfHosted.sources()).canExecute(), "The Zyn-written compiler wasn't built")
        assertTrue("'unused' is never used" in err, "Warnings should be shown:\n$err")
        val run = ProcessBuilder(File(dir, "main").path).start()
        assertEquals("sum: 5\n", run.inputStream.bufferedReader().readText())
        assertEquals(0, run.waitFor())

        // Type errors are shown as `zyn run` shows them; Java gets the same explanation as before
        main.writeText("let x: Int = \"no\"\n")
        val bad = captureCli { runCli(listOf("build", main.path, "--native")) }
        assertEquals(65, bad.first)
        assertTrue("Type error" in bad.third && "--> main.zyn:1:" in bad.third, bad.third)
        main.writeText("import java.util.UUID\nprintln(UUID.randomUUID())\n")
        val java = captureCli { runCli(listOf("build", main.path, "--native")) }
        assertEquals(65, java.first)
        assertTrue("Native programs can't use Java classes" in java.third, java.third)
    }

    /** What `zyn fmt` makes of a file: (exit code, formatted text, error output) as `zyn-compiler format` shows it. */
    private fun expectedFormat(source: String, path: String): Triple<Int, String, String> = try {
        Triple(0, Formatter.format(source, path), "")
    } catch (e: ZynError) {
        Triple(65, "", formatError(e, source, path) + "\n")
    }

    @Test
    fun `the same formatting for every Zyn file`() {
        compare("format", corpus, ::expectedFormat)
    }

    @Test
    fun `the same formatting for the programs in the tests`() {
        // Squeezed onto one line and spread out, so there's something to format
        val squeezed = testPrograms.map { (name, source) -> name to source.lines().joinToString("\n") { "  " + it.trim() } }
        compare("format", testPrograms + squeezed.map { (name, source) -> name.replace(".zyn", "-squeezed.zyn") to source }, ::expectedFormat)
    }

    @Test
    fun `the same formatting for tricky cases`() {
        val cases = listOf(
            "",
            "// only a comment\n\n\n\n/* and a block */",
            "fn main() {   // a comment\n  let x = \"🎉🎉\" /* in */   +   \"a\"\n\n\n\n  println(x)   }",
            "import a.{ B,C }\nclass A(x: Int) : B {\n}\nlet m = match 1 {\n    1    -> 2\n    _    -> 3\n}",
            "let x = listOf<Int>( 1,2 )\n    .map { it*2 }\n    .filter { it>1 }\nlet y = -x[0] + !true\nlet z = a ?: b",
            "fn f(\n    a: Int,\n    b: Int\n): Int {\n    return a +\n    b\n}",
            "let x = 1 +",
        )
        compare("format", cases.mapIndexed { i, s -> "fmt-${i + 1}.zyn" to s }, ::expectedFormat)
    }

    @Test
    fun `zyn-compiler fmt formats files and folders as zyn fmt does`() {
        assumeTrue(hasZig(), "Zig is not installed")
        val dir = File(work, "fmt").also { it.mkdirs() }
        val ugly = "fn main(){\nprintln( 1+2 )\n}\n"
        File(dir, "a.zyn").writeText(ugly)
        File(dir, "sub").mkdirs()
        File(dir, "sub/b.zyn").writeText(ugly)
        File(dir, "sub/ok.zyn").writeText(Formatter.format(ugly))
        File(dir, ".hidden").mkdirs()
        File(dir, ".hidden/c.zyn").writeText(ugly)
        File(dir, "broken.zyn").writeText("fn main() {\n")

        val check = runCompilerIn(dir, "fmt", "--check")
        assertEquals(Triple(1, "a.zyn\nsub/b.zyn\n", "broken.zyn: not formatted, it has a syntax error (line 1): This '{' is never closed\n2 files not formatted. Run: zyn fmt\n"), check)
        assertEquals(Triple(65, "Formatted a.zyn\nFormatted sub/b.zyn\n", check.third.lines().first() + "\n"), runCompilerIn(dir, "fmt"))
        assertEquals(Formatter.format(ugly), File(dir, "sub/b.zyn").readText())
        assertEquals(ugly, File(dir, ".hidden/c.zyn").readText())
        assertEquals(Triple(0, "", ""), runCompilerIn(dir, "fmt", "--check", "sub", "a.zyn"))
        assertEquals(66, runCompilerIn(dir, "fmt", "nope.zyn").first)
        assertEquals(64, runCompilerIn(dir, "fmt", "--fix").first)
    }

    @Test
    fun `zyn-compiler init makes the projects zyn init makes`() {
        assumeTrue(hasZig(), "Zig is not installed")
        val cases = listOf(
            listOf("my app"), listOf("here"), listOf("here"), listOf(), listOf("a", "b"), listOf("--x"), listOf("f"),
            listOf("ignored"), listOf("unignored"),
        )
        fun setUp(root: File) {
            File(root, "f").writeText("")
            File(root, "ignored").mkdirs()
            File(root, "ignored/.gitignore").writeText("/build\n")
            File(root, "unignored").mkdirs()
            File(root, "unignored/.gitignore").writeText("out")
            File(root, "unignored/src").mkdirs()
            File(root, "unignored/src/main.zyn").writeText("println(1)\n")
        }
        val kotlin = File(work, "init-kotlin/projects").also { it.deleteRecursively(); it.mkdirs(); setUp(it) }
        val zyn = File(work, "init-zyn/projects").also { it.deleteRecursively(); it.mkdirs(); setUp(it) }
        for (args in cases) {
            val saved = currentDir
            currentDir = kotlin
            val expected = try { captureCli { initProject(args) } } finally { currentDir = saved }
            val actual = runCompilerIn(zyn, "init", *args.toTypedArray())
            fun same(t: Triple<Int, String, String>, root: File) = Triple(t.first, t.second.replace(root.path, "ROOT"), t.third.replace(root.path, "ROOT"))
            assertEquals(same(expected, kotlin), same(actual, zyn), "zyn init $args")
        }
        val files = { root: File -> root.walk().filter { it.isFile }.associate { it.relativeTo(root).path to it.readText() }.toSortedMap() }
        assertEquals(files(kotlin), files(zyn))
    }

    /** Runs the Zyn-written compiler in [dir], with its own ZYN_HOME: (exit code, stdout, stderr). */
    private fun runCompilerIn(dir: File, vararg args: String, input: String = ""): Triple<Int, String, String> {
        val builder = ProcessBuilder(compiler.path, *args).directory(dir)
        builder.environment()["ZYN_HOME"] = File(work, "home").path
        builder.environment()["PWD"] = dir.path
        val process = builder.start()
        process.outputStream.use { it.write(input.toByteArray(Charsets.UTF_8)) }
        val errText = StringBuilder()
        val errThread = Thread { errText.append(process.errorStream.bufferedReader(Charsets.UTF_8).readText()) }.also { it.start() }
        val outText = process.inputStream.bufferedReader(Charsets.UTF_8).readText()
        errThread.join()
        if (!process.waitFor(300, TimeUnit.SECONDS)) fail("The compiler didn't finish: ${args.toList()}")
        return Triple(process.exitValue(), outText, errText.toString())
    }

    @Test
    fun `zyn-compiler downloads Zig when there's none`() {
        // Downloads 80 MB, so only when asked: ZYN_TEST_ZIG_DOWNLOAD=1
        if (System.getenv("ZYN_TEST_ZIG_DOWNLOAD") != "1") return
        val dir = File(work, "zig-download").also { it.deleteRecursively(); it.mkdirs() }
        // Only the tools the download uses: no Zig, and no Python that has it
        val bin = File(dir, "bin").also { it.mkdirs() }
        for (tool in listOf("uname", "curl", "unzip", "sha256sum", "chmod", "mv", "rm")) {
            val path = System.getenv("PATH").split(File.pathSeparator).map { File(it, tool) }.firstOrNull { it.canExecute() } ?: continue
            java.nio.file.Files.createSymbolicLink(File(bin, tool).toPath(), path.toPath())
        }
        File(dir, "a.zyn").writeText("println(\"native hi\")\n")
        val run = { home: String ->
            val builder = ProcessBuilder(compiler.path, "run", "--native", "a.zyn").directory(dir)
            builder.environment().apply { put("PATH", bin.path); put("ZYN_HOME", File(dir, home).path); remove("ZYN_ZIG") }
            val process = builder.start()
            val out = process.inputStream.bufferedReader().readText()
            val err = process.errorStream.bufferedReader().readText()
            Triple(process.waitFor(), out, err)
        }
        val first = run("home")
        assertEquals(0 to "native hi\n", first.first to first.second, first.third)
        assertContains(first.third, "Downloading Zig ${ZigDownload.VERSION}")
        assertContains(first.third, "Zig ${ZigDownload.VERSION} is ready.")
        // A second time, it's already there
        assertEquals(Triple(0, "native hi\n", ""), run("home"))
        dir.deleteRecursively()
    }

    @Test
    fun `zyn-compiler's REPL shows what zyn's does`() {
        val dir = File(work, "repl").also { it.mkdirs() }
        File(dir, "shapes.zyn").writeText("data Point(x: Int, y: Int)\nfn Point.sum(): Int = x + y\n")
        val sessions = listOf(
            listOf("1 + 2", "\"hi\".uppercase()", "[1, 2].map { it * 10 }", "'c'", "\"a\\nb\\\"\"", "1.5 * 2", "null", "mapOf(\"a\": 1)"),
            listOf("let x = 5", "fn double(n: Int): Int = n * 2", "double(x)", "let x = \"now a string\"", "x"),
            listOf("println(\"hello\")", "let y = 3", "if y > 2 { 1 } else { 2 }", "match y { 3 -> \"three\" _ -> \"other\" }"),
            listOf("let n: Int = \"oops\"", "n", "let n = 4", "n + 1", "let bad = 1 / 0", "bad", "panic(\"no\")", "["),
            listOf("fn add(a: Int, b: Int): Int {", "    return a + b", "}", "add(2,", "3)", "fn f(", "", "f"),
            listOf("let x = 1", ":reset", "x", ":help", ":nope", ":quit", "never reached"),
            listOf("data D(a: Int)", "D(1)", "enum E { A, B }", "E.B", "class C(let v: Int) {", "fn twice(): Int = v * 2", "}", "C(4).twice()"),
        )
        for (lines in sessions) {
            val input = lines.iterator()
            val out = StringBuilder()
            val previous = currentDir
            currentDir = dir
            try {
                Repl({ if (input.hasNext()) input.next() else null }, { out.append(it) }).run()
            } finally {
                currentDir = previous
            }
            assertEquals(Triple(0, out.toString(), ""), runCompilerIn(dir, "repl", input = lines.joinToString("\n") + "\n"), lines.toString())
        }
        // Unlike zyn's REPL, it can import the folder's files, and endless recursion stops with an error
        val (code, out, _) = runCompilerIn(dir, "repl", input = "import shapes.{Point, sum}\nPoint(1, 2).sum()\nfn loop(n: Int): Int = loop(n + 1)\nloop(0)\n2\n")
        assertEquals(0, code)
        assertContains(out, "zyn> zyn> 3\nzyn> zyn> Runtime error: Stack overflow: more than 10000 nested calls")
        assertContains(out, "zyn> 2\n")
    }

    @Test
    fun `zyn-compiler runs, tests and builds programs as zyn does`() {
        assumeTrue(hasZig(), "Zig is not installed")
        val dir = File(work, "cli").also { it.mkdirs() }
        File(dir, "shapes.zyn").writeText("data Point(x: Int, y: Int)\nfn Point.sum(): Int = x + y\n")
        File(dir, "main.zyn").writeText(
            """
            import shapes.{Point, sum}

            fn main(args: List<String>) {
                println("sum: {Point(2, 3).sum()}, args: {args}")
                eprintln("to stderr")
                if args.contains("crash") {
                    println([1][5])
                }
                exit(args.size)
            }

            test "adds" {
                assertEq(Point(1, 1).sum(), 2)
            }

            test "doesn't" {
                assertEq(Point(1, 1).sum(), 3)
            }
            """.trimIndent() + "\n"
        )
        val main = File(dir, "main.zyn")
        fun zyn(vararg args: String) = captureCli { runCli(args.toList()) }

        // run: the same output and exit code as the interpreter; a second run doesn't build again
        for (args in listOf(listOf<String>(), listOf("a", "b c", "ü"))) {
            // (The interpreter's eprintln goes straight to the real stderr, which captureCli doesn't capture)
            val expected = zyn("run", main.path, *args.toTypedArray())
            val actual = runCompilerIn(dir, "run", "main.zyn", *args.toTypedArray())
            assertEquals(expected.first to expected.second, actual.first to actual.second)
            assertEquals("to stderr\n", actual.third)
        }
        val crash = runCompilerIn(dir, "run", "main.zyn", "crash")
        assertEquals(zyn("run", main.path, "crash").first, crash.first)
        assertTrue("Runtime error: Index 5 is out of bounds" in crash.third && "--> main.zyn:7" in crash.third, crash.third)

        // test: the same report as zyn test --native (compiled programs know the line of a failure, not the column)
        val tests = runCompilerIn(dir, "test", "--native", "main.zyn")
        val expectedTests = zyn("test", "--native", main.path)
        assertEquals(expectedTests.first, tests.first)
        assertEquals(expectedTests.second, tests.second)
        for (name in listOf("adds", "doesn't")) {
            val only = zyn("test", "--native", "--only", name, main.path)
            assertEquals(only.first to only.second, runCompilerIn(dir, "test", "--native", "--only", name, "main.zyn").let { it.first to it.second })
        }
        assertEquals(Triple(1, "", "Error: main.zyn has no test named \"nope\". Its tests: \"adds\", \"doesn't\"\n"), runCompilerIn(dir, "test", "--only", "nope", "main.zyn"))
        assertEquals(64, runCompilerIn(dir, "run", "--only", "adds", "main.zyn").first)

        // zyn-compiler main.zyn is zyn-compiler run main.zyn
        assertEquals(runCompilerIn(dir, "run", "main.zyn", "a"), runCompilerIn(dir, "main.zyn", "a"))
        assertEquals(0, runCompilerIn(dir, "--help").first)

        // build: an executable next to the file, or where -o says (making the folder)
        assertEquals(Triple(0, "Built main\n", ""), runCompilerIn(dir, "build", "main.zyn"))
        assertEquals(Triple(0, "Built out/app\n", ""), runCompilerIn(dir, "build", "-o", "out/app", "main.zyn"))
        for (exe in listOf(File(dir, "main"), File(dir, "out/app"))) {
            val process = ProcessBuilder(exe.path, "x").start()
            assertEquals("sum: 5, args: [x]\n", process.inputStream.bufferedReader().readText())
            assertEquals(1, process.waitFor())
        }

        // Mistakes: type errors as zyn shows them, files that aren't there, wrong commands
        File(dir, "bad.zyn").writeText("let x: Int = \"no\"\n")
        val bad = runCompilerIn(dir, "run", "bad.zyn")
        assertEquals(65, bad.first)
        assertTrue("Type error" in bad.third && "--> bad.zyn:1:" in bad.third, bad.third)
        assertEquals(66, runCompilerIn(dir, "run", "nope.zyn").first)
        assertEquals(64, runCompilerIn(dir, "build").first)
        assertEquals(64, runCompilerIn(dir, "frobnicate", "main.zyn").first)
    }

    @Test
    fun `zyn-compiler's interpreter runs and tests programs as zyn's does`() {
        assumeTrue(hasZig(), "Zig is not installed")
        // Programs that use Java run on the JVM; what eprintln prints goes past captureCli
        val cases = (testPrograms + corpus.filter { it.first.startsWith("docs/") || it.first.startsWith("examples/") })
            .filter { "java." !in it.second && "javax." !in it.second && "org.bukkit" !in it.second }
        val dir = File(work, "interpret").also { it.mkdirs() }
        val failures = mutableListOf<String>()
        for ((name, source) in cases) {
            val file = File(dir, name.replace('/', '-')).also { it.writeText(source) }
            for (command in if ("test \"" in source) listOf("run", "test") else listOf("run")) {
                val want = captureCli { runCli(listOf(command, file.path)) }
                val got = runCompilerIn(dir, command, file.name)
                val sameErrors = "eprint" in source || want.third == got.third
                if (want.first != got.first || want.second != got.second || !sameErrors) {
                    val (wantLines, gotLines) = (want.second + want.third).lines() to (got.second + got.third).lines()
                    val at = wantLines.indices.firstOrNull { wantLines[it] != gotLines.getOrNull(it) } ?: wantLines.size
                    failures += "$name ($command; exit ${want.first} expected, ${got.first} got), first difference at line ${at + 1}:\n" +
                        "  expected: ${wantLines.getOrNull(at)}\n  got:      ${gotLines.getOrNull(at)}"
                }
            }
        }
        if (failures.isNotEmpty()) {
            File(root, "build/interpret-failures.txt").writeText(failures.joinToString("\n\n"))
            fail("${failures.size} of ${cases.size} programs differ:\n\n" + failures.take(15).joinToString("\n\n"))
        }
    }

    /** A project as `zyn-compiler project` shows it. */
    private fun describe(p: Project): String = buildString {
        append("name: ${p.name}\nversion: ${p.version}\nmain: ${p.main}\ngroup: ${p.group}\n")
        for (r in p.repositories) append("repository: ${r.name} ${r.url}\n")
        for (d in p.dependencies) append("${d.kind.word}: " + (d.coordinates?.toString() ?: "files(${d.files!!.joinToString()})") + "\n")
    }

    @Test
    fun `zyn-compiler reads build files as zyn does`() {
        assumeTrue(hasZig(), "Zig is not installed")
        val cases = listOf(
            "",
            """
            project {
                name = "tool"
                version = "2.4.0"
            }
            let gsonVersion = "2.11.0"
            repositories {
                maven("https://repo.example.com/maven2")
            }
            dependencies {
                implementation("com.google.code.gson:gson:{gsonVersion}")
                compileOnly("org.example:api:1.0:sources")
                testImplementation(files("libs/a.jar", "libs/b/*"))
            }
            """,
            """
            // Comments, joined strings, and every repository but mavenLocal (which depends on the home folder)
            let base = "dev"
            let lists = [1, 2, "x", true]
            project {
                name = "my-app.2"
                main = "app/" + "start.zyn"
                group = base + ".emir"
            }
            repositories {
                mavenCentral()
                maven("file:/tmp/repo/")
                maven("http://example.com/m2/")
            }
            dependencies {
                implementation("org.a:b:{base}-1")
                implementation(files("x.jar"))
            }
            """,
            "project {\n  nmae = \"x\"\n}",
            "dependecies {\n}",
            "dependencies {\n  implemntation(\"a:b:1\")\n}",
            "dependencies {\n  implementation(\"gson\")\n}",
            "var v = \"1\"",
            "let v = 1\nlet v = 2",
            "println(\"hi\")",
            "repositories {\n  maven(\"repo.example.com\")\n}",
            "repositories {\n  maven(3)\n}",
            "repositories {\n  mavenCentral(1)\n}",
            "repositories {\n  gradle()\n}",
            "repositories {\n  \"x\"\n}",
            "project {\n  name = 3\n}",
            "project {\n  name = \"a b\"\n}",
            "project {\n  main = \"main.kt\"\n}",
            "project {\n  group = \"dev.my-name\"\n}",
            "project {\n  group = \"dev.class\"\n}",
            "project {\n  name = \"a\"\n}\nproject {\n}",
            "project {\n  version = \"1\"\n  version = \"2\"\n}",
            "project {\n  version = \"1\"\n  oops = \"x\"\n}",
            "project {\n  println(1)\n}",
            "project(1)",
            "project { x -> }",
            "dependencies {\n  implementation(\"a:b:{nope}\")\n}",
            "dependencies {\n  implementation()\n}",
            "dependencies {\n  implementation(files())\n}",
            "dependencies {\n  implementation(files(1))\n}",
            "dependencies {\n  implementation(3)\n}",
            "dependencies {\n  implementation(name = \"a:b:1\")\n}",
            "let a = true + 1",
            "let a = 1 - 2",
            "let a = foo()",
            "fn f() {}",
            "project {",
            "let s = \"never closed",
            "let x = \$",
        )
        val failures = mutableListOf<String>()
        for ((i, case) in cases.withIndex()) {
            val text = case.trimIndent()
            val dir = File(work, "build-files/case$i").also { it.mkdirs() }
            File(dir, "build.zyn").writeText(text)
            val expected = try {
                Triple(0, describe(Project.read(dir, text)), "")
            } catch (e: ZynError) {
                Triple(65, "", formatError(e, mapOf("build.zyn" to text), "build.zyn") + "\n")
            }
            val actual = runCompilerIn(dir, "project")
            if (expected != actual) failures += "case $i:\n$text\n  expected: $expected\n  got:      $actual"
        }
        if (failures.isNotEmpty()) fail("${failures.size} of ${cases.size} build files differ:\n\n" + failures.joinToString("\n\n"))
    }

    @Test
    fun `zyn-compiler runs, tests and builds projects as zyn does`() {
        assumeTrue(hasZig(), "Zig is not installed")
        val dir = File(work, "cli-project").also { it.deleteRecursively(); it.mkdirs() }
        File(dir, "build.zyn").writeText("project {\n    name = \"hello-app\"\n}\n")
        File(dir, "src/util").mkdirs()
        File(dir, "src/main.zyn").writeText(
            """
            import util.text.{shout}

            fn main(args: List<String>) {
                println(shout("hi") + " {args}")
            }

            test "shout" {
                assertEq(shout("a"), "A!")
            }
            """.trimIndent() + "\n"
        )
        File(dir, "src/util/text.zyn").writeText(
            """
            fn shout(s: String): String = s.uppercase() + "!"

            test "fails" {
                assertEq(shout("a"), "B!")
            }

            test "works" {
                assertEq(shout(""), "!")
            }
            """.trimIndent() + "\n"
        )
        File(dir, "src/util/none.zyn").writeText("fn nothing() {}\n")
        val src = File(dir, "src")
        val saved = currentDir
        fun zyn(vararg args: String) = try {
            currentDir = dir
            captureCli { runCli(args.toList()) }
        } finally {
            currentDir = saved
        }

        // run: the project's main, with the arguments after it (or after --)
        assertEquals(Triple(0, "HI! [x, --y]\n", ""), runCompilerIn(dir, "run", "x", "--y"))
        assertEquals(Triple(0, "HI! [--y]\n", ""), runCompilerIn(dir, "run", "--", "--y"))
        assertEquals(zyn("run", "x").second, runCompilerIn(dir, "run", "x").second)
        // A file of the project, from a folder inside it, imports from the project's sources
        assertEquals(Triple(0, "HI! []\n", ""), runCompilerIn(File(src, "util"), "run", "../main.zyn"))

        // test: every source file with tests, and the totals, as zyn test --native shows them
        val tests = runCompilerIn(dir, "test", "--native")
        val expectedTests = zyn("test", "--native")
        assertEquals(expectedTests.first, tests.first)
        assertEquals(expectedTests.second, tests.second)
        assertTrue("2 passed, 1 failed (in 2 files)" in tests.second, tests.second)
        for (name in listOf("shout", "works", "nope")) {
            val expected = zyn("test", "--native", "--only", name)
            val actual = runCompilerIn(dir, "test", "--native", "--only", name)
            assertEquals(expected.first to expected.second, actual.first to actual.second, "--only $name")
            if (name == "nope") assertEquals(expected.third, actual.third)
        }

        // build: the main to build/<name>, another file to build/<file>
        assertEquals(Triple(0, "Built build/hello-app\n", ""), runCompilerIn(dir, "build"))
        assertEquals(Triple(0, "Built ${File(dir, "build/text").path}\n", ""), runCompilerIn(src, "build", "util/text.zyn"))
        val process = ProcessBuilder(File(dir, "build/hello-app").path, "z").start()
        assertEquals("HI! [z]\n", process.inputStream.bufferedReader().readText())
        assertEquals(0, process.waitFor())

        // Mistakes: in build.zyn (shown from the current folder), a missing main, no project at all
        File(dir, "build.zyn").writeText("project {\n    nmae = \"x\"\n}\n")
        val bad = runCompilerIn(src, "run")
        assertEquals(65, bad.first)
        assertEquals(zyn("run").third.replace("--> build.zyn:", "--> ${File(dir, "build.zyn").path}:"), bad.third)
        File(dir, "build.zyn").writeText("project {\n    main = \"src/app.zyn\"\n}\n")
        assertEquals(Triple(66, "", "Error: file not found: src/app.zyn (the project's main, set in build.zyn)\n"), runCompilerIn(dir, "run"))
        File(dir, "build.zyn").delete()
        val none = runCompilerIn(dir, "test")
        assertEquals(64, none.first)
        assertTrue("there's no build.zyn here" in none.third, none.third)
    }

    @Test
    fun `zyn-compiler reads and writes JSON as zyn does`() {
        val cases = listOf(
            "{}", "[]", "null", "true", "false", "0", "-0", "42", "-7", "9223372036854775807",
            "1.5", "-2.25", "1.0", "1e3", "2E-2", "1.5e300",
            "\"\"", "\"plain\"", "\"q\\\" b\\\\ s\\/ n\\n t\\t r\\r b\\b f\\f\"", "\"\\u0041\\u00e9\\u2713\\ud83d\\ude00\\u0001\"",
            "\"é ✓ 😀\"", "\"\u0007\"",
            " { \"a\" : [1, 2.5, {\"b\": null}], \"c\": \"d\", \"a\": true }\n",
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"processId\":null,\"rootUri\":\"file:///x\",\"capabilities\":{}}}",
            "[[[]], {}, [{}]]",
            "", "   ", "[1, 2", "[1 2]", "{\"a\" 1}", "{\"a\": 1,}", "{1: 2}", "tru", "nul", "\"open", "[1]]", "@", "{\"a\":1} x",
        )
        val failures = mutableListOf<String>()
        for ((i, text) in cases.withIndex()) {
            val file = File(work, "json/case$i.json").also { it.parentFile.mkdirs(); it.writeText(text) }
            val actual = runCompiler("json", file.path)
            val expected = try {
                Triple(0, Json.write(Json.parse(text)) + "\n", "")
            } catch (e: IllegalArgumentException) {
                Triple(65, "", e.message + "\n")
            }
            if (expected != actual) failures += "case $i: $text\n  expected: $expected\n  got:      $actual"
        }
        if (failures.isNotEmpty()) fail("${failures.size} of ${cases.size} differ:\n\n" + failures.joinToString("\n\n"))
    }

    /** Writes [file] again if it doesn't hold [expected], and fails so that the new one gets committed. */
    // ---- The language server ----

    /** A request or notification, as an editor sends it. */
    private fun lspMessage(id: Int?, method: String, params: Map<String, Any?>): String =
        Json.write(if (id == null) mapOf("jsonrpc" to "2.0", "method" to method, "params" to params) else mapOf("jsonrpc" to "2.0", "id" to id, "method" to method, "params" to params))

    /**
     * What an editor might send about [source] (at [uri]): open it, ask for its outline, and at names in it (up to
     * [names] of them, spread over the file) ask the [requests] that take a position.
     */
    private fun lspSession(
        uri: String, rootUri: String, source: String, requests: List<String>, names: Int = 40,
        fileRequests: Boolean = false, items: List<Any?> = emptyList(), diagnostics: List<Any?> = emptyList(),
    ): List<String> {
        var id = 0
        val doc = mapOf("uri" to uri)
        val out = mutableListOf(
            lspMessage(++id, "initialize", mapOf("rootUri" to rootUri)),
            lspMessage(null, "textDocument/didOpen", mapOf("textDocument" to mapOf("uri" to uri, "languageId" to "zyn", "version" to 1, "text" to source))),
            lspMessage(++id, "textDocument/documentSymbol", mapOf("textDocument" to doc)),
        )
        val all = Lexer(source, file = "x.zyn", tolerant = true).tokenize()
        val tokens = all.filter { it.type == TokenType.IDENTIFIER || it.type == TokenType.THIS }
        val step = maxOf(1, tokens.size / names)
        val positions = tokens.filterIndexed { i, _ -> i % step == 0 }.map { t -> mapOf("line" to t.pos.line - 1, "character" to t.pos.col - 1) }
        if (fileRequests) {
            for (r in listOf("textDocument/semanticTokens/full", "textDocument/foldingRange", "textDocument/codeLens", "textDocument/formatting")) {
                out += lspMessage(++id, r, mapOf("textDocument" to doc))
            }
            val end = mapOf("line" to source.lines().size, "character" to 0)
            out += lspMessage(++id, "textDocument/inlayHint", mapOf("textDocument" to doc, "range" to mapOf("start" to mapOf("line" to 0, "character" to 0), "end" to end)))
            out += lspMessage(++id, "textDocument/inlayHint", mapOf("textDocument" to doc, "range" to mapOf("start" to mapOf("line" to 3, "character" to 0), "end" to mapOf("line" to 8, "character" to 0))))
            out += lspMessage(++id, "textDocument/selectionRange", mapOf("textDocument" to doc, "positions" to positions))
            for (q in listOf("", "a", "ma", "zz")) out += lspMessage(++id, "workspace/symbol", mapOf("query" to q))
            // Signature help just inside calls: after each ( and ,
            val inCalls = all.filter { it.type == TokenType.LPAREN || it.type == TokenType.COMMA }
            for (t in inCalls.filterIndexed { i, _ -> i % maxOf(1, inCalls.size / names) == 0 }) {
                out += lspMessage(++id, "textDocument/signatureHelp", mapOf("textDocument" to doc, "position" to mapOf("line" to t.pos.line - 1, "character" to t.pos.col)))
            }
        }
        // New names for renames: a good one, one a file is likely to declare already, and one that isn't a name
        val newNames = listOf("renamed", "main", "9lives", "while")
        for ((i, position) in positions.withIndex()) {
            for (r in requests) {
                out += lspMessage(++id, r, mapOf("textDocument" to doc, "position" to position, "context" to mapOf("includeDeclaration" to true), "newName" to newNames[i % newNames.size]))
            }
        }
        for (item in items) {
            out += lspMessage(++id, "callHierarchy/incomingCalls", mapOf("item" to item))
            out += lspMessage(++id, "callHierarchy/outgoingCalls", mapOf("item" to item))
        }
        if (fileRequests) {
            // Completion where names end, and after each `.`
            val ends = tokens.filterIndexed { i, _ -> i % step == 0 }.map { t -> mapOf("line" to t.pos.line - 1, "character" to t.pos.col - 1 + t.text.length) }
            val dots = all.filter { it.type == TokenType.DOT }.let { d -> d.filterIndexed { i, _ -> i % maxOf(1, d.size / names) == 0 } }
                .map { t -> mapOf("line" to t.pos.line - 1, "character" to t.pos.col) }
            for (position in ends + dots) out += lspMessage(++id, "textDocument/completion", mapOf("textDocument" to doc, "position" to position))
            // Code actions: for each problem, and the source actions for the file
            for (d in diagnostics) {
                val range = (d as Map<*, *>)["range"]
                out += lspMessage(++id, "textDocument/codeAction", mapOf("textDocument" to doc, "range" to range, "context" to mapOf("diagnostics" to listOf(d))))
            }
            val start = mapOf("start" to mapOf("line" to 0, "character" to 0), "end" to mapOf("line" to 0, "character" to 0))
            out += lspMessage(++id, "textDocument/codeAction", mapOf("textDocument" to doc, "range" to start, "context" to mapOf("diagnostics" to emptyList<Any>())))
            for (only in listOf("source.organizeImports", "source.addMissingImports", "quickfix")) {
                out += lspMessage(++id, "textDocument/codeAction", mapOf("textDocument" to doc, "range" to start,
                    "context" to mapOf("diagnostics" to diagnostics, "only" to listOf(only))))
            }
            // Organizing imports on save
            out += lspMessage(++id, "textDocument/willSaveWaitUntil", mapOf("textDocument" to doc, "reason" to 1))
            out += lspMessage(null, "workspace/didChangeConfiguration", mapOf("settings" to mapOf("zyn" to mapOf("organizeImportsOnSave" to true))))
            out += lspMessage(++id, "textDocument/willSaveWaitUntil", mapOf("textDocument" to doc, "reason" to 1))
        }
        out += lspMessage(++id, "bogus/method", emptyMap())
        out += lspMessage(++id, "shutdown", emptyMap())
        out += lspMessage(null, "exit", emptyMap())
        return out
    }

    /** What this compiler's language server sends back for [messages], as JSON text. */
    @Suppress("UNCHECKED_CAST")
    private fun expectedLsp(messages: List<String>): List<String> {
        val sent = mutableListOf<String>()
        // Java classes are for the JVM, which zyn-compiler doesn't build for
        val server = LanguageServer(javaClasses = false) { sent += Json.write(it) }
        for (m in messages) server.handle(Json.parse(m) as Map<String, Any?>)
        return sent
    }

    /** What `zyn-compiler lsp` sends back for [messages]. */
    private fun zynLsp(messages: List<String>): List<String> {
        val process = ProcessBuilder(compiler.path, "lsp").start()
        val writer = Thread {
            process.outputStream.use { out ->
                for (m in messages) {
                    val bytes = m.toByteArray(Charsets.UTF_8)
                    out.write("Content-Length: ${bytes.size}\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.write(bytes)
                }
            }
        }.also { it.start() }
        val err = StringBuilder()
        val errThread = Thread { err.append(process.errorStream.bufferedReader().readText()) }.also { it.start() }
        val bytes = process.inputStream.readBytes()
        writer.join()
        errThread.join()
        if (!process.waitFor(60, TimeUnit.SECONDS)) fail("zyn-compiler lsp didn't finish")
        val result = mutableListOf<String>()
        var i = 0
        while (i < bytes.size) {
            val headerEnd = (i until bytes.size - 3).firstOrNull { bytes[it] == '\r'.code.toByte() && bytes[it + 1] == '\n'.code.toByte() && bytes[it + 2] == '\r'.code.toByte() && bytes[it + 3] == '\n'.code.toByte() }
                ?: break
            val length = String(bytes, i, headerEnd - i, Charsets.US_ASCII).substringAfter(":").trim().toInt()
            result += String(bytes, headerEnd + 4, length, Charsets.UTF_8)
            i = headerEnd + 4 + length
        }
        if (err.isNotEmpty()) result += "stderr: $err"
        result += "exit ${process.exitValue()}"
        return result
    }

    /** Opens each case in a language server of each compiler, sends both the same session, and compares what they send back. */
    private fun compareLsp(cases: List<Pair<String, String>>, requests: List<String>, fileRequests: Boolean = false) {
        assumeTrue(hasZig(), "Zig is not installed")
        val failures = mutableListOf<String>()
        for ((name, source) in cases) {
            val file = File(work, "lsp/$name").also { it.parentFile.mkdirs(); it.writeText(source) }
            // Java classes are for the JVM, which this compiler doesn't build for
            if (expectedAnalysis(source, file.path) == null) continue
            val uri = file.toPath().toUri().toString()
            val rootUri = file.parentFile.toPath().toUri().toString()
            // The call hierarchy starts from what prepareCallHierarchy finds
            val items = if ("textDocument/prepareCallHierarchy" !in requests) emptyList() else
                expectedLsp(lspSession(uri, rootUri, source, listOf("textDocument/prepareCallHierarchy")))
                    .mapNotNull { (Json.parse(it) as Map<*, *>)["result"] as? List<*> }.flatten()
                    .filter { (it as? Map<*, *>)?.containsKey("data") == true }.distinct()
            // Code actions are asked for the problems the server finds
            val diagnostics = if (!fileRequests) emptyList() else expectedLsp(lspSession(uri, rootUri, source, emptyList()))
                .map { Json.parse(it) as Map<*, *> }.filter { it["method"] == "textDocument/publishDiagnostics" }
                .flatMap { ((it["params"] as Map<*, *>)["diagnostics"] as List<*>) }.take(12)
            val messages = lspSession(uri, rootUri, source, requests, fileRequests = fileRequests, items = items, diagnostics = diagnostics)
            val want = unordered(expectedLsp(messages), messages) + "exit 0"
            val got = unordered(zynLsp(messages), messages)
            if (want != got) {
                // Kept for replaying by hand: one message per line
                File(root, "build/lsp-failures/$name.jsonl").also { it.parentFile.mkdirs() }.writeText(messages.joinToString("\n"))
                val at = want.indices.firstOrNull { want[it] != got.getOrNull(it) } ?: want.size
                failures += "$name, first difference at message ${at + 1}:\n  expected: ${want.getOrNull(at)?.take(600)}\n  got:      ${got.getOrNull(at)?.take(600)}"
            }
        }
        if (failures.isNotEmpty()) fail("${failures.size} of ${cases.size} sessions differ:\n\n" + failures.take(8).joinToString("\n\n"))
    }

    /**
     * The responses to call hierarchy requests with their lists sorted: which calls are found first depends on
     * the order of an identity map in the Kotlin server. Also the edits of renames, which editors apply by range.
     */
    private fun unordered(responses: List<String>, messages: List<String>): List<String> {
        val requests = messages.map { Json.parse(it) as Map<*, *> }
        val calls = requests.filter { (it["method"] as String).startsWith("callHierarchy/") }.map { it["id"] }.toSet()
        val renames = requests.filter { it["method"] == "textDocument/rename" }.map { it["id"] }.toSet()
        fun sortedJson(list: List<*>) = list.sortedBy { Json.write(it) }
        return responses.map { r ->
            val m = (try { Json.parse(r) } catch (e: Exception) { null }) as? Map<*, *> ?: return@map r
            val changes = (m["result"] as? Map<*, *>)?.get("changes") as? Map<*, *>
            if (m["id"] in renames && changes != null) {
                return@map Json.write(m + ("result" to mapOf("changes" to changes.mapValues { (_, edits) -> sortedJson(edits as List<*>) })))
            }
            val result = m["result"] as? List<*>
            if (m["id"] !in calls || result == null) return@map r
            val items = result.map { item ->
                val i = item as Map<*, *>
                i + ("fromRanges" to sortedJson(i["fromRanges"] as List<*>))
            }
            Json.write(m + ("result" to sortedJson(items)))
        }
    }

    /** Files that import from each other, for auto-imports and organizing imports. */
    private val importCases: List<Pair<String, String>> by lazy {
        val dir = "imports"
        File(work, "lsp/$dir/shapes").mkdirs()
        File(work, "lsp/$dir/util.zyn").writeText(
            "// Helpers\nfn greet(name: String): String = \"Hi \" + name\n\nfn String.shout(): String = this.uppercase()\n\n" +
                "let LIMIT = 10\n\ndata User(name: String, age: Int)\n\nenum Color {\n    Red\n    Green\n}\n\ninterface Named {\n    fn name(): String\n}\n")
        File(work, "lsp/$dir/shapes/geometry.zyn").writeText("fn area(w: Int, h: Int): Int = w * h\n\nclass Square(let side: Int)\n")
        listOf(
            "uses.zyn" to "fn main() {\n    println(greet(\"Ada\"))\n    let u = User(\"Ada\", 3)\n    println(\"hey\".shout())\n    let c = Red\n    println(area(2, 3) + LIMIT)\n    println(gre)\n}\n",
            "imported.zyn" to "import util.{greet, User}\nimport shapes.geometry\nimport util.{LIMIT}\n\nfn main() {\n    println(greet(\"x\"))\n    println(geometry.area(1, 2))\n    let s: Square = Square(3)\n}\n",
            "unused.zyn" to "import util.{greet, Color}\nimport shapes.geometry\n\nfn main() {\n    println(\"nothing\")\n}\n",
            "commented.zyn" to "// A comment at the top\n\nfn main() {\n    let x = area(1, 2)\n    val y = 3\n}\n",
        ).map { (name, source) -> "$dir/$name" to source }
    }

    @Test
    fun `the language server's other features answer as zyn lsp's do`() {
        compareLsp(importCases + testPrograms + unfinished.filterIndexed { i, _ -> i % 3 == 0 }, listOf("textDocument/prepareCallHierarchy",
            "textDocument/prepareRename", "textDocument/rename", "textDocument/typeDefinition", "textDocument/implementation"), fileRequests = true)
    }

    @Test
    fun `the language server answers hovers, definitions and references as zyn lsp does`() {
        compareLsp(testPrograms + unfinished.filterIndexed { i, _ -> i % 3 == 0 },
            listOf("textDocument/hover", "textDocument/definition", "textDocument/documentHighlight", "textDocument/references"))
    }

    private fun upToDate(file: File, expected: String) {
        if (!file.isFile || file.readText() != expected) {
            file.writeText(expected)
            fail("${file.path} was out of date, and has been written again. Commit it")
        }
    }

    @Test
    fun `the built-in signatures and prelude in the Zyn-written compiler are up to date`() {
        upToDate(File(root, "compiler/src/check/builtins.zyn"), builtinSources())
    }

    @Test
    fun `the C runtime in the Zyn-written compiler is up to date`() {
        upToDate(File(root, "compiler/src/gen/runtime.zyn"), runtimeSources())
    }

    /** compiler/bootstrap/zyn-compiler.c lets the compiler be built with Zig alone, so it must match the source. */
    @Test
    fun `the bootstrap C is up to date`() {
        val src = File(root, "compiler/src")
        val (expected, result) = compileToC(File(src, "main.zyn").readText(), "main.zyn", ModuleLoader(src))
        assertTrue(expected != null, "The compiler's source has errors: ${result.typeErrors}")
        upToDate(File(root, "compiler/bootstrap/zyn-compiler.c"), expected)
    }
}

/** compiler/src/check/builtins.zyn: the built-in signatures (StdlibTypes.kt), the prelude (Prelude.kt) and Zyn's version as Zyn strings. */
fun builtinSources(): String {
    return "// The built-in signatures and the prelude, from the Kotlin compiler's StdlibTypes.kt and Prelude.kt.\n" +
        "// SelfHostTest writes this file: don't change it by hand.\n\n" +
        "let PRELUDE_FILE = \"$PRELUDE_FILE\"\n\nlet ZYN_VERSION = \"$ZYN_VERSION\"\n\n" + lines("STDLIB_SIGNATURES", STDLIB_SIGNATURES) + "\n" + lines("PRELUDE", PRELUDE) + "\n" +
        "// What each built-in function does (\"println\", \"String.trim\"), for hovers in editors\n" + docsMap("STDLIB_DOCS", STDLIB_DOCS) + "\n" +
        "// What each built-in property does (\"String.length\")\n" +
        docsMap("STDLIB_PROPERTY_DOCS", STDLIB_PROPERTY_DOCS.distinctBy { it.second }.associate { it.second to it.third.second })
}

/** A map of strings as a Zyn map literal. */
private fun docsMap(name: String, docs: Map<String, String>) =
    "let $name = [\n" + docs.entries.joinToString("") { (k, v) -> "    \"${zynEscape(k)}\": \"${zynEscape(v).replace("\n", "\\n")}\",\n" } + "]\n"

/** A line of text as the inside of a Zyn string literal. */
private fun zynEscape(line: String) = line.replace("\\", "\\\\").replace("\"", "\\\"").replace("{", "\\{").replace("}", "\\}")
    .replace("\t", "\\t").replace("\r", "\\r")

/** [text] as a Zyn expression: a list of its lines, joined. */
private fun zynText(text: String, indent: String = "") =
    "[\n" + text.split("\n").joinToString(",\n") { "$indent    \"" + zynEscape(it) + "\"" } + "\n$indent].joinToString(\"\\n\")"

private fun lines(name: String, text: String) = "let $name = " + zynText(text) + "\n"

/** compiler/src/gen/runtime.zyn: the C runtime (src/main/resources/native), which native builds compile with the program. */
fun runtimeSources(): String =
    "// Zyn's C runtime, from src/main/resources/native: native builds compile it with the program's C.\n" +
        "// SelfHostTest writes this file: don't change it by hand.\n\n" +
        "data RuntimeFile(name: String, text: String)\n\n" +
        "let RUNTIME_FILES = [\n" + NativeBuild.RUNTIME_FILES.joinToString(",\n") { name ->
            val text = NativeBuild::class.java.getResource("/native/$name")!!.readText()
            "    RuntimeFile(\"$name\", " + zynText(text, "    ") + ")"
        } + "\n]\n"
