package zyndocs

import zyn.PRELUDE
import zyn.STDLIB_SIGNATURES

/**
 * The standard library reference: every built-in function (from STDLIB_SIGNATURES, the list the type checker
 * uses) and every function of the prelude, grouped by what they work on, each with a description from
 * STDLIB_DOCS. A built-in without a description fails the docs build, so the reference is always complete.
 */
object StdlibReference {
    class Entry(val key: String, val group: String, val signatures: List<String>, val description: String?)

    private class Group(val id: String, val title: String, val intro: String)

    private val GROUPS = listOf(
        Group("functions", "Functions", "Called on their own: `println(x)`, `sqrt(2.0)`. Also the constant `PI`."),
        Group("collections", "Lists and ranges", "`Iterable` means any of `List`, `MutableList` and `Range`. Every one of these also works in a pipe (`list |> filter { it > 2 }`) and as a plain call (`filter(list) { it > 2 }`)."),
        Group("mutable-lists", "Mutable lists", "Only for lists made with `mutableListOf()` or `.toMutableList()`. Items are also changed with `list[i] = value`."),
        Group("maps", "Maps", "Look values up with `map[key]`, which gives `null` for a missing key. Lambdas get the key and the value: `map.filter { key, value -> value > 1 }`."),
        Group("mutable-maps", "Mutable maps", "Only for maps made with `mutableMapOf()` or `.toMutableMap()`. Set values with `map[key] = value`."),
        Group("strings", "Strings", "Strings never change: these functions return new ones."),
        Group("chars", "Chars", ""),
        Group("numbers", "Numbers and conversions", "`Int` is a 64-bit whole number, `Float` a 64-bit floating point number. They don't convert by themselves: use these."),
        Group("system", "Input, files and other programs", "Paths are relative to the folder the program runs in, and files are read and written as UTF-8. Whatever can fail returns a `Result` whose error is a message saying what went wrong, like `'notes.txt' doesn't exist`. They work the same in every backend."),
        Group("result", "Result", "`Result<T, E>` is `Ok(value)` or `Err(error)`; it's written in Zyn, in the prelude every program gets. See [Errors](errors.md)."),
    )

    /** Built-in properties (they're not functions, so they're not in the signature list). */


    private val SIGNATURE = Regex("""^fn\s+(?:([A-Za-z]+)(?:<[^>]*(?:<[^>]*>[^>]*)?>)?\.)?([a-zA-Z][a-zA-Z0-9]*)""")

    private val SYSTEM = setOf("eprint", "eprintln", "exit", "env", "fileExists", "isDirectory", "readFile", "writeFile", "listFiles", "makeDirectory", "deleteFile", "runCommand", "runAttached", "readLine", "readInput")

    private fun groupOf(receiver: String?, name: String): String = when (receiver) {
        null -> if (name in SYSTEM) "system" else "functions"
        "Iterable", "List", "Range" -> "collections"
        "MutableList" -> "mutable-lists"
        "Map" -> "maps"
        "MutableMap" -> "mutable-maps"
        "String" -> if (name == "toList" || name == "toMutableList") "collections" else "strings"
        "Char" -> if (name == "toString") "numbers" else "chars"
        "Int", "Float", "Bool" -> "numbers"
        "Result" -> "result"
        else -> error("No group for $receiver.$name")
    }

    /** Every built-in and prelude function, in order, with overloads together. */
    fun entries(): List<Entry> {
        val sigs = linkedMapOf<String, MutableList<String>>()
        val receivers = mutableMapOf<String, Pair<String?, String>>()
        val prelude = PRELUDE.lines().filter { it.startsWith("fn ") }.map { it.substringBefore(" = ").substringBefore(" {").trim() }
        // Names starting with __ are the prelude's helpers, not for programs
        for (line in (STDLIB_SIGNATURES.lines().map { it.trim() } + prelude).filter { it.startsWith("fn ") && !it.startsWith("fn __") }) {
            val m = SIGNATURE.find(line) ?: error("Can't read: $line")
            val receiver = m.groupValues[1].ifEmpty { null }
            val name = m.groupValues[2]
            val key = if (receiver == null) name else "$receiver.$name"
            sigs.getOrPut(key) { mutableListOf() } += line
            receivers[key] = receiver to name
        }
        return sigs.map { (key, lines) ->
            val (receiver, name) = receivers.getValue(key)
            Entry(key, groupOf(receiver, name), lines, zyn.STDLIB_DOCS[key])
        }
    }

    fun html(md: Markdown): String {
        val entries = entries()
        val missing = entries.filter { it.description == null }.map { it.key }
        if (missing.isNotEmpty()) throw DocsProblem("stdlib: these built-ins need a description in STDLIB_DOCS (src/main/kotlin/zyn/StdlibDocs.kt): ${missing.joinToString()}")
        val stale = zyn.STDLIB_DOCS.keys - entries.map { it.key }.toSet()
        if (stale.isNotEmpty()) throw DocsProblem("stdlib: descriptions of functions that don't exist (any more): ${stale.joinToString()}")

        val sb = StringBuilder()
        for (g in GROUPS) {
            sb.append(md.blocks("## ${g.title}\n\n${g.intro}"))
            sb.append("<div class=\"api-list\">\n")
            for ((group, name, p) in zyn.STDLIB_PROPERTY_DOCS) if (group == g.id) {
                sb.append(apiEntry(md, name, listOf(p.first), p.second))
            }
            for (e in entries.filter { it.group == g.id }) sb.append(apiEntry(md, e.key, e.signatures, e.description!!))
            if (g.id == "functions") sb.append(apiEntry(md, "PI", listOf("let PI: Float"), "π, 3.141592653589793."))
            if (g.id == "strings") sb.append(apiEntry(md, "StringBuilder", STRING_BUILDER, zyn.STRING_BUILDER_DOC))
            if (g.id == "system") sb.append(apiEntry(md, "CommandResult", listOf("data CommandResult(exitCode: Int, output: String, errorOutput: String)"), zyn.COMMAND_RESULT_DOC))
            sb.append("</div>\n")
        }
        return sb.toString()
    }

    private val STRING_BUILDER = listOf(
        "class StringBuilder",
        "fn append(value: Any?): StringBuilder",
        "fn appendLine(value: Any?): StringBuilder",
        "var length: Int",
        "fn isEmpty(): Bool",
        "fn clear()",
        "fn toString(): String",
    )

    private fun apiEntry(md: Markdown, key: String, signatures: List<String>, description: String): String {
        val id = "api-" + Markdown.slug(key)
        md.sections += Section(id, key)
        md.text.append(signatures.joinToString(" ")).append(' ').append(Markdown.plainText(description)).append('\n')
        return "<div class=\"api\" id=\"$id\"><div class=\"api-name\"><a href=\"#$id\">${escape(key)}</a></div>" +
            signatures.joinToString("") { "<pre class=\"api-sig\"><code class=\"lang-zyn\">${Highlight.zyn(it)}</code></pre>" } +
            "<div class=\"api-doc\">${md.inline(description, 0)}</div></div>\n"
    }
}
