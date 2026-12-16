package zyn

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Projects (build.zyn) and their dependencies. Maven dependencies come from a small repository the tests
 * write to disk (file:// URLs), so nothing is downloaded.
 */
class ProjectTest {
    private val tmp = kotlin.io.path.createTempDirectory("zyn-project").toFile()
    private val repo = File(tmp, "repo")
    private val savedHome = System.getProperty("zyn.home")
    private val savedDir = currentDir

    init {
        System.setProperty("zyn.home", File(tmp, "home").path)
    }

    @AfterTest
    fun cleanUp() {
        if (savedHome == null) System.clearProperty("zyn.home") else System.setProperty("zyn.home", savedHome)
        currentDir = savedDir
        tmp.deleteRecursively()
    }

    // ---- A fake Maven repository ----------------------------------------------------------

    private class Dep(val coords: String, val scope: String? = null, val optional: Boolean = false)

    /** Puts group:artifact:version in the repository: a POM, and a jar with [files] (and a marker file). */
    private fun publish(
        coords: String,
        deps: List<Dep> = emptyList(),
        files: Map<String, ByteArray> = emptyMap(),
        parent: String? = null,
        extraPom: String = "",
        packaging: String = "jar",
    ) {
        val (g, a, v) = coords.split(':')
        val dir = File(repo, "${g.replace('.', '/')}/$a/$v").also { it.mkdirs() }
        val depsXml = deps.joinToString("\n") { d ->
            val parts = d.coords.split(':')
            "<dependency><groupId>${parts[0]}</groupId><artifactId>${parts[1]}</artifactId>" +
                (parts.getOrNull(2)?.let { "<version>$it</version>" } ?: "") +
                (d.scope?.let { "<scope>$it</scope>" } ?: "") + (if (d.optional) "<optional>true</optional>" else "") + "</dependency>"
        }
        val parentXml = parent?.split(':')?.let { "<parent><groupId>${it[0]}</groupId><artifactId>${it[1]}</artifactId><version>${it[2]}</version></parent>" } ?: ""
        File(dir, "$a-$v.pom").writeText(
            """<?xml version="1.0" encoding="UTF-8"?>
            <project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>$parentXml
            <groupId>$g</groupId><artifactId>$a</artifactId><version>$v</version><packaging>$packaging</packaging>
            $extraPom<dependencies>$depsXml</dependencies></project>""",
        )
        if (packaging == "jar") {
            JarOutputStream(File(dir, "$a-$v.jar").outputStream()).use { jar ->
                for ((path, bytes) in files + ("markers/$a-$v.txt" to "$a $v".toByteArray())) {
                    jar.putNextEntry(JarEntry(path))
                    jar.write(bytes)
                    jar.closeEntry()
                }
            }
        }
        // The artifact's version list, which version ranges and "1.+" read
        val versions = dir.parentFile.listFiles()!!.filter { it.isDirectory }.map { it.name }
        File(dir.parentFile, "maven-metadata.xml").writeText(
            "<metadata><groupId>$g</groupId><artifactId>$a</artifactId><versioning><versions>" +
                versions.joinToString("") { "<version>$it</version>" } + "</versions></versioning></metadata>",
        )
    }

    /** A Java class compiled into class files: name → bytes. */
    private fun javaClass(name: String, source: String): Map<String, ByteArray> {
        val src = File(tmp, "javasrc/${name.replace('.', '/')}.java").also { it.parentFile.mkdirs(); it.writeText(source) }
        val out = File(tmp, "javaout").also { it.mkdirs() }
        val javac = javax.tools.ToolProvider.getSystemJavaCompiler()
        assertEquals(0, javac.run(null, null, null, "-d", out.path, src.path), "javac failed")
        return out.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }
            .associate { it.relativeTo(out).invariantSeparatorsPath to it.readBytes() }
            .also { out.deleteRecursively() }
    }

    private val repoUrl get() = repo.toURI().toString()

    private fun project(buildFile: String, main: String? = null, name: String = "app"): File {
        val dir = File(tmp, name).also { it.mkdirs() }
        File(dir, "build.zyn").writeText(buildFile.trimIndent())
        if (main != null) File(dir, "src/main.zyn").also { it.parentFile.mkdirs() }.writeText(main.trimIndent())
        return dir
    }

    private fun markers(files: List<File>) = files.map { f ->
        JarFile(f).use { j -> j.entries().toList().first { it.name.startsWith("markers/") }.name.removePrefix("markers/").removeSuffix(".txt").replace('-', ' ') }
    }.sorted()

    /** Runs a zyn command in [dir]: (exit code, stdout, stderr). */
    private fun cli(dir: File, vararg args: String): Triple<Int, String, String> {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val (savedOut, savedErr) = System.out to System.err
        System.setOut(PrintStream(out, true, Charsets.UTF_8))
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
        currentDir = dir
        val code = try {
            runCli(args.toList())
        } finally {
            System.setOut(savedOut)
            System.setErr(savedErr)
            currentDir = savedDir
        }
        return Triple(code, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    // ---- build.zyn --------------------------------------------------------------------------

    @Test
    fun `reading a build file`() {
        val p = Project.read(File(tmp, "my-tool"), """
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
        """.trimIndent())
        assertEquals("tool", p.name)
        assertEquals("2.4.0", p.version)
        assertEquals("src/main.zyn", p.main)
        assertEquals(listOf("https://repo.example.com/maven2/"), p.repositories.map { it.url })
        assertEquals("com.google.code.gson:gson:2.11.0", p.dependencies[0].coordinates.toString())
        assertEquals(DependencyKind.COMPILE_ONLY, p.dependencies[1].kind)
        assertEquals("sources", p.dependencies[1].coordinates!!.classifier)
        assertEquals(listOf("libs/a.jar", "libs/b/*"), p.dependencies[2].files)

        // Defaults: the folder's name, Maven Central
        val d = Project.read(File(tmp, "my-tool"), "")
        assertEquals("my-tool", d.name)
        assertEquals("0.1.0", d.version)
        assertEquals(listOf(MAVEN_CENTRAL), d.repositories)
    }

    @Test
    fun `mistakes in a build file`() {
        fun error(text: String): String = assertFailsWith<ZynError> { Project.read(tmp, text) }.message
        assertEquals("Unknown project property 'nmae'. Did you mean 'name'?", error("project {\n  nmae = \"x\"\n}"))
        assertEquals("Unknown block 'dependecies'. Did you mean 'dependencies'?", error("dependecies {\n}"))
        assertContains(error("dependencies {\n  implemntation(\"a:b:1\")\n}"), "Did you mean 'implementation'?")
        assertContains(error("dependencies {\n  implementation(\"gson\")\n}"), "isn't a Maven dependency")
        assertContains(error("var v = \"1\""), "Use 'let'")
        assertContains(error("println(\"hi\")"), "Unknown block 'println'")
        assertContains(error("repositories {\n  maven(\"repo.example.com\")\n}"), "isn't a repository URL")
        assertContains(error("project {\n  name = 3\n}"), "name must be a string")
        assertContains(error("project {\n  name = \"a\"\n}\nproject {\n}"), "already a 'project' block")
        assertContains(error("dependencies {\n  implementation(\"a:b:{nope}\")\n}"), "Unknown value 'nope'")
        assertContains(error("fn f() {}"), "can only have 'let's and the blocks")
        val pos = assertFailsWith<ZynError> { Project.read(tmp, "project {\n  version = \"1\"\n  oops = \"x\"\n}") }.pos!!
        assertEquals(3 to 3, pos.line to pos.col)
    }

    // ---- Maven dependencies ---------------------------------------------------------------------

    private fun publishLibraries() {
        publish("org.demo:b:1.0")
        publish("org.demo:b:2.0")
        publish("org.demo:c:1.0")
        publish("org.demo:t:1.0")
        publish("org.demo:o:1.0")
        publish("org.demo:f:1.0")
        // a depends on b (compile), c (runtime), t (test: not passed on) and o (optional: not passed on)
        publish("org.demo:a:1.0", listOf(Dep("org.demo:b:1.0"), Dep("org.demo:c:1.0", "runtime"), Dep("org.demo:t:1.0", "test"), Dep("org.demo:o:1.0", optional = true)))
        // d → e → b:2.0, farther away than a → b:1.0: the nearest version wins
        publish("org.demo:e:1.0", listOf(Dep("org.demo:b:2.0")))
        publish("org.demo:d:1.0", listOf(Dep("org.demo:e:1.0")))
        publish("org.demo:api:1.0", listOf(Dep("org.demo:f:1.0")))
        // A parent POM with a property and a managed version
        publish("org.demo:parent:1.0", packaging = "pom", extraPom = "<properties><fVersion>1.0</fVersion></properties>" +
            "<dependencyManagement><dependencies><dependency><groupId>org.demo</groupId><artifactId>f</artifactId><version>\${fVersion}</version></dependency></dependencies></dependencyManagement>")
        publish("org.demo:child:1.0", listOf(Dep("org.demo:f")), parent = "org.demo:parent:1.0")
    }

    @Test
    fun `transitive dependencies, scopes and version conflicts`() {
        publishLibraries()
        val dir = project("""
            repositories {
                maven("$repoUrl")
            }
            dependencies {
                implementation("org.demo:a:1.0")
                implementation("org.demo:d:1.0")
                compileOnly("org.demo:api:1.0")
            }
        """)
        val cp = Dependencies.classpaths(Project.load(dir))
        assertEquals(listOf("a 1.0", "api 1.0", "b 1.0", "d 1.0", "e 1.0", "f 1.0"), markers(cp.compile))
        assertEquals(listOf("a 1.0", "b 1.0", "c 1.0", "d 1.0", "e 1.0"), markers(cp.runtime))
        assertEquals(listOf("a 1.0", "api 1.0", "b 1.0", "c 1.0", "d 1.0", "e 1.0", "f 1.0"), markers(cp.test))
        assertTrue(cp.runtime.all { it.path.startsWith(File(tmp, "home/maven").path) })
    }

    @Test
    fun `parent POMs and managed versions`() {
        publishLibraries()
        val dir = project("""
            repositories {
                maven("$repoUrl")
            }
            dependencies {
                implementation("org.demo:child:1.0")
            }
        """)
        assertEquals(listOf("child 1.0", "f 1.0"), markers(Dependencies.classpaths(Project.load(dir)).runtime))
    }

    @Test
    fun `zyn lock keeps the versions, and works without the repository`() {
        publishLibraries()
        val dir = project("""
            repositories {
                maven("$repoUrl")
            }
            dependencies {
                implementation("org.demo:a:1.0")
            }
        """)
        val project = Project.load(dir)
        val log = mutableListOf<String>()
        Dependencies.classpaths(project) { log += it }
        assertTrue(log.any { "Resolving" in it }, log.toString())
        val lock = Lock.read(project.lockFile)
        assertNotNull(lock)
        assertEquals(listOf("org.demo:a:jar:1.0", "org.demo:b:jar:1.0", "org.demo:c:jar:1.0"), lock.artifacts.map { it.id })

        // With the lock up to date, nothing is resolved: it works even when the repository is gone
        repo.deleteRecursively()
        log.clear()
        assertEquals(listOf("a 1.0", "b 1.0", "c 1.0"), markers(Dependencies.classpaths(project) { log += it }.runtime))
        assertEquals(emptyList(), log)

        // When build.zyn changes, the dependencies are resolved again
        File(dir, "build.zyn").writeText(File(dir, "build.zyn").readText().replace("org.demo:a:1.0", "org.demo:a:1.0\")\n    implementation(\"org.demo:d:1.0"))
        val e = assertFailsWith<ZynError> { Dependencies.classpaths(Project.load(dir)) }
        assertEquals("Dependency error", e.kind)
    }

    @Test
    fun `locked jars are downloaded again, and checked`() {
        publishLibraries()
        val dir = project("""
            repositories {
                maven("$repoUrl")
            }
            dependencies {
                implementation("org.demo:b:1.0")
            }
        """)
        Dependencies.classpaths(Project.load(dir))
        // A new computer: the cache is empty, so the locked jar is downloaded
        File(tmp, "home").deleteRecursively()
        val log = mutableListOf<String>()
        assertEquals(listOf("b 1.0"), markers(Dependencies.classpaths(Project.load(dir)) { log += it }.runtime))
        assertTrue(log.any { "Downloading 1 locked library" in it }, log.toString())
        // ... and if the repository's jar changed since it was locked, that's an error
        File(tmp, "home").deleteRecursively()
        publish("org.demo:b:1.0", files = mapOf("extra.txt" to "changed".toByteArray()))
        val e = assertFailsWith<ZynError> { Dependencies.classpaths(Project.load(dir)) }
        assertContains(e.message, "SHA-256 differs")
    }

    @Test
    fun `Gradle-style + versions pick the newest match, and are locked`() {
        for (v in listOf("1.9", "1.10", "1.10.build.2-stable", "2.0", "26.3.build.99-stable", "26.3.build.273-stable", "26.3-pre-2.build.0-alpha")) publish("org.demo:v:$v")
        fun runtimeOf(version: String): List<String> {
            val dir = project("""
                repositories {
                    maven("$repoUrl")
                }
                dependencies {
                    implementation("org.demo:v:$version")
                }
            """, name = "plus-${version.replace('+', 'P')}")
            return markers(Dependencies.classpaths(Project.load(dir)).runtime)
        }
        assertEquals(listOf("v 26.3.build.273 stable"), runtimeOf("26.3.build.+"))
        assertEquals(listOf("v 1.10.build.2 stable"), runtimeOf("1.+"))
        assertEquals(listOf("v 2.0"), runtimeOf("2.+"))
        val e = assertFailsWith<ZynError> { runtimeOf("3.+") }
        assertContains(e.message, "No version of org.demo:v starts with '3.'")

        // The version found is locked: a newer one appearing changes nothing until zyn deps --update
        val dir = File(tmp, "plus-26.3.build.P")
        publish("org.demo:v:26.3.build.300-stable")
        assertEquals(listOf("v 26.3.build.273 stable"), markers(Dependencies.classpaths(Project.load(dir)).runtime))
        assertEquals(listOf("v 26.3.build.300 stable"), markers(Dependencies.classpaths(Project.load(dir), update = true).runtime))
    }

    @Test
    fun `a library made for a newer Java says so`() {
        // A class file marked as made for the Java after the one running this test
        val newer = Runtime.version().feature() + 1
        val classes = javaClass("demo.future.Thing", "package demo.future;\npublic class Thing {}\n")
            .mapValues { (_, bytes) -> bytes.copyOf().also { it[6] = 0; it[7] = (newer + 44).toByte() } }
        val dir = project("dependencies {\n    implementation(files(\"libs/future.jar\"))\n}", "jimport demo.future.Thing\nprintln(Thing())")
        File(dir, "libs").mkdirs()
        JarOutputStream(File(dir, "libs/future.jar").outputStream()).use { jar ->
            for ((path, bytes) in classes) { jar.putNextEntry(JarEntry(path)); jar.write(bytes); jar.closeEntry() }
        }
        val (code, _, err) = cli(dir, "run")
        assertEquals(65, code)
        assertContains(err, "The Java class demo.future.Thing needs Java $newer, but Zyn is running on Java ${newer - 1}")
    }

    @Test
    fun `a dependency that doesn't exist`() {
        publishLibraries()
        val dir = project("""
            repositories {
                maven("$repoUrl")
            }
            dependencies {
                implementation("org.demo:a:1.0")
                implementation("org.demo:nope:9.9")
            }
        """)
        val e = assertFailsWith<ZynError> { Dependencies.classpaths(Project.load(dir)) }
        assertContains(e.message, "org.demo:nope")
        assertEquals(6, e.pos!!.line)
        assertFalse(File(dir, "zyn.lock").exists())
    }

    // ---- The commands ---------------------------------------------------------------------------

    private fun greetingLibrary() {
        publish("org.demo:greet:1.0", files = javaClass("demo.lib.Greeting", """
            package demo.lib;
            public class Greeting {
                public static String hello(String name) { return "Hello from Java, " + name + "!"; }
            }
        """.trimIndent()) + ("META-INF/services/demo.Plugin" to "demo.lib.One\n".toByteArray()) + ("META-INF/LIB.SF" to "signed".toByteArray()))
        publish("org.demo:other:1.0", files = mapOf("META-INF/services/demo.Plugin" to "demo.other.Two\n".toByteArray()))
        publish("org.demo:server:1.0")
    }

    @Test
    fun `run, test and build a project`() {
        greetingLibrary()
        val dir = project("""
            project {
                name = "greeter"
                version = "1.2.0"
            }
            repositories {
                maven("$repoUrl")
            }
            dependencies {
                implementation("org.demo:greet:1.0")
                implementation("org.demo:other:1.0")
                compileOnly("org.demo:server:1.0")
            }
        """, """
            jimport demo.lib.Greeting
            import util.names.{everyone}

            fn main(args: List<String>) {
                println(Greeting.hello("{everyone()} {args}"))
            }
        """)
        File(dir, "src/util/names.zyn").also { it.parentFile.mkdirs() }.writeText("fn everyone(): String = \"all\"\n\ntest \"names\" {\n    assertEq(everyone(), \"all\")\n}\n")
        File(dir, "resources/config.txt").also { it.parentFile.mkdirs() }.writeText("x")

        val (code, out, err) = cli(dir, "run", "a", "b")
        assertEquals(0, code, err)
        assertEquals("Hello from Java, all [a, b]!\n", out)
        assertTrue(File(dir, "zyn.lock").isFile)

        // From a folder inside the project, too
        val (code2, out2, _) = cli(File(dir, "src/util"), "run", "--", "--x")
        assertEquals(0, code2)
        assertEquals("Hello from Java, all [--x]!\n", out2)

        val (testCode, testOut, testErr) = cli(dir, "test")
        assertEquals(0, testCode, testErr)
        assertContains(testOut, "Running 1 test in src/util/names.zyn")
        assertContains(testOut, "1 passed, 0 failed")

        val (buildCode, buildOut, buildErr) = cli(dir, "build")
        assertEquals(0, buildCode, buildErr)
        assertContains(buildOut, "Built build/greeter-1.2.0.jar (with 2 libraries inside)")
        val jar = File(dir, "build/greeter-1.2.0.jar")
        JarFile(jar).use { j ->
            val names = j.entries().toList().map { it.name }
            assertTrue("demo/lib/Greeting.class" in names && "config.txt" in names && "zyn/runtime/Zyn.class" in names, names.toString())
            assertFalse("META-INF/LIB.SF" in names)
            assertFalse(names.any { it.startsWith("markers/server") }, "compileOnly libraries aren't bundled")
            assertEquals("demo.lib.One\ndemo.other.Two\n", j.getInputStream(j.getEntry("META-INF/services/demo.Plugin")).readBytes().toString(Charsets.UTF_8))
        }
        val java = File(System.getProperty("java.home"), "bin/java").path
        val p = ProcessBuilder(java, "-jar", jar.path, "x").redirectErrorStream(true).start()
        assertEquals("Hello from Java, all [x]!", p.inputStream.readBytes().toString(Charsets.UTF_8).lines().first { it.startsWith("Hello") })
        assertEquals(0, p.waitFor())

        // Another file of the project builds to build/<file>.jar, with the project's libraries
        File(dir, "src/tool.zyn").writeText("jimport demo.lib.Greeting\nprintln(Greeting.hello(\"tool\"))\n")
        val (toolCode, toolOut, toolErr) = cli(dir, "build", File(dir, "src/tool.zyn").path)
        assertEquals(0, toolCode, toolErr)
        assertContains(toolOut, "Built build/tool.jar")
    }

    @Test
    fun `a project's classes are in its package`() {
        val dir = project("""
            project {
                name = "hello-zyn"
            }
        """, """
            import pets.dogs.{Dog}
            class Plugin
            println(Dog("Rex").name)
        """)
        File(dir, "src/pets/dogs.zyn").also { it.parentFile.mkdirs() }.writeText("class Dog(let name: String)\n")
        val (code, _, err) = cli(dir, "build")
        assertEquals(0, code, err)
        JarFile(File(dir, "build/hello-zyn-0.1.0.jar")).use { j ->
            val names = j.entries().toList().map { it.name }
            for (c in listOf("Plugin", "MainZyn", "ZynPrelude", "pets/Dog", "pets/DogsZyn")) {
                assertTrue("zynproject/hello_zyn/$c.class" in names, "$c: $names")
            }
            assertEquals("zynproject.hello_zyn.MainZyn", j.manifest.mainAttributes.getValue("Main-Class"))
        }
        // group replaces "zynproject"; names that aren't Java names are made into ones
        assertEquals("dev/emir/hello_zyn", Project.read(dir, "project {\n    name = \"hello-zyn\"\n    group = \"dev.emir\"\n}").jvmPackage)
        assertEquals("zynproject/_2d_game", Project.read(dir, "project {\n    name = \"2D-Game\"\n}").jvmPackage)
        assertEquals("zynproject/class_", Project.read(dir, "project {\n    name = \"class\"\n}").jvmPackage)
        assertContains(assertFailsWith<ZynError> { Project.read(dir, "project {\n    group = \"dev.my-name\"\n}") }.message, "Java package")
    }

    @Test
    fun `local jars with files`() {
        greetingLibrary()
        val lib = File(repo, "org/demo/greet/1.0/greet-1.0.jar")
        val dir = project("""
            dependencies {
                implementation(files("libs/*"))
            }
        """, """
            jimport demo.lib.Greeting
            println(Greeting.hello("files"))
        """)
        lib.copyTo(File(dir, "libs/greet.jar"))
        val (code, out, err) = cli(dir, "run")
        assertEquals(0, code, err)
        assertEquals("Hello from Java, files!\n", out)
        assertFalse(File(dir, "zyn.lock").exists())
    }

    @Test
    fun `zyn init makes a project that runs`() {
        val (code, out, _) = cli(tmp, "init", "fresh")
        assertEquals(0, code)
        assertContains(out, "Made the project 'fresh'")
        val dir = File(tmp, "fresh")
        assertTrue(File(dir, "build.zyn").isFile && File(dir, "src/main.zyn").isFile)
        assertEquals("build/\n", File(dir, ".gitignore").readText())
        assertEquals(Triple(0, "Hello, fresh!\n", ""), cli(dir, "run"))
        assertEquals(0, cli(dir, "test").first)
        assertEquals(73, cli(tmp, "init", "fresh").first)
    }

    @Test
    fun `without a project`() {
        val (code, _, err) = cli(tmp, "run")
        assertEquals(64, code)
        assertContains(err, "there's no build.zyn here")
        // A single file works as it always has
        File(tmp, "solo.zyn").writeText("println(\"solo\")")
        assertEquals(Triple(0, "solo\n", ""), cli(tmp, "run", File(tmp, "solo.zyn").path))
    }

    @Test
    fun `errors in build zyn stop the command`() {
        val dir = project("dependencies {\n    implemntation(\"a:b:1\")\n}", "println(1)")
        val (code, _, err) = cli(dir, "run")
        assertEquals(65, code)
        assertContains(err, "Build file error: Unknown function 'implemntation' in 'dependencies { }'. Did you mean 'implementation'?")
        assertContains(err, "--> build.zyn:2:5")
    }

    @Test
    fun `zyn deps shows the tree`() {
        publishLibraries()
        val dir = project("""
            repositories {
                maven("$repoUrl")
            }
            dependencies {
                implementation("org.demo:a:1.0")
                compileOnly("org.demo:api:1.0")
            }
        """)
        val (code, out, err) = cli(dir, "deps")
        assertEquals(0, code, err)
        assertEquals(
            """
            implementation: compiled against, used when running, and bundled in the jar
            \--- org.demo:a:1.0
                 +--- org.demo:b:1.0
                 \--- org.demo:c:1.0

            compileOnly: compiled against, but not bundled: whatever runs the program provides it
            \--- org.demo:api:1.0
                 \--- org.demo:f:1.0
            """.trimIndent() + "\n",
            out,
        )
    }

    // ---- The language server ------------------------------------------------------------------

    @Suppress("UNCHECKED_CAST")
    private class Editor(root: File) {
        val sent = mutableListOf<Map<String, Any?>>()
        val server = LanguageServer { synchronized(sent) { sent += it } }
        private var id = 1

        init {
            request("initialize", mapOf("rootUri" to root.toURI().toString()))
        }

        fun uri(f: File) = f.toPath().toAbsolutePath().normalize().toUri().toString()

        fun request(method: String, params: Map<String, Any?>): Any? {
            val n = id++
            server.handle(mapOf("jsonrpc" to "2.0", "id" to n, "method" to method, "params" to params))
            return synchronized(sent) { sent.last { it["id"] == n } }["result"]
        }

        fun notify(method: String, params: Map<String, Any?>) = server.handle(mapOf("jsonrpc" to "2.0", "method" to method, "params" to params))

        fun open(f: File, text: String = f.readText()) =
            notify("textDocument/didOpen", mapOf("textDocument" to mapOf("uri" to uri(f), "languageId" to "zyn", "version" to 1, "text" to text)))

        fun change(f: File, text: String) =
            notify("textDocument/didChange", mapOf("textDocument" to mapOf("uri" to uri(f), "version" to 2), "contentChanges" to listOf(mapOf("text" to text))))

        fun save(f: File) = notify("textDocument/didSave", mapOf("textDocument" to mapOf("uri" to uri(f))))

        /** The messages of the latest diagnostics for [f]. */
        fun problems(f: File): List<String> = synchronized(sent) {
            val params = sent.last { it["method"] == "textDocument/publishDiagnostics" && (it["params"] as Map<String, Any?>)["uri"] == uri(f) }["params"] as Map<String, Any?>
            (params["diagnostics"] as List<Map<String, Any?>>).map { it["message"] as String }
        }

        fun completion(f: File, line: Int, character: Int): List<String> =
            (request("textDocument/completion", mapOf("textDocument" to mapOf("uri" to uri(f)), "position" to mapOf("line" to line, "character" to character))) as List<Map<String, Any?>>)
                .map { it["label"] as String }
    }

    @Test
    fun `the language server uses the project's libraries`() {
        greetingLibrary()
        val dir = project("""
            repositories {
                maven("$repoUrl")
            }
            dependencies {
                implementation("org.demo:greet:1.0")
            }
        """, """
            jimport demo.lib.Greeting
            import util.names.{everyone}
            println(Greeting.hello(everyone()))
        """)
        File(dir, "src/util/names.zyn").also { it.parentFile.mkdirs() }.writeText("fn everyone(): String = \"all\"\n")
        val main = File(dir, "src/main.zyn")
        val editor = Editor(dir)
        editor.open(main)
        // The library is resolved in the background; then the file is checked again
        editor.server.awaitBackground()
        assertEquals(emptyList(), editor.problems(main))
        editor.change(main, "jimport demo.lib.Greeting\nprintln(Greeting.helo(\"x\"))")
        assertContains(editor.problems(main).single(), "Greeting has no static method 'helo'")
    }

    @Test
    fun `build zyn in the editor`() {
        val dir = project("project {\n    name = \"x\"\n}\n", "println(1)")
        val build = File(dir, "build.zyn")
        val editor = Editor(dir)
        editor.open(build)
        assertEquals(emptyList(), editor.problems(build))
        editor.change(build, "project {\n    nmae = \"x\"\n}\n")
        assertEquals(listOf("Build file error: Unknown project property 'nmae'. Did you mean 'name'?"), editor.problems(build))
        // Completion knows what each block can have
        editor.change(build, "project {\n    \n}\ndependencies {\n    \n}\n")
        assertTrue("version" in editor.completion(build, 1, 4))
        assertTrue("compileOnly" in editor.completion(build, 4, 4))
        assertTrue("repositories" in editor.completion(build, 6, 0))

        // Saving a build.zyn with a dependency that can't be found shows the problem there
        val main = File(dir, "src/main.zyn")
        editor.open(main)
        val broken = "repositories {\n    maven(\"$repoUrl\")\n}\ndependencies {\n    implementation(\"org.demo:nope:1.0\")\n}\n"
        build.writeText(broken)
        editor.change(build, broken)
        editor.save(build)
        editor.server.awaitBackground()
        assertContains(editor.problems(build).single(), "org.demo:nope")
    }

    // ---- zyn fmt ----------------------------------------------------------------------------

    @Test
    fun `zyn fmt formats a project's files, or the files it's given`() {
        val dir = project("project {\n  name=\"app\"\n}", "fn main() {\nprintln(1+2)\n}")
        File(dir, "src/util.zyn").writeText("fn twice(x:Int):Int = x*2\n")
        File(dir, "src/broken.zyn").writeText("let x = (1 +\n")
        File(dir, "notes.zyn").writeText("let  outside = 1\n") // not in src/: not part of the project

        // --check lists the files that would change, and changes nothing
        val (checkCode, checkOut, checkErr) = cli(dir, "fmt", "--check")
        assertEquals(1, checkCode)
        assertEquals(setOf("build.zyn", "src/main.zyn", "src/util.zyn"), checkOut.lines().filter { it.isNotBlank() }.map { it.replace('\\', '/') }.toSet())
        assertContains(checkErr, "src/broken.zyn: not formatted, it has a syntax error (line 2)".replace('/', File.separatorChar))
        assertEquals("fn twice(x:Int):Int = x*2\n", File(dir, "src/util.zyn").readText())

        // Without --check it formats them (and still skips the broken one, which makes the exit code 65)
        assertEquals(65, cli(dir, "fmt").first)
        assertEquals("project {\n    name = \"app\"\n}\n", File(dir, "build.zyn").readText())
        assertEquals("fn main() {\n    println(1 + 2)\n}\n", File(dir, "src/main.zyn").readText())
        assertEquals("fn twice(x: Int): Int = x * 2\n", File(dir, "src/util.zyn").readText())
        assertEquals("let  outside = 1\n", File(dir, "notes.zyn").readText())
        File(dir, "src/broken.zyn").delete()
        assertEquals(0, cli(dir, "fmt", "--check").first)

        // Files (or folders) named on the command line
        assertEquals(0, cli(dir, "fmt", "notes.zyn").first)
        assertEquals("let outside = 1\n", File(dir, "notes.zyn").readText())
        assertEquals(66, cli(dir, "fmt", "missing.zyn").first)
    }
}
