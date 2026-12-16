package zyn

import java.io.File
import java.util.jar.JarFile
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Java interop: using JDK classes, and a small Java library (src/test/resources/javalib) that the test
 * compiles with javac. Programs that use Java run through the JVM compiler, also with `zyn run`.
 */
class JavaTest {
    private class Outcome(val code: Int, val out: String, val err: String)

    /** The test library, compiled once. */
    private val library: File by lazy {
        val out = kotlin.io.path.createTempDirectory("zyn-javalib").toFile()
        val sources = File("src/test/resources/javalib").walkTopDown().filter { it.name.endsWith(".java") }.map { it.path }.toList()
        val javac = javax.tools.ToolProvider.getSystemJavaCompiler()
        assertEquals(0, javac.run(null, null, null, *(listOf("-d", out.path) + sources).toTypedArray()), "javac failed")
        out
    }

    private fun run(source: String, mode: Mode = Mode.RUN): Outcome {
        val out = StringBuilder()
        val err = StringBuilder()
        val code = Zyn.run(source.trimIndent(), "app.zyn", { out.append(it) }, { err.append(it) }, mode, ModuleLoader(null, classpath = listOf(library)))
        return Outcome(code, out.toString(), err.toString())
    }

    private fun ok(source: String): String {
        val r = run(source)
        assertEquals(0, r.code, "Program failed:\n${r.err}")
        return r.out
    }

    private fun typeError(source: String): String {
        val r = run(source)
        assertEquals(65, r.code, "Expected an error before running, but got exit code ${r.code}:\n${r.out}${r.err}")
        return r.err
    }

    @Test
    fun `JDK classes`() {
        val out = ok("""
            jimport java.util.{Random, ArrayList, HashMap, UUID}
            jimport java.lang.{Math, Integer, StringBuilder as JStringBuilder, Thread}
            jimport java.util.function.Function

            println(Random(42).nextInt(100) == Random(42).nextInt(100))
            println(Math.max(3, 7))
            println(Math.abs(-2.5))
            println(Integer.MAX_VALUE)
            println(Integer.parseInt("123") + 1)
            let sb = JStringBuilder()
            sb.append("Hello").append(", ").append(42).append('!')
            println(sb.toString())
            println(sb.length())
            let list = ArrayList<String>()
            list.add("b")
            list.add("a")
            list.sort { a, b -> if a < b { -1 } else if a > b { 1 } else { 0 } }
            println(list)
            let m = HashMap<String, Int>()
            m.put("x", 1)
            let found: Int? = m.get("x")
            let missing: Int? = m.get("nope")
            println("{found} {missing} {m.getOrDefault("y", 7)}")
            println(UUID.fromString("123e4567-e89b-12d3-a456-426614174000").toString().length)
            let t = Thread { println("in a thread") }
            t.start()
            t.join()
            fn twice(f: Function<Int, Int>, x: Int): Int = f.apply(f.apply(x))
            println(twice({ x -> x * 3 }, 2))
            println(list.stream().map { it.uppercase() }.toList())
        """)
        assertEquals("true\n7\n2.5\n2147483647\n124\nHello, 42!\n10\n[a, b]\n1 null 7\n36\nin a thread\n18\n[A, B]\n", out)
    }

    private val library1 = """
        jimport demo.{Greeter, Shape, Event, Handler, Priority, Listen, Bus}

        class LoudGreeter(prefix: String) : Greeter(prefix) {
            override fn hook(): String = "!"
            override fn greet(name: String): String = super.greet(name).uppercase()
            fn times(): Int = count
        }

        class Square(let side: Float) : Shape() {
            override fn area(): Float = side * side
            override fn corners(): Int = 4
        }

        @Listen("main")
        class Listener : Handler {
            let seen = mutableListOf<String>()
            override fn handle(e: Event) {
                seen.add(e.what)
            }

            @Listen(level = 3, priority = Priority.HIGH, tags = ["a", "b"])
            fn onEvent(e: Event) {
                println("listener got {e.what}")
            }
        }
    """

    @Test
    fun `a Java library`() {
        val out = ok(library1 + """
            let g = Greeter("Hello")
            println(g.greet("Ada"))
            g.count += 10
            println(g.count)
            println(Greeter.shout("hi"))
            println(g.twice(21))
            println(g.sum(1, 2, 3))
            println(g.maybe(true))
            println(g.maybe(false) ?? "nothing")
            println(g.letters("abc"))
            println(Greeter.join(["x", "y"]))
        """.trimIndent())
        assertEquals("Hello, Ada\n11\nHI\n42\n6\nyes\nnothing\n[a, b, c]\nx+y\n", out)
    }

    @Test
    fun `Zyn classes extend Java classes and implement Java interfaces`() {
        val out = ok(library1 + """
            let loud = LoudGreeter("hey")
            println(loud.greet("bob"))
            println(loud.times())
            let sq = Square(3.0)
            println(sq.describe())
            println(Bus.describe(sq))
            let bus = Bus()
            let l = Listener()
            bus.register(l)
            bus.add(l)
            bus.add { e -> println("lambda got {e.what}") }
            println(bus.fire(Event("start")))
            println(l.seen)
            println(l.name())
            println(Bus.mapAll([1, 2, 3]) { it * 10 })
            let h: Handler = l
            println(h is Listener)
        """.trimIndent())
        assertEquals("HEY, BOB!\n1\nSquare with area 9.0 and 4 corners\nSquare with area 9.0 and 4 corners\n" +
            "listener got start\nlambda got start\n3\n[start]\na handler\n[10, 20, 30]\ntrue\n", out)
    }

    @Test
    fun `getters, class-file nullability and lambda overloads`() {
        val out = ok("""
            jimport demo.Greeter
            let g = Greeter("Hi")
            println(g.title)
            println(g.isFriendly)
            println(g.friendly)
            println(g.later() ?? "not yet")
            println(Greeter.either { println("ran") })
            println(Greeter.either { s -> println("got {s}") })
        """)
        assertEquals("Hi!\ntrue\ntrue\nnot yet\nran\nrunnable\ngot value\nconsumer\n", out)
        assertContains(typeError("jimport demo.Greeter\nprintln(Greeter(\"a\").later().length)"), "which might be null")
    }

    @Test
    fun `methods win over getters, setters are properties, and JDK methods that return null say so`() {
        val out = ok("""
            jimport java.util.concurrent.Executors
            jimport java.util.{Date, HashMap, ArrayDeque}
            let ex = Executors.newSingleThreadExecutor()
            println(ex.isShutdown)
            ex.shutdown()
            println(ex.isShutdown)
            let d = Date(0)
            d.time = 1000
            d.time += 500
            println(d.time)
            let m = HashMap<String, Int>()
            m.put("a", 1)
            println("{m.get("a")} {m.get("b")} {(m.get("b") ?? 0) + 1}")
            println(ArrayDeque<String>().poll())
        """)
        assertEquals("false\ntrue\n1500\n1 null 1\nnull\n", out)
        assertContains(typeError("jimport java.util.HashMap\nlet m = HashMap<String, Int>()\nlet x: Int = m.get(\"a\")"), "but got Int?")
        assertContains(typeError("jimport java.util.Date\nDate(0).time = \"x\""), "'time' takes Int, so it can't be set to")
    }

    @Test
    fun `Java enums in match`() {
        val out = ok("""
            jimport java.time.DayOfWeek
            fn weekend(d: DayOfWeek): Bool = match d {
                DayOfWeek.SATURDAY -> true
                DayOfWeek.SUNDAY -> true
                _ -> false
            }
            fn number(d: DayOfWeek?): Int = match d {
                DayOfWeek.MONDAY -> 1
                DayOfWeek.TUESDAY -> 2
                DayOfWeek.WEDNESDAY -> 3
                DayOfWeek.THURSDAY -> 4
                DayOfWeek.FRIDAY -> 5
                DayOfWeek.SATURDAY -> 6
                DayOfWeek.SUNDAY -> 7
                null -> 0
            }
            println("{weekend(DayOfWeek.SUNDAY)} {weekend(DayOfWeek.MONDAY)} {number(DayOfWeek.FRIDAY)} {number(null)}")
        """)
        assertEquals("true false 5 0\n", out)
        val missing = typeError("jimport java.time.DayOfWeek\nfn f(d: DayOfWeek): Int = match d {\n    DayOfWeek.MONDAY -> 1\n}")
        assertContains(missing, "Missing: DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY")
        assertContains(typeError("jimport java.time.DayOfWeek\nfn f(d: DayOfWeek): Int = match d {\n    DayOfWeek.FUNDAY -> 1\n    _ -> 0\n}"), "DayOfWeek has no constant 'FUNDAY'. Did you mean 'SUNDAY'?")
        assertContains(typeError("jimport java.time.DayOfWeek\nfn f(d: Int): Int = match d {\n    DayOfWeek.MONDAY -> 1\n    _ -> 0\n}"), "'DayOfWeek.MONDAY' is a DayOfWeek, but the value being matched is a Int")
    }

    @Test
    fun `Java can use Zyn classes before the program starts`() {
        // Like a server creating a plugin's class: the file's top-level values must be set up first
        val program = compileSource("""
            let greeting = "set up by the file"
            class Thing {
                fn hello(): String = greeting
            }
        """.trimIndent(), "app.zyn", ModuleLoader(null, classpath = listOf(library))).program!!
        val loader = BytesClassLoader(program.classes, java.net.URLClassLoader(arrayOf(library.toURI().toURL()), Zyn::class.java.classLoader))
        val thread = Thread.currentThread()
        val saved = thread.contextClassLoader
        thread.contextClassLoader = loader
        try {
            val greeter = loader.loadClass("demo.Greeter")
            assertEquals("set up by the file", greeter.getMethod("callFromJava", String::class.java, String::class.java).invoke(null, "Thing", "hello"))
        } finally {
            thread.contextClassLoader = saved
        }
    }

    @Test
    fun `Zyn classes have their own names on the JVM`() {
        // Like Kotlin: a class is named as declared, in its file's folder as package; the file's class holds its functions
        val loader = ModuleLoader(null, virtualFiles = mapOf("pets/dogs.zyn" to "class Dog(let name: String)\n"))
        val program = compileSource("import pets.dogs.{Dog}\nclass Cat\nprintln(Dog(\"Rex\").name)", "app.zyn", loader).program!!
        val names = program.classes.keys
        assertTrue("Cat" in names && "pets/Dog" in names && "AppZyn" in names && "pets/DogsZyn" in names, names.toString())
        val clash = kotlin.test.assertFailsWith<ZynError> { compileSource("class AppZyn", "app.zyn") }
        assertContains(clash.message, "'AppZyn'")
    }

    @Test
    fun `annotations are in the class files`() {
        val program = compileSource(library1.trimIndent(), "app.zyn", ModuleLoader(null, classpath = listOf(library))).program!!
        val loader = BytesClassLoader(program.classes, java.net.URLClassLoader(arrayOf(library.toURI().toURL()), Zyn::class.java.classLoader))
        @Suppress("UNCHECKED_CAST")
        val listen = loader.loadClass("demo.Listen") as Class<out kotlin.Annotation>
        val listener = loader.loadClass("Listener")
        assertEquals("Listener", listener.simpleName)
        val onClass = listener.getAnnotation(listen)!!
        assertEquals("main", listen.getMethod("value").invoke(onClass))
        // The handler has the real parameter type, so Java tools can find it
        val handler = listener.declaredMethods.single { it.isAnnotationPresent(listen) }
        assertEquals("demo.Event", handler.parameterTypes.single().name)
        val a = handler.getAnnotation(listen)
        assertEquals(3, listen.getMethod("level").invoke(a))
        assertEquals("HIGH", listen.getMethod("priority").invoke(a).toString())
        assertEquals(listOf("a", "b"), (listen.getMethod("tags").invoke(a) as Array<*>).toList())
    }

    @Test
    fun `mistakes with Java are type errors`() {
        val base = "jimport demo.{Greeter, Shape, Handler, Listen}\n"
        assertContains(typeError(base + "class Bad : Shape() {\n  override fn area(): Float = 1.0\n}"), "Bad must implement 'corners()' from Shape")
        assertContains(typeError(base + "class Bad : Handler {\n  override fn handle(x: Int) {}\n}"), "must take the same parameters as in Handler")
        assertContains(typeError(base + "jimport demo.Event\nclass Bad : Handler {\n  fn handle(e: Event) {}\n}"), "Mark it 'override' to replace it")
        assertContains(typeError(base + "println(Greeter.nope())"), "Greeter has no static method 'nope'")
        assertContains(typeError(base + "println(Greeter(\"a\").twice(\"x\"))"), "must be Int, but got String")
        assertContains(typeError(base + "println(Greeter(prefix = \"a\"))"), "has no parameter names")
        assertContains(typeError(base + "let s = Shape()"), "'Shape' is abstract in Java")
        assertContains(typeError(base + "@Nope fn f() {}"), "Unknown annotation '@Nope'")
        assertContains(typeError(base + "let n = 3\n@Listen(level = n) fn f() {}"), "must be a constant")
        assertContains(typeError(base + "@Listen(levels = 3) fn f() {}"), "@Listen has no element 'levels'. Did you mean 'level'?")
        assertContains(typeError("jimport java.util.Nope"), "There's no Java class 'java.util.Nope'")
        assertContains(typeError("import java.util.UUID\nprintln(UUID.randomUUID())"), "'java.util.UUID' is a Java class: use jimport java.util.UUID")
        assertContains(typeError("jimport java.util.List"), "'List' is Zyn's own: give the Java class another name with 'as' (jimport java.util.List as JList)")
        assertContains(typeError("import util.text as t"), "Only Java classes can be renamed with 'as'")
    }

    @Test
    fun `values from Java are checked`() {
        val tooBig = run("jimport demo.Greeter\nprintln(Greeter(\"a\").twice(3000000000))")
        assertEquals(70, tooBig.code)
        assertContains(tooBig.err, "3000000000 is too big for a Java int")
        val nothing = run("jimport demo.Greeter\nlet s: String = Greeter(\"a\").broken()\nprintln(s.length)")
        assertEquals(70, nothing.code)
        assertContains(nothing.err, "Greeter.broken() returned null")
    }

    @Test
    fun `tests can use Java`() {
        val r = run("jimport java.lang.Math\ntest \"max\" {\n  assertEq(Math.max(1, 2), 2)\n}", Mode.TEST)
        assertEquals(0, r.code, r.err)
        assertContains(r.out, "1 passed, 0 failed")
    }

    @Test
    fun `Java needs the JVM`() {
        val err = StringBuilder()
        assertEquals(65, runNative("jimport java.lang.Math\nprintln(Math.max(1, 2))", "app.zyn", {}, { err.append(it) }))
        assertContains(err.toString(), "Native programs can't use Java classes")
        val out = StringBuilder()
        Repl({ null }, { out.append(it) }).evaluate("jimport java.lang.Math")
        assertContains(out.toString(), "Java classes can't be used in the REPL yet")
    }

    @Test
    fun `jars get the resources folder`() {
        val dir = kotlin.io.path.createTempDirectory("zyn-jar").toFile()
        File(dir, "resources").mkdirs()
        File(dir, "resources/plugin.yml").writeText("name: Demo\n")
        File(dir, "resources/data/info.txt").also { it.parentFile.mkdirs() }.writeText("hi")
        val result = compileSource("println(1)", "app.zyn")
        val jar = File(dir, "app.jar")
        JarBuilder.write(jar, result.program!!, includeRuntime = false, resources = File(dir, "resources"))
        val names = JarFile(jar).use { j -> j.entries().toList().map { it.name } }
        assertTrue("plugin.yml" in names && "data/info.txt" in names && "AppZyn.class" in names, names.toString())
        dir.deleteRecursively()
    }
}
