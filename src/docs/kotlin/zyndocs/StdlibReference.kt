package zyndocs

import zyn.PRELUDE
import zyn.STDLIB_SIGNATURES

/**
 * The standard library reference: every built-in function (from STDLIB_SIGNATURES, the list the type checker
 * uses) and every function of the prelude, grouped by what they work on, each with a description from
 * [DESCRIPTIONS]. A built-in without a description fails the docs build, so the reference is always complete.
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
        Group("result", "Result", "`Result<T, E>` is `Ok(value)` or `Err(error)`; it's written in Zyn, in the prelude every program gets. See [Errors](errors.md)."),
    )

    /** Built-in properties (they're not functions, so they're not in the signature list). */
    private val PROPERTIES = listOf(
        Triple("strings", "String.length", "let length: Int" to "How many characters the string has."),
        Triple("strings", "String.indices", "let indices: Range" to "`0..<length`: the indexes of the characters."),
        Triple("collections", "List.size", "let size: Int" to "How many items the list has."),
        Triple("collections", "List.indices", "let indices: Range" to "`0..<size`: the indexes of the items."),
        Triple("maps", "Map.size", "let size: Int" to "How many entries the map has."),
        Triple("maps", "Map.keys", "let keys: List<K>" to "The keys, in the order they were added."),
        Triple("maps", "Map.values", "let values: List<V>" to "The values, in the order their keys were added."),
        Triple("chars", "Char.code", "let code: Int" to "The character's Unicode number: `'A'.code` is 65."),
    )

    val DESCRIPTIONS = mapOf(
        "panic" to "Stops the program with an error. For bugs, not for failures you expect: use `Result` for those.",
        "assert" to "Stops the program (or fails the test) if `condition` is false.",
        "assertEq" to "Stops the program (or fails the test) if `actual` isn't equal to `expected`, and shows both.",
        "print" to "Prints a value, without a line break.",
        "println" to "Prints a value and a line break (or only the line break).",
        "args" to "The program's command-line arguments. See [Command line](command-line.md#program-arguments).",
        "listOf" to "A read-only list of the items. The same as `[a, b, c]`.",
        "mutableListOf" to "A list that can change. When it starts empty, give the item type: `mutableListOf<String>()`.",
        "mutableMapOf" to "A map that can change. Its types are learned from how it's used, or given: `mutableMapOf<String, Int>()`.",
        "sqrt" to "The square root.",
        "pow" to "`base` to the power of `exponent`.",
        "abs" to "The number without its sign.",
        "floor" to "Rounds down to a whole number.",
        "ceil" to "Rounds up to a whole number.",
        "round" to "Rounds to the nearest whole number.",
        "minOf" to "The smaller of two values.",
        "maxOf" to "The larger of two values.",

        "Iterable.map" to "A list of `transform`'s result for each item.",
        "Iterable.mapIndexed" to "Like `map`, but `transform` also gets each item's index.",
        "Iterable.flatMap" to "Calls `transform` for each item and joins the lists it returns into one.",
        "Iterable.filter" to "The items for which `predicate` is true.",
        "Iterable.forEach" to "Calls `action` for each item.",
        "Iterable.count" to "How many items there are, or how many match `predicate`.",
        "Iterable.any" to "True if there's at least one item, or one that matches `predicate`.",
        "Iterable.all" to "True if every item matches `predicate` (also when there are none).",
        "Iterable.none" to "True if there are no items, or none that match `predicate`.",
        "Iterable.find" to "The first item that matches `predicate`, or `null`.",
        "Iterable.first" to "The first item, or the first that matches `predicate`. Stops the program if there's none.",
        "Iterable.last" to "The last item, or the last that matches `predicate`. Stops the program if there's none.",
        "Iterable.firstOrNull" to "The first item, or `null` if there are none.",
        "Iterable.lastOrNull" to "The last item, or `null` if there are none.",
        "List.indexOf" to "The index of the first item equal to `item`, or -1.",
        "List.contains" to "True if an item is equal to `item`.",
        "Range.contains" to "True if `value` is in the range.",
        "Iterable.isEmpty" to "True if there are no items.",
        "Iterable.isNotEmpty" to "True if there's at least one item.",
        "Iterable.sum" to "The sum of the numbers.",
        "Iterable.sumOf" to "The sum of `selector`'s result for each item.",
        "Iterable.average" to "The average of the numbers.",
        "Iterable.min" to "The smallest item. Stops the program if there are none.",
        "Iterable.max" to "The largest item. Stops the program if there are none.",
        "Iterable.minBy" to "The item for which `selector` gives the smallest value.",
        "Iterable.maxBy" to "The item for which `selector` gives the largest value.",
        "Iterable.minOrNull" to "The smallest item, or `null` if there are none.",
        "Iterable.maxOrNull" to "The largest item, or `null` if there are none.",
        "Iterable.minByOrNull" to "Like `minBy`, or `null` if there are no items.",
        "Iterable.maxByOrNull" to "Like `maxBy`, or `null` if there are no items.",
        "Iterable.sorted" to "The items from smallest to largest.",
        "Iterable.sortedDescending" to "The items from largest to smallest.",
        "Iterable.sortedBy" to "The items sorted by `selector`'s result, smallest first.",
        "Iterable.sortedByDescending" to "The items sorted by `selector`'s result, largest first.",
        "List.reversed" to "The items in the opposite order.",
        "Range.reversed" to "The range backwards: `(1..3).reversed()` is 3, 2, 1.",
        "Range.step" to "Every `step`-th number of the range: `(0..10).step(5)` is 0, 5, 10.",
        "Iterable.take" to "The first `count` items (or all, if there are fewer).",
        "Iterable.drop" to "All items but the first `count`.",
        "Iterable.chunked" to "The items in lists of `size` (the last one may be shorter).",
        "Iterable.distinct" to "The items without repeats, in their first order.",
        "List.flatten" to "A list of lists joined into one list.",
        "Iterable.joinToString" to "The items as one string, with `separator` between them (\", \" if not given). `transform` turns each item into text.",
        "Iterable.fold" to "Starts with `initial` and combines it with each item in turn: `[1, 2, 3].fold(0) { sum, x -> sum + x }` is 6.",
        "Iterable.reduce" to "Like `fold`, starting with the first item. Stops the program if there are none.",
        "Iterable.groupBy" to "A map from each `key` to the items that have it.",
        "Iterable.toList" to "The items in a read-only list.",
        "Iterable.toMutableList" to "The items in a new list that can change.",
        "String.toList" to "The string's characters.",
        "String.toMutableList" to "The string's characters, in a list that can change.",

        "MutableList.add" to "Adds `item` at the end.",
        "MutableList.addAll" to "Adds every item of `items` at the end.",
        "MutableList.insert" to "Puts `item` at `index`, moving the items after it along.",
        "MutableList.removeAt" to "Removes the item at `index` and returns it.",
        "MutableList.remove" to "Removes the first item equal to `item`. True if there was one.",
        "MutableList.clear" to "Removes every item.",

        "Map.containsKey" to "True if the map has `key`.",
        "Map.contains" to "True if the map has `key` (the same as `containsKey`).",
        "Map.getOrDefault" to "The value for `key`, or `default` if there's none. `map[key] ?? default` does the same.",
        "Map.isEmpty" to "True if the map has no entries.",
        "Map.isNotEmpty" to "True if the map has at least one entry.",
        "Map.toMutableMap" to "The entries in a new map that can change.",
        "Map.forEach" to "Calls `action` with each key and value.",
        "Map.map" to "A list of `transform`'s result for each key and value.",
        "Map.filter" to "The entries for which `predicate` is true.",
        "Map.count" to "How many entries there are, or how many match `predicate`.",
        "Map.any" to "True if an entry matches `predicate`.",
        "Map.all" to "True if every entry matches `predicate`.",
        "MutableMap.remove" to "Removes `key` and returns its value, or `null` if it wasn't there.",
        "MutableMap.clear" to "Removes every entry.",

        "String.uppercase" to "The string in capital letters.",
        "String.lowercase" to "The string in small letters.",
        "String.trim" to "The string without spaces (and other whitespace) at the start and end.",
        "String.isEmpty" to "True if the string has no characters.",
        "String.isNotEmpty" to "True if the string has at least one character.",
        "String.isBlank" to "True if the string is empty or only whitespace.",
        "String.contains" to "True if `text` (or `char`) is in the string.",
        "String.startsWith" to "True if the string starts with `prefix`.",
        "String.endsWith" to "True if the string ends with `suffix`.",
        "String.indexOf" to "Where `text` first appears in the string, or -1.",
        "String.split" to "The parts of the string between each `separator`.",
        "String.lines" to "The string's lines.",
        "String.replace" to "The string with every `old` replaced by `new`.",
        "String.reversed" to "The characters in the opposite order.",
        "String.repeat" to "The string `times` times over: `\"ab\".repeat(3)` is \"ababab\".",
        "String.substring" to "The characters from `start` up to (not including) `end`, or to the end of the string.",
        "String.toIntOrNull" to "The string as a whole number, or `null` if it isn't one.",
        "String.toFloatOrNull" to "The string as a number, or `null` if it isn't one.",
        "String.toInt" to "The string as a whole number, as a `Result`: `Err` with a message if it isn't one.",
        "String.toFloat" to "The string as a number, as a `Result`: `Err` with a message if it isn't one.",

        "Char.isDigit" to "True for `'0'` to `'9'` (and other digits).",
        "Char.isLetter" to "True for letters.",
        "Char.isWhitespace" to "True for spaces, tabs and line breaks.",
        "Char.uppercase" to "The character as a capital letter.",
        "Char.lowercase" to "The character as a small letter.",

        "Int.repeat" to "Calls `action` this many times, with 0, 1, 2, ...",
        "Int.toFloat" to "The number as a `Float`.",
        "Float.toInt" to "The number as an `Int`, without its fraction (rounds toward zero).",
        "Int.toString" to "The number as text.",
        "Float.toString" to "The number as text.",
        "Bool.toString" to "`\"true\"` or `\"false\"`.",
        "Char.toString" to "The character as a string.",

        "Result.isOk" to "True for an `Ok`.",
        "Result.isErr" to "True for an `Err`.",
        "Result.getOrElse" to "The value of an `Ok`, or `default` for an `Err`.",
        "Result.getOrNull" to "The value of an `Ok`, or `null` for an `Err`.",
        "Result.errorOrNull" to "The error of an `Err`, or `null` for an `Ok`.",
        "Result.map" to "Changes the value of an `Ok`; an `Err` stays as it is.",
        "Result.mapErr" to "Changes the error of an `Err`; an `Ok` stays as it is.",
        "Result.andThen" to "Runs the next step (which can fail too) if this is an `Ok`.",
        "Result.unwrap" to "The value of an `Ok`. For an `Err`, it stops the program.",
    )

    private val SIGNATURE = Regex("""^fn\s+(?:([A-Za-z]+)(?:<[^>]*(?:<[^>]*>[^>]*)?>)?\.)?([a-zA-Z]+)""")

    private fun groupOf(receiver: String?, name: String): String = when (receiver) {
        null -> "functions"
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
        for (line in STDLIB_SIGNATURES.lines().map { it.trim() }.filter { it.startsWith("fn ") } + prelude) {
            val m = SIGNATURE.find(line) ?: error("Can't read: $line")
            val receiver = m.groupValues[1].ifEmpty { null }
            val name = m.groupValues[2]
            val key = if (receiver == null) name else "$receiver.$name"
            sigs.getOrPut(key) { mutableListOf() } += line
            receivers[key] = receiver to name
        }
        return sigs.map { (key, lines) ->
            val (receiver, name) = receivers.getValue(key)
            Entry(key, groupOf(receiver, name), lines, DESCRIPTIONS[key])
        }
    }

    fun html(md: Markdown): String {
        val entries = entries()
        val missing = entries.filter { it.description == null }.map { it.key }
        if (missing.isNotEmpty()) throw DocsProblem("stdlib: these built-ins need a description in StdlibReference.DESCRIPTIONS: ${missing.joinToString()}")
        val stale = DESCRIPTIONS.keys - entries.map { it.key }.toSet()
        if (stale.isNotEmpty()) throw DocsProblem("stdlib: descriptions of functions that don't exist (any more): ${stale.joinToString()}")

        val sb = StringBuilder()
        for (g in GROUPS) {
            sb.append(md.blocks("## ${g.title}\n\n${g.intro}"))
            sb.append("<div class=\"api-list\">\n")
            for ((group, name, p) in PROPERTIES) if (group == g.id) {
                sb.append(apiEntry(md, name, listOf(p.first), p.second))
            }
            for (e in entries.filter { it.group == g.id }) sb.append(apiEntry(md, e.key, e.signatures, e.description!!))
            if (g.id == "functions") sb.append(apiEntry(md, "PI", listOf("let PI: Float"), "π, 3.141592653589793."))
            sb.append("</div>\n")
        }
        return sb.toString()
    }

    private fun apiEntry(md: Markdown, key: String, signatures: List<String>, description: String): String {
        val id = "api-" + Markdown.slug(key)
        md.sections += Section(id, key)
        md.text.append(signatures.joinToString(" ")).append(' ').append(Markdown.plainText(description)).append('\n')
        return "<div class=\"api\" id=\"$id\"><div class=\"api-name\"><a href=\"#$id\">${escape(key)}</a></div>" +
            signatures.joinToString("") { "<pre class=\"api-sig\"><code class=\"lang-zyn\">${Highlight.zyn(it)}</code></pre>" } +
            "<div class=\"api-doc\">${md.inline(description, 0)}</div></div>\n"
    }
}
