package zyn

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Builds native executables: Zyn → C (NativeCompiler) → Zig's C compiler → an executable.
 *
 * Zig is found as: $ZYN_ZIG, then `zig` on the PATH, then the one Zyn downloaded (ZigDownload), then
 * `python3 -m ziglang` (from `pip install ziglang`). If there's none, Zyn downloads it.
 * Zig can also build for other systems, e.g. a Windows .exe on Linux.
 */
object NativeBuild {
    /** Short names for common targets, and Zig's full names for them. */
    val targets = mapOf(
        "linux" to "x86_64-linux-gnu",
        "linux-arm" to "aarch64-linux-gnu",
        "windows" to "x86_64-windows-gnu",
        "macos" to "x86_64-macos",
        "macos-arm" to "aarch64-macos",
    )

    /** The command that runs Zig, or null if it isn't installed. */
    fun findZig(): List<String>? {
        System.getenv("ZYN_ZIG")?.takeIf { it.isNotBlank() }?.let { return listOf(it) }
        if (works(listOf("zig", "version"))) return listOf("zig")
        ZigDownload.installed()?.let { return listOf(it.path) }
        for (python in listOf("python3", "python")) {
            if (works(listOf(python, "-m", "ziglang", "version"))) return listOf(python, "-m", "ziglang")
        }
        return null
    }

    private fun works(command: List<String>): Boolean = try {
        val p = ProcessBuilder(command).redirectErrorStream(true).start()
        p.inputStream.readBytes()
        p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0
    } catch (e: Exception) {
        false
    }

    const val NO_ZIG = "Native builds need Zig, which compiles the generated C code. Install it with:\n" +
        "    pip install ziglang\n" +
        "or download it from https://ziglang.org/download and put it on your PATH (or set ZYN_ZIG to it)."

    /** Finds Zig, or downloads it (unless ZYN_NO_ZIG_DOWNLOAD is set). Returns the command, or an explanation of what failed. */
    fun zigOrDownload(log: (String) -> Unit): Pair<List<String>?, String?> {
        findZig()?.let { return it to null }
        if (System.getenv("ZYN_NO_ZIG_DOWNLOAD").let { it != null && it != "0" }) return null to NO_ZIG
        return try {
            listOf(ZigDownload.install(log = log).path) to null
        } catch (e: Exception) {
            null to "Couldn't download Zig: ${e.message ?: e}\n\n$NO_ZIG"
        }
    }

    /** Writes the C code and the runtime into [dir], then compiles them to [output]. Returns Zig's output on failure. */
    fun compile(cCode: String, dir: File, output: File, target: String?, log: (String) -> Unit = { System.err.println(it) }): String? {
        val (zig, problem) = zigOrDownload(log)
        if (zig == null) return problem
        dir.mkdirs()
        File(dir, "program.c").writeText(cCode)
        for (name in RUNTIME_FILES) {
            val text = NativeBuild::class.java.getResource("/native/$name")?.readText()
                ?: return "Internal error: the native runtime file $name is missing"
            File(dir, name).writeText(text)
        }
        val command = zig + listOf("cc", "-O2", "-std=gnu11", "-w") +
            (if (target != null) listOf("-target", targets[target] ?: target) else emptyList()) +
            listOf("-o", output.absolutePath, "program.c") + RUNTIME_FILES.filter { it.endsWith(".c") } + listOf("-lm")
        val process = ProcessBuilder(command).directory(dir).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().readText()
        process.waitFor()
        return if (process.exitValue() == 0) null else "The C compiler failed (this is a bug in Zyn):\n$text"
    }

    /** The C runtime, in src/main/resources/native. */
    val RUNTIME_FILES = listOf("zyn.h", "zyn_std.h", "zyn.c", "zyn_values.c", "zyn_std.c", "zyn_gc.c", "zyn_system.c")

    /** True if [target] builds Windows programs, which need the .exe ending. */
    fun isWindows(target: String?) = target != null && (target == "windows" || "windows" in target)
}

/** Compiles a program (and the files it imports) to C. With [testMode], the executable runs the tests. */
fun compileToC(source: String, file: String, loader: ModuleLoader = ModuleLoader(null), testMode: Boolean = false): Pair<String?, CompileResult> {
    val program = Parser(Lexer(source, file = file).tokenize()).parseProgram().onlyTest(loader.onlyTest)
    val prelude = preludeProgram()
    val checker = Checker(loader)
    val errors = checker.check(program, prelude)
    if (errors.isNotEmpty()) return null to CompileResult(null, errors, checker.warnings)
    checkCompilable(checker)
    if (checker.usesJava) {
        val pos = program.filterIsInstance<ImportStmt>().firstOrNull()?.pos
        throw ZynError("Compile error", "Native programs can't use Java classes: build this one for the JVM (zyn build without --native)", pos)
    }
    val c = NativeCompiler(checker, file).compile(programFiles(checker, program, prelude, file), testMode)
    return c to CompileResult(null, emptyList(), checker.warnings)
}

/**
 * Compiles a program to a native executable in a temporary folder, runs it and captures its output.
 * Used to test the native compiler against the interpreter. Returns the exit code (65 for errors before running).
 */
fun runNative(
    source: String,
    file: String,
    output: (String) -> Unit,
    errors: (String) -> Unit,
    loader: ModuleLoader = ModuleLoader(null),
    mode: Mode = Mode.RUN,
    environment: Map<String, String> = emptyMap(),
    programArgs: List<String> = emptyList(),
): Int {
    val sources = { mapOf(file to source) + loader.sources }
    val (c, result) = try {
        compileToC(source, file, loader, mode == Mode.TEST)
    } catch (e: ZynError) {
        errors(formatError(e, sources(), file))
        return 65
    }
    if (c == null) {
        errors(result.typeErrors.joinToString("\n\n") { formatError(it, sources(), file) })
        return 65
    }
    val dir = kotlin.io.path.createTempDirectory("zyn-native").toFile()
    try {
        val exe = File(dir, "program")
        NativeBuild.compile(c, dir, exe, null)?.let { problem ->
            errors(problem)
            return 71
        }
        val process = ProcessBuilder(listOf(exe.absolutePath) + programArgs).also { it.environment().putAll(environment) }.start()
        val out = process.inputStream.bufferedReader(Charsets.UTF_8).readText()
        val err = process.errorStream.bufferedReader(Charsets.UTF_8).readText()
        process.waitFor()
        output(out)
        if (err.isNotEmpty()) errors(err)
        return process.exitValue()
    } finally {
        dir.deleteRecursively()
    }
}
