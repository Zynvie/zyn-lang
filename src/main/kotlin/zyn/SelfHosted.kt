package zyn

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * The compiler written in Zyn (compiler/ in the repository), which `zyn build --native` uses to turn programs into C.
 *
 * Its source comes inside Zyn's jar (under /selfhost). The first native build on a machine builds it, with this
 * compiler (NativeCompiler) and Zig, into ~/.zyn/compiler; later builds just run it. SelfHostTest checks that both
 * compilers give the same C for every program in the tests, and that the Zyn-written one compiles itself to the same
 * C again.
 *
 * ZYN_NATIVE_CODEGEN=kotlin (or the zyn.nativeCodegen system property) makes native builds use NativeCompiler instead.
 */
object SelfHosted {
    fun enabled(): Boolean =
        (System.getProperty("zyn.nativeCodegen")?.takeIf { it.isNotBlank() } ?: System.getenv("ZYN_NATIVE_CODEGEN")) != "kotlin"

    private fun resource(path: String): String? = SelfHosted::class.java.getResource("/selfhost/$path")?.readText()

    /** Its source files: path in compiler/src → text. Empty if this Zyn was built without them. */
    fun sources(): Map<String, String> {
        val list = resource("files.txt") ?: return emptyMap()
        return list.lines().filter { it.isNotBlank() }.associateWith { resource("src/$it") ?: return emptyMap() }
    }

    private val exeName = if (File.separatorChar == '\\') "zyn-compiler.exe" else "zyn-compiler"

    /** Where the compiler built from [sources] is kept: it changes whenever they (or the C runtime) do. */
    fun cachedExecutable(sources: Map<String, String>): File {
        val digest = MessageDigest.getInstance("SHA-256")
        fun add(text: String) {
            digest.update(text.toByteArray(Charsets.UTF_8))
            digest.update(0)
        }
        add(ZYN_VERSION)
        for ((name, text) in sources.toSortedMap()) {
            add(name)
            add(text)
        }
        for (name in NativeBuild.RUNTIME_FILES) add(NativeBuild::class.java.getResource("/native/$name")?.readText() ?: "")
        val hash = digest.digest().joinToString("") { "%02x".format(it) }.take(16)
        return File(zynHome(), "compiler/$hash/$exeName")
    }

    /** The compiler, built first if it isn't yet. Returns it, or an explanation of what failed. */
    fun compiler(log: (String) -> Unit): Pair<File?, String?> {
        val sources = sources()
        if (sources["main.zyn"] == null) return null to "This Zyn was built without the source of its native compiler."
        val exe = cachedExecutable(sources)
        if (exe.isFile && exe.canExecute()) return exe to null

        log("Building Zyn's native compiler (only the first time; this takes a little while)...")
        val work = Files.createTempDirectory("zyn-compiler").toFile()
        try {
            val src = File(work, "src")
            for ((name, text) in sources) File(src, name).also { it.parentFile.mkdirs() }.writeText(text)
            val (c, result) = compileToC(sources.getValue("main.zyn"), "main.zyn", ModuleLoader(src))
            if (c == null) return null to "Its source has errors:\n" + result.typeErrors.joinToString("\n\n") { formatError(it, src.resolve("main.zyn").readText(), "main.zyn") }
            val built = File(work, exeName)
            NativeBuild.compile(c, File(work, "build"), built, null, log)?.let { return null to it }
            // Copy, then rename: other builds running at the same time only ever see a whole executable
            exe.parentFile.mkdirs()
            val partial = File(exe.parentFile, "$exeName.${ProcessHandle.current().pid()}.partial")
            built.copyTo(partial, overwrite = true)
            partial.setExecutable(true)
            Files.move(partial.toPath(), exe.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            return exe to null
        } catch (e: ZynError) {
            return null to "Its source has an error: ${e.message}"
        } catch (e: java.io.IOException) {
            return null to "Couldn't save it: ${e.message}"
        } finally {
            work.deleteRecursively()
        }
    }

    /** What the compiler made of a program: its exit code, the C (when it's 0), and its warnings or errors. */
    class Output(val exitCode: Int, val c: String, val errors: String)

    /**
     * Runs [compiler] on [file]. It runs in the file's folder, so imports are found there and error messages name the
     * file as the Kotlin compiler does. With [testMode], the program runs the file's tests.
     */
    fun compileToC(compiler: File, file: File, testMode: Boolean): Output {
        val process = ProcessBuilder(compiler.path, if (testMode) "c-test" else "c", file.name)
            .directory(file.absoluteFile.parentFile).start()
        process.outputStream.close()
        val errText = StringBuilder()
        val errThread = Thread { errText.append(process.errorStream.bufferedReader(Charsets.UTF_8).readText()) }.also { it.start() }
        val c = process.inputStream.bufferedReader(Charsets.UTF_8).readText()
        errThread.join()
        return Output(process.waitFor(), c, errText.toString())
    }
}
