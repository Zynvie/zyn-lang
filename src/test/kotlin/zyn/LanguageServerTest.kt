package zyn

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The language server, driven the way an editor drives it. */
@Suppress("UNCHECKED_CAST")
class LanguageServerTest {
    private val sent = mutableListOf<Map<String, Any?>>()
    private val server = LanguageServer { sent += it }
    private var nextId = 1
    private val dir = kotlin.io.path.createTempDirectory("zyn-lsp").toFile()
    private val mainUri = File(dir, "main.zyn").toPath().toUri().toString()

    private fun request(method: String, params: Map<String, Any?>): Any? {
        val id = nextId++
        server.handle(mapOf("jsonrpc" to "2.0", "id" to id, "method" to method, "params" to params))
        val response = sent.last { it["id"] == id }
        assertTrue(response["error"] == null, "Error: ${response["error"]}")
        return response["result"]
    }

    private fun notify(method: String, params: Map<String, Any?>) = server.handle(mapOf("jsonrpc" to "2.0", "method" to method, "params" to params))

    private fun open(text: String, uri: String = mainUri) {
        request("initialize", mapOf("rootUri" to dir.toPath().toUri().toString()))
        notify("textDocument/didOpen", mapOf("textDocument" to mapOf("uri" to uri, "languageId" to "zyn", "version" to 1, "text" to text.trimIndent())))
    }

    private fun change(text: String, uri: String = mainUri) =
        notify("textDocument/didChange", mapOf("textDocument" to mapOf("uri" to uri, "version" to 2), "contentChanges" to listOf(mapOf("text" to text.trimIndent()))))

    /** The latest diagnostics published for [uri]. */
    private fun diagnostics(uri: String = mainUri): List<Map<String, Any?>> {
        val params = sent.last { it["method"] == "textDocument/publishDiagnostics" && (it["params"] as Map<String, Any?>)["uri"] == uri }["params"] as Map<String, Any?>
        return params["diagnostics"] as List<Map<String, Any?>>
    }

    private fun at(line: Int, character: Int, uri: String = mainUri) =
        mapOf("textDocument" to mapOf("uri" to uri), "position" to mapOf("line" to line, "character" to character))

    private fun hover(line: Int, character: Int): String? {
        val result = request("textDocument/hover", at(line, character)) as Map<String, Any?>? ?: return null
        return ((result["contents"] as Map<String, Any?>)["value"] as String).removePrefix("```zyn\n").removeSuffix("\n```")
    }

    /** Completion items, from a plain list or a CompletionList. */
    private fun items(result: Any?): List<Map<String, Any?>> =
        (if (result is Map<*, *>) result["items"] else result) as List<Map<String, Any?>>

    private fun startOf(range: Any?): Pair<Int, Int> {
        val start = (range as Map<String, Any?>)["start"] as Map<String, Any?>
        return (start["line"] as Number).toInt() to (start["character"] as Number).toInt()
    }

    @Test
    fun `it says what it can do`() {
        val result = request("initialize", emptyMap()) as Map<String, Any?>
        val caps = result["capabilities"] as Map<String, Any?>
        assertEquals(true, caps["hoverProvider"])
        assertEquals(true, caps["definitionProvider"])
        assertNotNull(caps["completionProvider"])
    }

    @Test
    fun `errors show up while typing, and go away when fixed`() {
        open("""
            let count: Int = "three"
            println(count)
        """)
        val d = diagnostics().single()
        assertContains(d["message"] as String, "Type error: Expected a value of type Int, but got String")
        assertEquals(0 to 17, startOf(d["range"]))
        assertEquals(1, d["severity"])

        change("let count = 3\nprintln(cout)")
        assertContains(diagnostics().single()["message"] as String, "Unknown variable 'cout'. Did you mean 'count'?")

        change("let count = 3\nprintln(count")
        assertContains(diagnostics().single()["message"] as String, "Syntax error")

        change("let count = 3\nprintln(count)")
        assertEquals(emptyList(), diagnostics())
    }

    @Test
    fun `warnings are warnings`() {
        open("fn f() {\n    var x = 1\n    println(x)\n}\nf()")
        val d = diagnostics().single()
        assertEquals(2, d["severity"])
        assertContains(d["message"] as String, "never changes")
    }

    private val program = """
        data User(name: String, age: Int)
        fn greet(user: User, loud: Bool = false): String {
            let text = "Hello, {user.name}"
            return if loud { text.uppercase() } else { text }
        }
        class Counter(var count: Int) {
            fn bump() { count += 1 }
        }
        let ada = User("Ada", 36)
        println(greet(ada))
        let c = Counter(0)
        c.bump()
        let names = [ada].map { u -> u.name }
    """

    @Test
    fun `hover shows types and signatures`() {
        open(program)
        assertEquals(emptyList(), diagnostics())
        assertEquals("ada: User", hover(9, 15))                    // ada in greet(ada)
        assertEquals("fn greet(user: User, loud: Bool): String", hover(9, 9))
        assertEquals("let text: String", hover(2, 9))               // the declaration
        assertEquals("user: User", hover(1, 10))                    // a parameter
        assertEquals("name: String", hover(2, 30))                  // user.name, in a string
        assertEquals("count: Int", hover(6, 18))                    // a property used in a method
        assertEquals("fn bump(): Unit", hover(11, 3))               // a method call
        assertEquals("u: User", hover(12, 24))                      // a lambda parameter
        assertEquals("User(name: String, age: Int)", hover(8, 11))  // a constructor
        assertEquals("let names: List<String>", hover(12, 5))
    }

    @Test
    fun `go to definition`() {
        open(program)
        fun def(line: Int, character: Int): Pair<Int, Int>? {
            val r = request("textDocument/definition", at(line, character)) as Map<String, Any?>? ?: return null
            assertEquals(mainUri, r["uri"])
            return startOf(r["range"])
        }
        assertEquals(8 to 0, def(9, 15))   // ada → let ada
        assertEquals(1 to 0, def(9, 9))    // greet → fn greet
        assertEquals(2 to 4, def(3, 22))   // text → let text
        assertEquals(1 to 9, def(2, 24))   // user → the parameter
        assertEquals(6 to 4, def(11, 3))   // c.bump() → fn bump
        assertEquals(5 to 18, def(6, 18))  // count → the property
        assertEquals(0 to 0, def(8, 11))   // User(...) → data User
    }

    @Test
    fun `definitions in imported files`() {
        File(dir, "lib").mkdirs()
        File(dir, "lib/shapes.zyn").writeText("fn area(w: Float, h: Float): Float = w * h\n")
        open("import lib.shapes\nprintln(shapes.area(2.0, 3.0))")
        assertEquals(emptyList(), diagnostics())
        val r = request("textDocument/definition", at(1, 16)) as Map<String, Any?>
        assertEquals(File(dir, "lib/shapes.zyn").toPath().toUri().toString(), r["uri"])
        assertEquals(0 to 0, startOf(r["range"]))
    }

    @Test
    fun `open files are used instead of what's saved`() {
        val libUri = File(dir, "helper.zyn").toPath().toUri().toString()
        File(dir, "helper.zyn").writeText("fn twice(x: Int): Int = x * 2\n")
        open("import helper\nprintln(helper.twice(2))")
        assertEquals(emptyList(), diagnostics())
        // The helper is changed in the editor (not saved): the main file sees the change at once
        notify("textDocument/didOpen", mapOf("textDocument" to mapOf("uri" to libUri, "languageId" to "zyn", "version" to 1, "text" to "fn thrice(x: Int): Int = x * 3\n")))
        assertContains(diagnostics().single()["message"] as String, "'helper' has nothing named 'twice'")
    }

    @Test
    fun `completion of members and names`() {
        open(program)
        change(program.trimIndent() + "\nada.")
        val members = items(request("textDocument/completion", at(13, 4))).map { it["label"] }
        assertTrue("name" in members && "age" in members && "copy" in members, members.toString())

        change(program.trimIndent() + "\nlet s = \"hi\"\nprintln(s)")
        change(program.trimIndent() + "\nlet s = \"hi\"\ns.")
        val stringMembers = items(request("textDocument/completion", at(14, 2))).map { it["label"] }
        assertTrue("length" in stringMembers && "uppercase" in stringMembers, stringMembers.toString())

        change(program.trimIndent() + "\ngr")
        val names = items(request("textDocument/completion", at(13, 2))).map { it["label"] }
        assertTrue(listOf("greet", "ada", "Counter", "User", "match", "println", "sqrt").all { it in names }, names.toString())
    }

    /** Completion labels at the `|` in [text] (which is opened without the `|`). */
    @Suppress("UNCHECKED_CAST")
    private fun complete(text: String): List<String> {
        val lines = text.trimIndent().lines()
        val line = lines.indexOfFirst { '|' in it }
        val col = lines[line].indexOf('|')
        open(lines.joinToString("\n").replace("|", ""))
        return items(request("textDocument/completion", at(line, col))).map { it["label"] as String }
    }

    private fun assertOffers(labels: List<String>, vararg expected: String) =
        assertTrue(expected.all { it in labels }, "Expected ${expected.toList()} in $labels")

    @Test
    fun `completion after any expression`() {
        val user = "data User(name: String, age: Int)\n"
        // A chain of calls
        assertOffers(complete(user + "fn f(users: List<User>) {\n    users.first().|\n}"), "name", "age", "copy")
        // it, in a lambda
        assertOffers(complete(user + "let names = [User(\"a\", 1)].map { it.| }"), "name", "age")
        // a literal, and what's typed so far doesn't matter (the editor filters)
        assertOffers(complete("let n = \"text\".up|"), "uppercase", "length", "split")
        // while the rest of the file has errors
        assertOffers(complete(user + "let u = User(\"a\", 1)\nlet x = u.|\nlet broken = (\nfn g( {"), "name", "age")
        // inside a string's {interpolation}
        assertOffers(complete(user + "let u = User(\"a\", 1)\nprintln(\"Hi {u.|}\")"), "name")
        // this, in a class
        assertOffers(complete("class Counter(var count: Int) {\n    fn bump() {\n        this.|\n    }\n}"), "count", "bump")
        // an expression in parentheses, and a nullable one with ?.
        assertOffers(complete("fn f(s: String?) {\n    println(s?.|)\n}"), "length", "uppercase")
    }

    @Test
    fun `completion of enums, modules and Java`() {
        assertOffers(complete("enum Color { Red, Green }\nlet c = Color.|"), "Red", "Green", "entries")
        File(dir, "geometry.zyn").writeText("fn distance(a: Int, b: Int): Int = b - a\nlet origin = 0\n")
        assertOffers(complete("import geometry\nprintln(geometry.|)"), "distance", "origin")
        assertOffers(complete("jimport java.lang.Math\nprintln(Math.|)"), "max", "abs", "PI")
        // Java objects: methods, and getters as properties (getYear() is year)
        val date = complete("jimport java.time.LocalDate\nlet d = LocalDate.of(2026, 1, 1).|")
        assertOffers(date, "plusDays", "year", "dayOfWeek", "isLeapYear", "getYear")
        assertTrue("wait" !in date && "notify" !in date)
        assertOffers(complete("jimport java.lang.StringBuilder as JStringBuilder\nlet s = JStringBuilder().append(\"a\").|"), "append", "length", "reverse")
    }

    /** "line:col" (from 0) of each place in [result] (locations or highlights). */
    @Suppress("UNCHECKED_CAST")
    private fun places(result: Any?): List<String> = (result as List<Map<String, Any?>>).map { r ->
        val range = (r["range"] ?: (r["location"] as Map<String, Any?>)["range"]) as Map<String, Any?>
        val (l, c) = startOf(range)
        val file = (r["uri"] as String?)?.substringAfterLast('/')?.let { "$it:" } ?: ""
        "$file$l:$c"
    }

    @Test
    fun `highlighting a name's other uses`() {
        open("""
            enum Shape {
                Circle(r: Float)
                Square
            }
            fn area(s: Shape, scale: Float): Float {
                let k = 2.0
                for i, x in [1, 2] {
                    println(i + x)
                }
                return match s {
                    Circle(r) -> r * k * scale
                    Square -> k
                }
            }
            println(area(Square, 1.0) + area(Circle(1.0), 2.0))
        """)
        fun hl(line: Int, col: Int) = places(request("textDocument/documentHighlight", at(line, col)))
        assertEquals(listOf("5:8", "10:25", "11:18"), hl(5, 8))            // let k
        assertEquals(listOf("4:18", "10:29"), hl(10, 33))                  // the parameter scale
        assertEquals(listOf("6:8", "7:16"), hl(6, 8))                      // loop variable i, not x
        assertEquals(listOf("6:11", "7:20"), hl(7, 20))                    // x
        assertEquals(listOf("4:3", "14:8", "14:28"), hl(14, 30))          // the function area
        assertEquals(listOf("1:4", "10:8", "14:33"), hl(1, 4))             // the enum case Circle
        assertEquals(listOf("2:4", "11:8", "14:13"), hl(11, 9))            // Square, in a pattern
        assertEquals(listOf("0:5", "4:11"), hl(0, 6))                      // the enum type, in a parameter's type
        assertEquals(listOf("10:15", "10:21"), hl(10, 15))                 // a pattern's variable
    }

    @Test
    fun `finding references across a project`() {
        File(dir, "build.zyn").writeText("project {\n    main = \"main.zyn\"\n}\n")
        File(dir, "lib").mkdirs()
        File(dir, "lib/shapes.zyn").writeText("data Point(x: Float, y: Float)\n\nfn area(w: Float, h: Float): Float = w * h\n")
        // Not open, and not imported by main.zyn: found because it's in the project
        File(dir, "other.zyn").writeText("import lib.shapes.{area, Point}\nfn twice(p: Point): Float = area(p.x, p.y) * 2.0\n")
        open("import lib.shapes.{Point, area}\nlet p = Point(1.0, 2.0)\nprintln(area(p.x, 3.0))\n")
        assertEquals(emptyList(), diagnostics())
        fun refs(line: Int, col: Int) = places(request("textDocument/references", at(line, col) + ("context" to mapOf("includeDeclaration" to true))))
        // area: declared in shapes.zyn, imported and called in main.zyn and other.zyn
        assertEquals(listOf("shapes.zyn:2:3", "main.zyn:0:26", "main.zyn:2:8", "other.zyn:0:19", "other.zyn:1:28"), refs(2, 9))
        // Point, also where it's a parameter's type
        assertEquals(listOf("shapes.zyn:0:5", "main.zyn:0:19", "main.zyn:1:8", "other.zyn:0:25", "other.zyn:1:12"), refs(1, 9))
        // the data field x
        assertEquals(listOf("shapes.zyn:0:11", "main.zyn:2:15", "other.zyn:1:35"), refs(2, 15))
    }

    @Test
    fun `typing is checked once it pauses, in the background`() {
        val sentBg = java.util.Collections.synchronizedList(mutableListOf<Map<String, Any?>>())
        val bg = LanguageServer(checkInBackground = true, debounceMillis = 100) { sentBg += it }
        bg.handle(mapOf("jsonrpc" to "2.0", "id" to 1, "method" to "initialize", "params" to emptyMap<String, Any?>()))
        bg.handle(mapOf("jsonrpc" to "2.0", "method" to "textDocument/didOpen", "params" to mapOf(
            "textDocument" to mapOf("uri" to mainUri, "languageId" to "zyn", "version" to 1, "text" to "let a = 1"))))
        // Twenty quick edits, as when typing: the last one ends with a mistake
        for (i in 1..20) {
            bg.handle(mapOf("jsonrpc" to "2.0", "method" to "textDocument/didChange", "params" to mapOf(
                "textDocument" to mapOf("uri" to mainUri, "version" to i + 1),
                "contentChanges" to listOf(mapOf("text" to "let a = 1\nprintln(a + b$i)")))))
        }
        bg.awaitIdle()
        assertTrue(bg.checkCounts.getValue(mainUri) <= 3, "Checked ${bg.checkCounts[mainUri]} times")
        val last = synchronized(sentBg) { sentBg.last { it["method"] == "textDocument/publishDiagnostics" } }
        assertContains(Json.write(last), "Unknown variable 'b20'")
    }

    @Test
    fun `requests see the latest text, even before the background check`() {
        val sentBg = java.util.Collections.synchronizedList(mutableListOf<Map<String, Any?>>())
        // A long pause before checking: the hover must check the file itself
        val bg = LanguageServer(checkInBackground = true, debounceMillis = 60_000) { sentBg += it }
        bg.handle(mapOf("jsonrpc" to "2.0", "id" to 1, "method" to "initialize", "params" to emptyMap<String, Any?>()))
        bg.handle(mapOf("jsonrpc" to "2.0", "method" to "textDocument/didOpen", "params" to mapOf(
            "textDocument" to mapOf("uri" to mainUri, "languageId" to "zyn", "version" to 1, "text" to "let a = 1"))))
        bg.handle(mapOf("jsonrpc" to "2.0", "method" to "textDocument/didChange", "params" to mapOf(
            "textDocument" to mapOf("uri" to mainUri, "version" to 2), "contentChanges" to listOf(mapOf("text" to "let a = \"now a string\"")))))
        bg.handle(mapOf("jsonrpc" to "2.0", "id" to 2, "method" to "textDocument/hover", "params" to at(0, 4)))
        val hover = synchronized(sentBg) { sentBg.last { it["id"] == 2 } }
        assertContains(Json.write(hover), "let a: String")
        bg.handle(mapOf("jsonrpc" to "2.0", "method" to "exit"))
    }

    @Test
    fun `only the files an edit affects are checked again`() {
        File(dir, "helper.zyn").writeText("fn twice(x: Int): Int = x * 2\n")
        val helperUri = File(dir, "helper.zyn").toPath().toUri().toString()
        val otherUri = File(dir, "other.zyn").toPath().toUri().toString()
        open("import helper\nprintln(helper.twice(2))")
        notify("textDocument/didOpen", mapOf("textDocument" to mapOf("uri" to otherUri, "languageId" to "zyn", "version" to 1, "text" to "println(1)")))
        notify("textDocument/didOpen", mapOf("textDocument" to mapOf("uri" to helperUri, "languageId" to "zyn", "version" to 1, "text" to File(dir, "helper.zyn").readText())))
        val before = server.checkCounts.toMap()
        // Editing the helper checks it and main.zyn (which imports it), not other.zyn
        change("fn twice(x: Int): Int = x * 3\n", helperUri)
        assertEquals(before.getValue(helperUri) + 1, server.checkCounts[helperUri])
        assertEquals(before.getValue(mainUri) + 1, server.checkCounts[mainUri])
        assertEquals(before[otherUri], server.checkCounts[otherUri])
    }

    @Test
    fun `a big file stays quick`() {
        val big = (1..1500).joinToString("\n") { "fn f$it(x: Int): Int = x + $it" } + "\nlet total = f1(1) + f1500(2)\nprintln(total.)"
        val start = System.nanoTime()
        open(big)
        val labels = items(request("textDocument/completion", at(1501, 14))).map { it["label"] }
        val ms = (System.nanoTime() - start) / 1_000_000
        assertTrue("toString" in labels || "toFloat" in labels, labels.toString())
        assertTrue(ms < 5000, "Took $ms ms")
    }

    /** The completion item labelled [label] whose detail mentions [from], at the `|` in [text]. */
    private fun completionItem(text: String, label: String, from: String? = null): Map<String, Any?>? {
        val lines = text.trimIndent().lines()
        val line = lines.indexOfFirst { '|' in it }
        val col = lines[line].indexOf('|')
        open(lines.joinToString("\n").replace("|", ""))
        return items(request("textDocument/completion", at(line, col)))
            .firstOrNull { it["label"] == label && (from == null || (it["detail"] as String?)?.contains(from) == true) }
    }

    /** The document's text after an item's import edits. */
    @Suppress("UNCHECKED_CAST")
    private fun withEdits(text: String, edits: List<Map<String, Any?>>): String =
        edits.reversed().fold(text) { t, e ->
            val r = e["range"] as Map<String, Any?>
            val (sl, sc) = startOf(r)
            val end = r["end"] as Map<String, Any?>
            applyChange(t, TextChange(sl, sc, (end["line"] as Number).toInt(), (end["character"] as Number).toInt(), e["newText"] as String))
        }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `completion imports Java classes and other files' names`() {
        File(dir, "util").mkdirs()
        File(dir, "util/text.zyn").writeText("fn shout(s: String): String = s.uppercase()\nfn String.whisper(): String = lowercase()\ndata Size(w: Int)\n")
        // A Java class: offered with its package, and picking it adds the import
        val uuid = completionItem("println(UU|)", "UUID", "java.util")!!
        assertEquals("jimport java.util.UUID\n\nprintln(UU)", withEdits("println(UU)", uuid["additionalTextEdits"] as List<Map<String, Any?>>))
        // A function of another file
        val shout = completionItem("let x = sho|", "shout", "util.text")!!
        assertEquals("import util.text.{shout}\n\nlet x = sho", withEdits("let x = sho", shout["additionalTextEdits"] as List<Map<String, Any?>>))
        // An extension function, after a value of its type, as in Kotlin
        val whisper = completionItem("let x = \"A\".|", "whisper")!!
        assertEquals("import util.text.{whisper}\n\nlet x = \"A\".", withEdits("let x = \"A\".", whisper["additionalTextEdits"] as List<Map<String, Any?>>))
        // Already imported: offered as it is, without an import
        val imported = completionItem("import util.text.{shout}\nlet x = sho|", "shout")!!
        assertEquals(null, imported["additionalTextEdits"])
        // Zyn's own List is never hidden by java.util.List
        assertEquals(null, completionItem("let x: Li|", "List", "java.util"))
    }

    @Test
    fun `completion knows what's in scope at the cursor`() {
        val labels = complete("""
            fn one(alpha: Int) {
                let inside = 1
            }
            fn two(second: Int) {
                let mine = 2
                |
            }
        """)
        assertOffers(labels, "second", "mine", "one", "two", "println")
        assertTrue("alpha" !in labels && "inside" !in labels, labels.toString())
        assertOffers(complete("class Box(let size: Int) {\n    fn grow(by: Int): Int = |\n}"), "size", "grow", "by")
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `quick fixes import unknown names`() {
        File(dir, "util").mkdirs()
        File(dir, "util/text.zyn").writeText("fn shout(s: String): String = s.uppercase()\nfn String.whisper(): String = lowercase()\n")
        val source = "println(UUID.randomUUID())\nprintln(shout(\"a\"))\nprintln(\"B\".whisper())"
        open(source)
        val problems = diagnostics()
        fun actions(only: List<String>? = null) = request("textDocument/codeAction", mapOf(
            "textDocument" to mapOf("uri" to mainUri),
            "range" to mapOf("start" to mapOf("line" to 0, "character" to 0), "end" to mapOf("line" to 0, "character" to 0)),
            "context" to mapOf("diagnostics" to problems) + (if (only != null) mapOf("only" to only) else emptyMap()),
        )) as List<Map<String, Any?>>
        fun editsOf(action: Map<String, Any?>) = ((action["edit"] as Map<String, Any?>)["changes"] as Map<String, Any?>)[mainUri] as List<Map<String, Any?>>
        val titles = actions().map { it["title"] }
        assertTrue("Import 'UUID' from java.util" in titles, titles.toString())
        assertTrue("Import 'shout' from util.text" in titles, titles.toString())
        assertTrue("Import 'whisper' from util.text" in titles, titles.toString())
        // Import all missing names at once (the extension function needs its own fix)
        val all = actions(listOf("source.addMissingImports")).single()
        val fixed = withEdits(source, editsOf(all))
        assertEquals("import util.text.{shout}\njimport java.util.UUID\n\n$source", fixed)
        // Organize imports
        change("jimport java.util.{UUID, Random}\njimport java.io.File\n\nprintln(UUID.randomUUID())")
        val organize = actions(listOf("source.organizeImports")).single()
        assertEquals("jimport java.util.UUID\n\nprintln(UUID.randomUUID())", withEdits("jimport java.util.{UUID, Random}\njimport java.io.File\n\nprintln(UUID.randomUUID())", editsOf(organize)))
    }

    @Test
    fun `completion of named arguments`() {
        val user = "data User(name: String, age: Int)\n"
        assertOffers(complete(user + "let u = User(|)"), "name =", "age =")
        val rest = complete(user + "let u = User(name = \"Ada\", |)")
        assertTrue("age =" in rest && "name =" !in rest, rest.toString())
        assertOffers(complete(user + "let u = User(\"Ada\", 3)\nlet v = u.copy(|)"), "name =", "age =")
        assertOffers(complete("fn greet(who: String, loud: Bool = false) = who\ngreet(\"x\", |)"), "loud =")
    }

    @Test
    fun `completion after import`() {
        File(dir, "util").mkdirs()
        File(dir, "util/text.zyn").writeText("fn shout(s: String): String = s\ndata Size(w: Int)\n")
        assertOffers(complete("jimport java.ut|"), "util")
        assertOffers(complete("jimport java.util.UU|"), "UUID", "Random", "function")
        assertOffers(complete("import ut|"), "util")
        assertTrue("java" !in complete("import ja|"), "Java packages come after jimport")
        assertOffers(complete("import util.|"), "text")
        assertOffers(complete("import util.text.{|}"), "shout", "Size")
        assertOffers(complete("jimport java.util.{Ra|}"), "Random", "UUID")
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `snippets, and match with every case`() {
        val fn = completionItem("f|", "fn")!!
        assertEquals(2, fn["insertTextFormat"])
        assertEquals("fn \${1:name}(\$2) {\n    \$0\n}", fn["insertText"])
        val match = completionItem("""
            enum Shape {
                Circle(radius: Float)
                Empty
            }
            fn f(s: Shape) {
                s.ma|
            }
        """, "match")!!
        val edit = match["textEdit"] as Map<String, Any?>
        assertEquals("match s {\n        Circle(radius) -> \${1}\n        Empty -> \${2}\n    }", edit["newText"])
        assertEquals(5 to 4, startOf(edit["range"]))
        // Nullable values get a null branch; Bool gets true and false
        val n = completionItem("fn f(b: Bool?) {\n    b.|\n}", "match")!!
        assertEquals("match b {\n        null -> \${1}\n        true -> \${2}\n        false -> \${3}\n    }", (n["textEdit"] as Map<String, Any?>)["newText"])
    }

    @Suppress("UNCHECKED_CAST")
    private fun hoverFull(line: Int, character: Int): String? {
        val result = request("textDocument/hover", at(line, character)) as Map<String, Any?>? ?: return null
        return (result["contents"] as Map<String, Any?>)["value"] as String
    }

    @Test
    fun `hover shows documentation`() {
        open("""
            // Says hello.
            // Loudly, if asked.
            fn greet(who: String): String = "Hi {who}"

            let text = greet("Ada").uppercase()
            println(text.length)
            println("42".toInt().getOrElse(0))
        """)
        assertContains(hoverFull(4, 12)!!, "Says hello.\nLoudly, if asked.")                // a call of a commented fn
        assertContains(hoverFull(2, 4)!!, "Says hello.")                                     // its declaration
        assertContains(hoverFull(4, 27)!!, "The string in capital letters.")                 // a built-in method
        assertContains(hoverFull(5, 14)!!, "How many characters the string has.")             // a built-in property
        assertContains(hoverFull(6, 23)!!, "The value of an `Ok`, or `default` for an `Err`.") // the prelude's Result
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `signature help while typing a call`() {
        fun help(text: String): Map<String, Any?>? {
            val lines = text.trimIndent().lines()
            val line = lines.indexOfFirst { '|' in it }
            val col = lines[line].indexOf('|')
            open(lines.joinToString("\n").replace("|", ""))
            return request("textDocument/signatureHelp", at(line, col)) as Map<String, Any?>?
        }
        val fn = "fn greet(who: String, loud: Bool = false): String = who\n"
        val h = help(fn + "greet(\"a\", |)")!!
        val sig = (h["signatures"] as List<Map<String, Any?>>).single()
        assertEquals("fn greet(who: String, loud: Bool): String", sig["label"])
        assertEquals(1, h["activeParameter"])
        assertEquals(listOf(22, 32), ((sig["parameters"] as List<Map<String, Any?>>)[1])["label"])
        // A named argument: the parameter it names
        assertEquals(1, help(fn + "greet(loud = |")!!["activeParameter"])
        // Inside an inner call: the inner one
        val inner = help(fn + "greet(greet(|), true)")!!
        assertEquals(0, inner["activeParameter"])
        // A constructor, and the built-in println with its overloads
        assertEquals("User(name: String, age: Int)", ((help("data User(name: String, age: Int)\nlet u = User(\"a\", |")!!["signatures"] as List<Map<String, Any?>>)[0])["label"])
        assertEquals(2, (help("println(|)")!!["signatures"] as List<*>).size)
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `renaming across a project`() {
        File(dir, "build.zyn").writeText("project {\n    main = \"main.zyn\"\n}\n")
        File(dir, "lib").mkdirs()
        File(dir, "lib/people.zyn").writeText("data Person(name: String, age: Int)\n\nfn older(p: Person): Person = p.copy(age = p.age + 1)\n")
        open("import lib.people.{Person, older}\nlet p = Person(name = \"Ada\", age = 36)\nprintln(older(p).age)\n")
        fun rename(line: Int, col: Int, to: String): Map<String, List<String>> {
            val edit = request("textDocument/rename", at(line, col) + ("newName" to to)) as Map<String, Any?>
            return (edit["changes"] as Map<String, List<Map<String, Any?>>>).entries.associate { (u, edits) ->
                u.substringAfterLast('/') to edits.map { e -> startOf(e["range"]).let { (l, c) -> "$l:$c" } }.sorted()
            }
        }
        // The data field age: its declaration, p.age, copy(age = ...), Person(age = ...), older(p).age
        assertEquals(mapOf("people.zyn" to listOf("0:26", "2:37", "2:45"), "main.zyn" to listOf("1:29", "2:17")), rename(2, 18, "years"))
        // A function: declared in one file, imported and called in another
        assertEquals(mapOf("people.zyn" to listOf("2:3"), "main.zyn" to listOf("0:27", "2:8")), rename(2, 9, "aged"))
        // Not allowed: keywords, non-names, built-ins, and a name the file already declares
        fun failure(line: Int, col: Int, to: String): String {
            val id = 999
            server.handle(mapOf("jsonrpc" to "2.0", "id" to id, "method" to "textDocument/rename", "params" to at(line, col) + ("newName" to to)))
            return ((sent.last { it["id"] == id }["error"] as Map<String, Any?>)["message"] as String)
        }
        assertContains(failure(1, 5, "fn"), "keyword")
        assertContains(failure(1, 5, "2x"), "isn't a name")
        assertContains(failure(2, 1, "say"), "nothing to rename")
        change("import lib.people.{Person, older}\nlet p = Person(name = \"Ada\", age = 36)\nlet q = 1\nprintln(older(p).age)\n")
        assertContains(failure(2, 4, "p"), "already declares 'p'")
    }

    @Test
    fun `go to type definition and implementations`() {
        open("""
            interface Shape {
                fn area(): Float
            }
            open class Rect(let w: Float) : Shape {
                override fn area(): Float = w * w
            }
            class Square(w: Float) : Rect(w) {
                override fn area(): Float = w * w * 1.0
            }
            let s = Square(2.0)
            println(s.area())
        """)
        assertEquals(listOf("main.zyn:6:6"), places(listOf(request("textDocument/typeDefinition", at(9, 4)))))
        assertEquals(listOf("main.zyn:3:11", "main.zyn:6:6"), places(request("textDocument/implementation", at(0, 11))).sorted())
        assertEquals(listOf("main.zyn:4:16", "main.zyn:7:16"), places(request("textDocument/implementation", at(1, 8))).sorted())
    }

    /** Opens [text], applies the quick fix whose title starts with [title], and returns the new text. */
    @Suppress("UNCHECKED_CAST")
    private fun quickFix(text: String, title: String): String {
        val source = text.trimIndent()
        open(source)
        val actions = request("textDocument/codeAction", mapOf(
            "textDocument" to mapOf("uri" to mainUri),
            "range" to mapOf("start" to mapOf("line" to 0, "character" to 0), "end" to mapOf("line" to 0, "character" to 0)),
            "context" to mapOf("diagnostics" to diagnostics(), "only" to listOf("quickfix")),
        )) as List<Map<String, Any?>>
        val action = actions.firstOrNull { (it["title"] as String).startsWith(title) }
            ?: error("No fix '$title' among ${actions.map { it["title"] }} for ${diagnostics().map { it["message"] }}")
        val edits = ((action["edit"] as Map<String, Any?>)["changes"] as Map<String, Any?>)[mainUri] as List<Map<String, Any?>>
        return withEdits(source, edits)
    }

    /** True if [text] has no errors or warnings. */
    private fun clean(text: String): Boolean {
        change(text)
        return diagnostics().isEmpty()
    }

    @Test
    fun `quick fixes`() {
        assertEquals("let count = 3\nprintln(count)", quickFix("let count = 3\nprintln(cuont)", "Change to 'count'"))
        assertEquals("let s = \"x\"\nprintln(s.length)", quickFix("let s = \"x\"\nprintln(s.lenght)", "Change to 'length'"))
        assertEquals("fn f() {\n    let x = 1\n    println(x)\n}\nf()", quickFix("fn f() {\n    var x = 1\n    println(x)\n}\nf()", "Change 'var' to 'let'"))
        assertEquals("fn f() {\n    let _x = 1\n}\nf()", quickFix("fn f() {\n    let x = 1\n}\nf()", "Rename to '_x'"))
        assertEquals("for _ in 0..2 {\n    println(1)\n}", quickFix("for i in 0..2 {\n    println(1)\n}", "Replace 'i' with _"))
        assertEquals(
            "fn f(s: String?): Int? = s?.length",
            quickFix("fn f(s: String?): Int? = s.length", "Use '?.'"),
        )
        val withOverride = quickFix("""
            open class Animal {
                open fn speak(): String = "..."
            }
            class Dog : Animal() {
                fn speak(): String = "woof"
            }
        """, "Add 'override'")
        assertContains(withOverride, "    override fn speak(): String = \"woof\"")
        assertTrue(clean(withOverride))
    }

    @Test
    fun `adding a match's missing branches`() {
        val fixed = quickFix("""
            enum Shape {
                Circle(radius: Float)
                Rect(w: Float, h: Float)
                Empty
            }
            fn area(s: Shape): Float = match s {
                Circle(r) -> r * r
            }
        """, "Add the missing branches (Rect, Empty)")
        assertEquals("""
            enum Shape {
                Circle(radius: Float)
                Rect(w: Float, h: Float)
                Empty
            }
            fn area(s: Shape): Float = match s {
                Circle(r) -> r * r
                Rect -> panic("Not written yet")
                Empty -> panic("Not written yet")
            }
        """.trimIndent(), fixed)
        assertTrue(clean(fixed))
        // On one line, and for a nullable Bool
        assertEquals(
            "fn f(b: Bool?): Int = match b { true -> 1, null -> panic(\"Not written yet\"), false -> panic(\"Not written yet\") }",
            quickFix("fn f(b: Bool?): Int = match b { true -> 1 }", "Add the missing branches"),
        )
    }

    @Test
    fun `implementing an interface's methods`() {
        val fixed = quickFix("""
            interface Shape {
                fn area(): Float
                fn name(prefix: String): String
            }
            class Square(let side: Float) : Shape {
                fn twice(): Float = side * 2.0
            }
        """, "Implement the missing members (2)")
        assertContains(fixed, "    fn twice(): Float = side * 2.0\n    override fn area(): Float = panic(\"Not written yet\")\n    override fn name(prefix: String): String = panic(\"Not written yet\")\n}")
        assertTrue(clean(fixed))
        // A class without a body gets one; Java interfaces too
        val runnable = quickFix("jimport java.lang.Runnable\nclass Job : Runnable", "Implement the missing members (1)")
        assertEquals("jimport java.lang.Runnable\nclass Job : Runnable {\n    override fn run(): Unit = panic(\"Not written yet\")\n}", runnable)
        assertTrue(clean(runnable))
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `inlay hints`() {
        open("""
            fn greet(who: String, times: Int): String = who.repeat(times)
            let names = ["Ada", "Grace"].map { n -> greet(n, 2) }
            let count = 3
            let user = greet("Ada", 1)
            for i, name in names {
                println(name)
            }
        """)
        fun hints() = (request("textDocument/inlayHint", mapOf("textDocument" to mapOf("uri" to mainUri))) as List<Map<String, Any?>>)
            .map { h -> val p = h["position"] as Map<String, Any?>; "${p["line"]}:${p["character"]} ${h["label"]}" }
        assertEquals(
            listOf(
                "1:9 : List<String>",      // names: inferred
                "1:36 : String",           // the lambda's n
                "1:49 times:",             // greet(n, 2): the literal 2
                "3:8 : String",            // user (count = 3 is obvious)
                "3:17 who:", "3:24 times:",
                "4:5 : Int", "4:11 : String",  // the loop's i and name
            ),
            hints(),
        )
        notify("workspace/didChangeConfiguration", mapOf("settings" to mapOf("zyn" to mapOf("inlayHints" to mapOf("types" to false)))))
        assertEquals(listOf("1:49 times:", "3:17 who:", "3:24 times:"), hints())
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `semantic highlighting`() {
        val text = """
            jimport java.util.UUID
            enum Color { Red, Green }
            data Point(x: Float, y: Float)
            class Box<T>(let item: T) {
                var count = 0
                fn bump() { count += 1 }
            }
            fn describe(p: Point, c: Color): String {
                let id = UUID.randomUUID()
                return "{p.x} {c} {id}"
            }
            println(describe(Point(1.0, 2.0), Red).length)
        """.trimIndent()
        open(text)
        val result = request("textDocument/semanticTokens/full", mapOf("textDocument" to mapOf("uri" to mainUri))) as Map<String, Any?>
        val data = (result["data"] as List<Number>).map { it.toInt() }
        val types = listOf("namespace", "type", "class", "enum", "interface", "struct", "typeParameter", "parameter", "variable", "property", "enumMember", "function", "method")
        val mods = listOf("declaration", "readonly", "defaultLibrary")
        val lines = text.lines()
        var line = 0
        var col = 0
        val decoded = data.chunked(5).map { (dl, dc, len, type, m) ->
            if (dl > 0) { line += dl; col = dc } else col += dc
            val name = lines[line].substring(col, col + len)
            val ms = mods.filterIndexed { i, _ -> m and (1 shl i) != 0 }
            "$line:$name ${types[type]}" + if (ms.isEmpty()) "" else " " + ms.joinToString(",")
        }
        fun has(vararg expected: String) = expected.forEach { assertTrue(it in decoded, "No '$it' in $decoded") }
        has("1:Color enum declaration", "1:Red enumMember declaration,readonly", "2:Point struct declaration", "2:x property declaration,readonly")
        has("3:Box class declaration", "3:T typeParameter", "3:item property declaration,readonly", "4:count property declaration")
        has("5:bump method declaration", "5:count property")
        has("7:describe function declaration", "7:p parameter declaration,readonly", "7:Point struct", "7:Color enum", "7:String type defaultLibrary")
        has("8:id variable declaration,readonly", "8:UUID class", "8:randomUUID method")
        has("9:p parameter readonly", "9:x property readonly", "9:id variable readonly")       // inside a string's { }
        has("11:println function defaultLibrary", "11:describe function", "11:Red enumMember readonly", "11:length property defaultLibrary")
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `format document`() {
        fun edits(text: String): List<Map<String, Any?>> {
            open("")
            // The text as it is (change() would trim it)
            notify("textDocument/didChange", mapOf("textDocument" to mapOf("uri" to mainUri, "version" to 2), "contentChanges" to listOf(mapOf("text" to text))))
            return request("textDocument/formatting", mapOf("textDocument" to mapOf("uri" to mainUri),
                "options" to mapOf("tabSize" to 4, "insertSpaces" to true))) as List<Map<String, Any?>>
        }
        fun format(text: String): String {
            val edits = edits(text)
            assertTrue(edits.size <= 1)
            if ("\r\n" !in text) return withEdits(text, edits)
            // Windows line breaks are kept (positions are lines and columns, so the edits fit the text without \r too)
            assertTrue(edits.all { Regex("(?<!\r)\n").find(it["newText"] as String) == null })
            val lf = edits.map { it + ("newText" to (it["newText"] as String).replace("\r\n", "\n")) }
            return withEdits(text.replace("\r\n", "\n"), lf).replace("\n", "\r\n")
        }
        val messy = "let keep = 1\n\nfn f(a:Int):Int{\n  return a*2\n\n\n\n}\nlet same = 2\nlet  last=3"
        assertEquals(Formatter.format(messy), format(messy))
        assertEquals("let a = 1\nlet b = 2\n", format("let a = 1\nlet b  = 2\n"))
        assertEquals("let a = 1\n", format("let a = 1"))
        assertEquals("let x = 1\r\nfn g() {\r\n    println(x)\r\n}\r\n", format("let x = 1\r\nfn g() {\r\nprintln( x )\r\n}\r\n"))
        // Already formatted, or not formattable (a syntax error): no edits
        assertEquals(emptyList(), edits("let a = 1\n"))
        assertEquals(emptyList(), edits("let a = (1 +\n"))
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `folding and expanding the selection`() {
        open("""
            jimport java.util.UUID
            jimport java.util.Random
            // One comment
            // over two lines
            fn f(
                a: Int,
            ): Int {
                if a > 0 {
                    return listOf(a, 2).sum()
                }
                return 0
            }
        """)
        val folds = (request("textDocument/foldingRange", mapOf("textDocument" to mapOf("uri" to mainUri))) as List<Map<String, Any?>>)
            .map { "${it["startLine"]}-${it["endLine"]}" + (it["kind"]?.let { k -> " $k" } ?: "") }
        assertEquals(setOf("4-5", "6-10", "7-8", "2-3 comment", "0-1 imports"), folds.toSet())
        // From `a` in listOf(a, 2): the word, the arguments, with the parentheses, the line, the if's block, ...
        val sel = (request("textDocument/selectionRange", mapOf("textDocument" to mapOf("uri" to mainUri),
            "positions" to listOf(mapOf("line" to 8, "character" to 22)))) as List<Map<String, Any?>>).single()
        val chain = generateSequence(sel) { it["parent"] as Map<String, Any?>? }.map { r ->
            val range = r["range"] as Map<String, Any?>
            val (sl, sc) = startOf(range)
            val end = range["end"] as Map<String, Any?>
            "$sl:$sc-${end["line"]}:${end["character"]}"
        }.toList()
        assertEquals(listOf("8:22-8:23", "8:22-8:26", "8:21-8:27", "8:8-8:33", "7:14-9:4", "7:13-9:5", "6:8-11:0", "6:7-11:1", "0:0-11:1"), chain)
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `symbols across the project, and the call hierarchy`() {
        File(dir, "build.zyn").writeText("project {\n    main = \"main.zyn\"\n}\n")
        File(dir, "tools.zyn").writeText("fn helper(x: Int): Int = x * 2\n\nfn useTwice(): Int = helper(helper(1))\n")
        open("import tools.{helper}\n\nfn start(): Int {\n    return helper(3)\n}\nprintln(helper(4) + start())\n")
        val found = (request("workspace/symbol", mapOf("query" to "hlpr")) as List<Map<String, Any?>>).map { it["name"] }
        assertEquals(listOf("helper"), found)
        val item = (request("textDocument/prepareCallHierarchy", at(3, 12)) as List<Map<String, Any?>>).single()
        assertEquals("helper", item["name"])
        val incoming = (request("callHierarchy/incomingCalls", mapOf("item" to item)) as List<Map<String, Any?>>)
            .map { "${(it["from"] as Map<String, Any?>)["name"]} x${(it["fromRanges"] as List<*>).size}" }.sorted()
        assertEquals(listOf("main.zyn x1", "start x1", "useTwice x2"), incoming)
        val start = (request("textDocument/prepareCallHierarchy", at(2, 4)) as List<Map<String, Any?>>).single()
        val outgoing = (request("callHierarchy/outgoingCalls", mapOf("item" to start)) as List<Map<String, Any?>>)
            .map { (it["to"] as Map<String, Any?>)["name"] }
        assertEquals(listOf("helper"), outgoing)
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `Run and Run test code lenses, for editors that can run them`() {
        val source = "fn add(a: Int, b: Int): Int = a + b\n\nfn main() {\n    println(add(1, 2))\n}\n\ntest \"adds\" {\n    assertEq(add(1, 2), 3)\n}\n\ntest \"zero\" {\n    assertEq(add(0, 0), 0)\n}\n"
        fun lenses() = (request("textDocument/codeLens", mapOf("textDocument" to mapOf("uri" to mainUri))) as List<Map<String, Any?>>).map { l ->
            val c = l["command"] as Map<String, Any?>
            "${startOf(l["range"]).first} ${c["title"]} ${c["command"]} ${(c["arguments"] as List<*>).drop(1)}"
        }
        // An editor that hasn't said it can run them gets none (IntelliJ runs them its own way), only "N references"
        open(source)
        assertEquals(listOf("0 3 references zyn.showReferences [0, 3]"), lenses())
        request("initialize", mapOf("initializationOptions" to mapOf("runCommands" to true)))
        assertEquals(
            listOf("0 3 references zyn.showReferences [0, 3]", "2 ▶ Run zyn.run []", "6 ▶ Run all tests zyn.runTests []", "6 ▶ Run test zyn.runTest [adds]", "10 ▶ Run test zyn.runTest [zero]"),
            lenses(),
        )
        // A script: Run above its first line of code
        change("let x = 1\nprintln(x)\n")
        assertEquals(listOf("0 ▶ Run zyn.run []"), lenses())
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `N references above declarations, counting the whole project`() {
        File(dir, "build.zyn").writeText("project {\n    main = \"main.zyn\"\n}\n")
        File(dir, "tools.zyn").writeText("import main.{Shape}\n\nfn helper(x: Int): Int = x * 2\n\nfn twice(s: Shape): Int = helper(helper(1))\n")
        open("""
            interface Shape {
                fn area(): Int
            }
            data Point(x: Int, y: Int)
            enum Color { Red, Green }
            class Square(side: Int) : Shape {
                override fn area(): Int = side * side
                fn unused() {}
            }
            fn main() {
                let p = Point(1, 2)
                println(Square(p.x).area())
            }
        """)
        fun lenses() = (request("textDocument/codeLens", mapOf("textDocument" to mapOf("uri" to mainUri))) as List<Map<String, Any?>>).map { l ->
            "${startOf(l["range"]).first} ${(l["command"] as Map<String, Any?>)["title"]}"
        }
        // Shape: Square's `: Shape`, and tools.zyn's import and parameter type. Not main, variables or fields.
        assertEquals(
            listOf("0 3 references", "1 no references", "3 1 reference", "4 no references", "5 1 reference", "6 1 reference", "7 no references"),
            lenses(),
        )
        // The arguments: where the declaration's name is, for the editor's references view
        val shape = (request("textDocument/codeLens", mapOf("textDocument" to mapOf("uri" to mainUri))) as List<Map<String, Any?>>).first()
        assertEquals(listOf(mainUri, 0, 10), (shape["command"] as Map<String, Any?>)["arguments"])
        // Turned off in the settings
        notify("workspace/didChangeConfiguration", mapOf("settings" to mapOf("zyn" to mapOf("referencesLens" to false))))
        assertEquals(emptyList(), lenses())
        // Clicked in an editor that sends the command to the server: nothing happens
        assertEquals(null, request("workspace/executeCommand", mapOf("command" to "zyn.showReferences", "arguments" to listOf(mainUri, 0, 10))))
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `reference counts are worked out in the background, keeping the last ones meanwhile`() {
        File(dir, "build.zyn").writeText("project {\n    main = \"main.zyn\"\n}\n")
        File(dir, "tools.zyn").writeText("import main.{helper}\n\nfn twice(): Int = helper(helper(1))\n")
        val sentBg = java.util.Collections.synchronizedList(mutableListOf<Map<String, Any?>>())
        val bg = LanguageServer(checkInBackground = true, debounceMillis = 10) { sentBg += it }
        var id = 1
        fun lenses(): List<String> {
            val n = id++
            bg.handle(mapOf("jsonrpc" to "2.0", "id" to n, "method" to "textDocument/codeLens", "params" to mapOf("textDocument" to mapOf("uri" to mainUri))))
            val result = synchronized(sentBg) { sentBg.last { it["id"] == n } }["result"] as List<Map<String, Any?>>
            return result.map { "${startOf(it["range"]).first} ${(it["command"] as Map<String, Any?>)["title"]}" }
        }
        fun refreshes() = synchronized(sentBg) { sentBg.count { it["method"] == "workspace/codeLens/refresh" } }
        bg.handle(mapOf("jsonrpc" to "2.0", "id" to 0, "method" to "initialize", "params" to mapOf(
            "rootUri" to dir.toPath().toUri().toString(),
            "capabilities" to mapOf("workspace" to mapOf("codeLens" to mapOf("refreshSupport" to true))))))
        bg.handle(mapOf("jsonrpc" to "2.0", "method" to "textDocument/didOpen", "params" to mapOf(
            "textDocument" to mapOf("uri" to mainUri, "languageId" to "zyn", "version" to 1, "text" to "fn helper(x: Int): Int = x\nprintln(helper(2))\n"))))
        // No counts yet: they come from the background, which then asks the editor for new lenses
        assertEquals(listOf("0 references"), lenses())
        bg.awaitIdle()
        assertEquals(1, refreshes())
        assertEquals(listOf("0 4 references"), lenses()) // main.zyn's call, and tools.zyn's import and two calls
        // An edit: right away the last count (on the declaration's new line), then the new one
        bg.handle(mapOf("jsonrpc" to "2.0", "method" to "textDocument/didChange", "params" to mapOf(
            "textDocument" to mapOf("uri" to mainUri, "version" to 2),
            "contentChanges" to listOf(mapOf("text" to "// helpers\nfn helper(x: Int): Int = x\nprintln(helper(2))\nprintln(helper(3))\n")))))
        assertEquals(listOf("1 4 references"), lenses())
        bg.awaitIdle()
        assertEquals(2, refreshes())
        assertEquals(listOf("1 5 references"), lenses())
        bg.handle(mapOf("jsonrpc" to "2.0", "method" to "exit"))
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `organize imports on save, when it's turned on`() {
        val source = "jimport java.util.UUID\njimport java.util.Random\njimport java.io.File\n\nprintln(UUID.randomUUID())\nprintln(Random().nextInt(3))\n"
        fun willSave() = request("textDocument/willSaveWaitUntil", mapOf("textDocument" to mapOf("uri" to mainUri), "reason" to 1)) as List<Map<String, Any?>>
        open(source)
        assertEquals(emptyList(), willSave()) // off unless turned on
        notify("workspace/didChangeConfiguration", mapOf("settings" to mapOf("zyn" to mapOf("organizeImportsOnSave" to true))))
        assertEquals(
            "jimport java.util.{Random, UUID}\n\nprintln(UUID.randomUUID())\nprintln(Random().nextInt(3))\n",
            withEdits(source, willSave()),
        )
        change("jimport java.util.UUID\n\nprintln(UUID.randomUUID())\n")
        assertEquals(emptyList(), willSave()) // already organized
        notify("workspace/didChangeConfiguration", mapOf("settings" to mapOf("zyn" to mapOf("organizeImportsOnSave" to false))))
        change(source)
        assertEquals(emptyList(), willSave())
    }

    @Test
    fun `an outline of the file`() {
        open(program)
        val symbols = (request("textDocument/documentSymbol", mapOf("textDocument" to mapOf("uri" to mainUri))) as List<Map<String, Any?>>)
            .map { "${it["name"]}/${it["containerName"]}" }
        assertEquals(listOf("User/null", "greet/null", "Counter/null", "count/Counter", "bump/Counter", "ada/null", "c/null", "names/null"), symbols)
    }

    @Test
    fun `it talks over stdin and stdout`() {
        fun frame(json: String): ByteArray {
            val body = json.toByteArray(Charsets.UTF_8)
            return "Content-Length: ${body.size}\r\n\r\n".toByteArray() + body
        }
        val input = ByteArrayInputStream(
            frame("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""") +
                frame("""{"jsonrpc":"2.0","method":"textDocument/didOpen","params":{"textDocument":{"uri":"file:///tmp/x.zyn","languageId":"zyn","version":1,"text":"println(nope)"}}}""") +
                // Checking happens in the background once typing pauses; a request checks its document right away
                frame("""{"jsonrpc":"2.0","id":3,"method":"textDocument/documentSymbol","params":{"textDocument":{"uri":"file:///tmp/x.zyn"}}}""") +
                frame("""{"jsonrpc":"2.0","id":2,"method":"shutdown"}""") +
                frame("""{"jsonrpc":"2.0","method":"exit"}"""),
        )
        val output = ByteArrayOutputStream()
        assertEquals(0, runLanguageServer(input, output))
        val text = output.toString(Charsets.UTF_8)
        assertContains(text, "\"capabilities\"")
        assertContains(text, "Unknown variable 'nope'")
        assertContains(text, "Content-Length: ")
    }
}
