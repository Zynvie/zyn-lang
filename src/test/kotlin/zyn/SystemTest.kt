package zyn

import java.nio.file.Files
import kotlin.io.path.absolutePathString
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** Files, other programs, exit and StringBuilder: the built-ins a compiler written in Zyn needs. */
class SystemTest {
    private fun run(source: String, expectedCode: Int = 0, input: String = ""): Pair<String, String> {
        val out = StringBuilder()
        val err = StringBuilder()
        val code = Backends.run(source.trimIndent(), "test.zyn", { out.append(it) }, { err.append(it) }, input = input)
        assertEquals(expectedCode, code, "Unexpected exit code. Output: $out\nErrors: $err")
        return out.toString() to err.toString()
    }

    /** A new empty folder, as a Zyn string literal's contents (each backend runs it once, so the program cleans up). */
    private fun tempDir(): String =
        Files.createTempDirectory("zyn-system").absolutePathString().replace("\\", "/")

    @Test
    fun `writing, reading, listing and deleting files`() {
        val dir = tempDir()
        val program = """
            let dir = "$dir/a/b"
            println(makeDirectory(dir))
            println(makeDirectory(dir))
            println(isDirectory(dir))
            println(writeFile("{dir}/hello.txt", "Hi ✓\nline 2"))
            println(writeFile("{dir}/a.txt", ""))
            println(readFile("{dir}/hello.txt"))
            println(listFiles(dir))
            println(fileExists("{dir}/hello.txt"))
            println(fileExists("{dir}/nope.txt"))
            println(isDirectory("{dir}/hello.txt"))
            println(deleteFile("{dir}/a.txt"))
            println(deleteFile("{dir}/hello.txt"))
            println(listFiles(dir))
            println(deleteFile(dir))
            println(fileExists(dir))
        """
        val expected = """
            Ok(Unit)
            Ok(Unit)
            true
            Ok(Unit)
            Ok(Unit)
            Ok(Hi ✓
            line 2)
            Ok([a.txt, hello.txt])
            true
            false
            false
            Ok(Unit)
            Ok(Unit)
            Ok([])
            Ok(Unit)
            false

        """.trimIndent()
        assertEquals(expected, run(program).first)
    }

    @Test
    fun `file errors are Err values with a message`() {
        val dir = tempDir()
        val program = """
            let dir = "$dir"
            println(writeFile("{dir}/f.txt", "x"))
            println(readFile("{dir}/nope.txt"))
            println(readFile(dir))
            println(writeFile("{dir}/missing/x.txt", "no"))
            println(listFiles("{dir}/f.txt"))
            println(listFiles("{dir}/nope"))
            println(makeDirectory("{dir}/f.txt"))
            println(deleteFile("{dir}/nope.txt"))
            println(makeDirectory("{dir}/full/inner"))
            println(deleteFile("{dir}/full"))
            println(deleteFile("{dir}/full/inner"))
            println(deleteFile("{dir}/full"))
            println(deleteFile("{dir}/f.txt"))
        """
        val expected = """
            Ok(Unit)
            Err('$dir/nope.txt' doesn't exist)
            Err('$dir' is a folder, not a file)
            Err(Can't write '$dir/missing/x.txt': the folder it's in doesn't exist)
            Err('$dir/f.txt' isn't a folder)
            Err('$dir/nope' doesn't exist)
            Err('$dir/f.txt' is a file, not a folder)
            Err('$dir/nope.txt' doesn't exist)
            Ok(Unit)
            Err('$dir/full' is a folder that isn't empty)
            Ok(Unit)
            Ok(Unit)
            Ok(Unit)

        """.trimIndent()
        assertEquals(expected, run(program).first)
    }

    @Test
    fun `files written by Zyn hold the exact text`() {
        val dir = tempDir()
        run("""
            let r = writeFile("$dir/out.txt", "über\r\nzwei\n")
            println(r)
        """)
        assertEquals("über\r\nzwei\n", java.nio.file.Path.of(dir, "out.txt").readText())
    }

    @Test
    fun `running other programs`() {
        org.junit.jupiter.api.Assumptions.assumeTrue(java.io.File.separatorChar == '/', "uses sh")
        val program = """
            match runCommand(listOf("sh", "-c", "echo out; echo err >&2; exit 3")) {
                Ok(r) -> println("{r.exitCode} [{r.output}] [{r.errorOutput}]")
                Err(e) -> println(e)
            }
            println(runCommand(listOf("printf", "%s|", "a b", "ü")))
            println(runCommand(listOf("no-such-program-zyn")))
            println(runCommand(listOf()))
        """
        val expected = """
            3 [out
            ] [err
            ]
            Ok(CommandResult(exitCode=0, output=a b|ü|, errorOutput=))
            Err(Can't run 'no-such-program-zyn': it wasn't found)
            Err(The command is empty: it needs at least the program to run)

        """.trimIndent()
        assertEquals(expected, run(program).first)
    }

    @Test
    fun `running other programs attached to this one`() {
        org.junit.jupiter.api.Assumptions.assumeTrue(java.io.File.separatorChar == '/', "uses sh")
        val dir = tempDir()
        // What it prints goes to the real output, not the one the test captures, so it writes a file instead
        val program = """
            println(runAttached(listOf("sh", "-c", "printf '%s|' \"$1\" > $dir/out.txt; exit 4", "sh", "a b ü")))
            println(readFile("$dir/out.txt"))
            println(deleteFile("$dir/out.txt"))
            println(runAttached(listOf("no-such-program-zyn")))
            println(runAttached(listOf()))
        """
        val expected = """
            Ok(4)
            Ok(a b ü|)
            Ok(Unit)
            Err(Can't run 'no-such-program-zyn': it wasn't found)
            Err(The command is empty: it needs at least the program to run)

        """.trimIndent()
        assertEquals(expected, run(program).first)
    }

    @Test
    fun `reading the input`() {
        val program = """
            println("Name?")
            let name = readLine()
            println("Hi {name}")
            println(readLine())
            println(readInput(3))
            println("[{readInput(0)}]")
            println(readLine())
            println(readInput(2))
            println(readInput())
            println(readLine())
            println(readInput(1))
            println("[{readInput()}]")
            println(runCatching({ readInput(-1) }))
            println("é✓😀".utf8Size())
            println("abc".utf8Size())
            println("".utf8Size())
        """
        val expected = "Name?\nHi Zyn\né ✓\nabc\n[]\ndef\né\nx\ny\nnull\nnull\n[]\nErr(readInput can't read -1 bytes)\n9\n3\n0\n"
        assertEquals(expected, run(program, input = "Zyn\né ✓\r\nabcdef\néx\ny").first)
    }

    @Test
    fun `env gives null for unset variables`() {
        val path = System.getenv("PATH")
        val out = run("""
            println(env("PATH") != null)
            println(env("ZYN_SURELY_NOT_SET_42"))
        """).first
        assertEquals("${path != null}\nnull\n", out)
    }

    @Test
    fun `exit ends the program with a code`() {
        val (out, _) = run("""
            println("before")
            exit(4)
            println("after")
        """, 4)
        assertEquals("before\n", out)
    }

    @Test
    fun `exit in a test is an error`() {
        val out = StringBuilder()
        val err = StringBuilder()
        val code = Backends.run("""
            test "leaves" {
                exit(0)
            }
        """.trimIndent(), "test.zyn", { out.append(it) }, { err.append(it) }, Mode.TEST)
        assertEquals(1, code, "Output: $out\nErrors: $err")
        assertContains(out.toString(), "exit(0) was called in a test")
    }

    @Test
    fun `runCatching turns runtime errors into Err`() {
        val program = """
            fn main() {
                println(runCatching({ 1 + 2 }))
                println(runCatching({ panic("boom") }))
                println(runCatching({ [1, 2][5] }))
                println(runCatching({ 10 / (2 - 2) }))
                println(runCatching({ assert(1 == 2, "not equal") }))
                let outer = runCatching({
                    println("inner: {runCatching({ panic("inner") })}")
                    panic("outer")
                })
                println(outer)
                var n = 0
                println(runCatching({ n += 1 }))
                println("n = {n}")
                println(nested(3))
                println(runCatching({ exit(4) }))
            }

            fn nested(n: Int): String = if n == 0 { "bottom" } else { runCatching({ nested(n - 1) }).getOrElse("?") }
        """
        val expected = """
            Ok(3)
            Err(boom)
            Err(Index 5 is out of bounds for a List of size 2)
            Err(Division by zero)
            Err(not equal)
            inner: Err(inner)
            Err(outer)
            Ok(Unit)
            n = 1
            bottom

        """.trimIndent()
        assertEquals(expected, run(program, 4).first)
    }

    @Test
    fun `runCatching doesn't catch exit in a test`() {
        val out = StringBuilder()
        val err = StringBuilder()
        val code = Backends.run("""
            test "leaves" {
                runCatching({ exit(0) })
            }

            test "catches" {
                assertEq(runCatching({ panic("p") }), Err("p"))
            }
        """.trimIndent(), "test.zyn", { out.append(it) }, { err.append(it) }, Mode.TEST)
        assertEquals(1, code, "Output: $out\nErrors: $err")
        assertContains(out.toString(), "exit(0) was called in a test")
        assertContains(out.toString(), "1 passed, 1 failed")
    }

    @Test
    fun `Int toChar`() {
        assertEquals("A\nz\n✓\n", run("""
            println(65.toChar())
            println(('a'.code + 25).toChar())
            println(10003.toChar())
        """).first)
        val (_, err) = run("println((-1).toChar())", 70)
        assertContains(err, "-1")
    }

    @Test
    fun `building strings with StringBuilder`() {
        val program = """
            let sb = StringBuilder()
            println(sb.isEmpty())
            sb.append("a").append(1).append(null).appendLine(2.5)
            for i in 0..<3 {
                sb.append(i)
            }
            println(sb.toString())
            println(sb.length)
            println("{sb}")
            sb.clear()
            println(sb.isEmpty())
            let big = StringBuilder()
            for i in 0..<20000 {
                big.append("xy")
            }
            println(big.toString().length)
        """
        val expected = "true\na1null2.5\n012\n13\na1null2.5\n012\ntrue\n40000\n"
        assertEquals(expected, run(program).first)
    }

    @Test
    fun `Java's StringBuilder can still be imported, with another name`() {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv("ZYN_TEST_COMPILERS") != "0")
        val out = StringBuilder()
        val err = StringBuilder()
        val code = Zyn.run("""
            jimport java.lang.StringBuilder as JStringBuilder
            let sb = JStringBuilder()
            sb.append("Hello").append(", Java")
            println(sb.toString())
            println(sb.length())
            let zyn = StringBuilder()
            zyn.append("Zyn's")
            println(zyn.length)
        """.trimIndent(), "test.zyn", { out.append(it) }, { err.append(it) })
        assertEquals(0, code, "Errors: $err")
        assertEquals("Hello, Java\n11\n5\n", out.toString())
    }
}
