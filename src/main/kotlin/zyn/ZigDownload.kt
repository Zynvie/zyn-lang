package zyn

import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * Gets Zig for native builds when it isn't installed: Zyn downloads it once, into ~/.zyn/zig (or $ZYN_HOME/zig).
 *
 * The files are the Zig project's official builds as published on PyPI (the `ziglang` package): a zip per
 * system. Zyn pins the version and each file's SHA-256, so what it runs is exactly what it was built with.
 * No Python is needed: the zip is unpacked directly.
 *
 * ZYN_NO_ZIG_DOWNLOAD=1 turns the download off (then Zig has to be installed by hand).
 */
object ZigDownload {
    const val VERSION = "0.13.0"

    class Wheel(val url: String, val sha256: String, val size: Long)

    private val wheels = mapOf(
        "linux-x86_64" to Wheel("https://files.pythonhosted.org/packages/0c/b7/ecfdce6368cc3664d301f7f52db4fe1004aa7da7a12c4a9bf1de534ff6ab/ziglang-0.13.0-py3-none-manylinux_2_12_x86_64.manylinux2010_x86_64.musllinux_1_1_x86_64.whl", "3ce0c9f16547e5d61b32e0d226926e9a2552ef4b91fccf7ab5ea1a623a77824b", 80896325L),
        "linux-aarch64" to Wheel("https://files.pythonhosted.org/packages/b8/d9/d5e808cbfa20d6b566c27f3445fea30b5ec86d7b45dad237fdc7a8754f53/ziglang-0.13.0-py3-none-manylinux_2_17_aarch64.manylinux2014_aarch64.musllinux_1_1_aarch64.whl", "5714a4d46f9246ba6180a0930e23df2bc8bc26e62b5fe0dc798b4afca1903308", 77819666L),
        "macos-x86_64" to Wheel("https://files.pythonhosted.org/packages/4b/38/4f2ef2b1d727d7317b08ef309e52d8c90089272b57d5d940c74524cc4315/ziglang-0.13.0-py3-none-macosx_12_0_x86_64.whl", "d1b00173b8a5bfbaccb255240b8c091bd523c13743178bc248355ec6484fced7", 83910175L),
        "macos-aarch64" to Wheel("https://files.pythonhosted.org/packages/e6/14/3587387c715175ed5bb103c94c0df554fabac5bc97de153e9eec2fa905aa/ziglang-0.13.0-py3-none-macosx_12_0_arm64.whl", "5408ad3a6cb342fb4e4e2351a3725adfcae82eaadebe85fdbbdad9c0ac8b1e24", 81237662L),
        "windows-x86_64" to Wheel("https://files.pythonhosted.org/packages/e0/0c/66f4710aedf5544e15779ff9c6e770322986e15daf9299b1a4df0be19e09/ziglang-0.13.0-py3-none-win_amd64.whl", "b64b2aa936ebbfeecfbb2611df331a5474edebe1246b98c2f56d6ae4d58b71fc", 80418705L),
    )

    private val isWindows = System.getProperty("os.name").lowercase().startsWith("windows")

    /** This computer's system, like linux-x86_64, or null if Zyn has no Zig for it. */
    fun platform(): String? {
        val os = System.getProperty("os.name").lowercase()
        val arch = when (System.getProperty("os.arch").lowercase()) {
            "amd64", "x86_64" -> "x86_64"
            "aarch64", "arm64" -> "aarch64"
            else -> return null
        }
        val name = when {
            os.startsWith("linux") -> "linux"
            os.startsWith("mac") || os.startsWith("darwin") -> "macos"
            os.startsWith("windows") -> "windows"
            else -> return null
        }
        return "$name-$arch".takeIf { it in wheels }
    }

    /** Where Zyn keeps its own Zig. */
    fun home(): File = File(zynHome(), "zig/$VERSION")

    /** The Zig executable in [dir], if it's been downloaded there. */
    fun installed(dir: File = home()): File? = File(dir, "ziglang/" + if (isWindows) "zig.exe" else "zig").takeIf { it.isFile }

    /**
     * Downloads and unpacks Zig into [dir] (if it isn't there yet). Returns the executable, or throws an
     * exception that says what went wrong. [log] tells the user what's happening.
     */
    fun install(dir: File = home(), log: (String) -> Unit): File {
        installed(dir)?.let { return it }
        val system = platform() ?: throw IllegalStateException("Zyn can't download Zig for this system (${System.getProperty("os.name")} ${System.getProperty("os.arch")})")
        val wheel = wheels.getValue(system)
        log("Native builds need Zig, which isn't installed. Downloading Zig $VERSION for $system (${wheel.size / 1_000_000} MB), once, to ${dir.path} ...")

        dir.parentFile.mkdirs()
        val partial = File(dir.parentFile, "${dir.name}.download")
        partial.deleteRecursively()
        val zip = File(dir.parentFile, "${dir.name}.zip")
        try {
            // Download, checking the file is the one Zyn was built with
            val client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
            val response = client.send(HttpRequest.newBuilder(URI(wheel.url)).GET().build(), HttpResponse.BodyHandlers.ofInputStream())
            if (response.statusCode() != 200) throw IllegalStateException("The download failed (HTTP ${response.statusCode()} from ${URI(wheel.url).host})")
            val digest = MessageDigest.getInstance("SHA-256")
            response.body().use { input ->
                zip.outputStream().use { out ->
                    val buffer = ByteArray(1 shl 16)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        digest.update(buffer, 0, n)
                        out.write(buffer, 0, n)
                    }
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (actual != wheel.sha256) throw IllegalStateException("The downloaded file isn't the expected one (its SHA-256 is $actual)")

            // Unpack the ziglang folder
            ZipInputStream(zip.inputStream().buffered()).use { z ->
                while (true) {
                    val entry = z.nextEntry ?: break
                    if (!entry.name.startsWith("ziglang/") || entry.isDirectory) continue
                    val target = File(partial, entry.name).canonicalFile
                    if (!target.path.startsWith(partial.canonicalPath + File.separator)) continue // stays inside the folder
                    target.parentFile.mkdirs()
                    target.outputStream().use { z.copyTo(it) }
                }
            }
            val exe = File(partial, "ziglang/" + if (isWindows) "zig.exe" else "zig")
            if (!exe.isFile) throw IllegalStateException("The download has no Zig executable")
            exe.setExecutable(true)
            dir.deleteRecursively()
            if (!partial.renameTo(dir)) throw IllegalStateException("Couldn't move Zig to ${dir.path}")
        } finally {
            zip.delete()
            partial.deleteRecursively()
        }
        log("Zig $VERSION is ready.")
        return installed(dir)!!
    }
}

/** Where Zyn keeps what it downloads: ~/.zyn, or $ZYN_HOME (or the zyn.home system property, for tests). */
fun zynHome(): File = File(
    System.getProperty("zyn.home")?.takeIf { it.isNotBlank() }
        ?: System.getenv("ZYN_HOME")?.takeIf { it.isNotBlank() }
        ?: File(System.getProperty("user.home"), ".zyn").path,
)
