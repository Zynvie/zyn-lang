package zyn

/**
 * A small JSON reader and writer, for the language server's messages (so Zyn needs no JSON library).
 * Objects are Maps, arrays Lists, numbers Long or Double, and null is null.
 */
object Json {
    fun parse(text: String): Any? = Reader(text).run {
        val v = value()
        skipSpace()
        if (i < text.length) fail("Unexpected '${text[i]}'")
        v
    }

    fun write(value: Any?): String = StringBuilder().also { write(value, it) }.toString()

    private fun write(v: Any?, sb: StringBuilder) {
        when (v) {
            null -> sb.append("null")
            is String -> string(v, sb)
            is Boolean, is Int, is Long -> sb.append(v)
            is Double -> if (v.isFinite()) sb.append(if (v == Math.floor(v) && Math.abs(v) < 1e15) v.toLong().toString() else v.toString()) else sb.append("null")
            is Number -> sb.append(v.toString())
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, value) in v) {
                    if (!first) sb.append(',')
                    first = false
                    string(k.toString(), sb)
                    sb.append(':')
                    write(value, sb)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (item in v) {
                    if (!first) sb.append(',')
                    first = false
                    write(item, sb)
                }
                sb.append(']')
            }
            else -> string(v.toString(), sb)
        }
    }

    private fun string(s: String, sb: StringBuilder) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        sb.append('"')
    }

    private class Reader(val text: String) {
        var i = 0

        fun fail(message: String): Nothing = throw IllegalArgumentException("Bad JSON at $i: $message")

        fun skipSpace() {
            while (i < text.length && text[i].isWhitespace()) i++
        }

        fun value(): Any? {
            skipSpace()
            if (i >= text.length) fail("Unexpected end")
            return when (val c = text[i]) {
                '{' -> obj()
                '[' -> array()
                '"' -> str()
                't' -> word("true", true)
                'f' -> word("false", false)
                'n' -> word("null", null)
                else -> if (c == '-' || c.isDigit()) number() else fail("Unexpected '$c'")
            }
        }

        fun word(w: String, v: Any?): Any? {
            if (!text.startsWith(w, i)) fail("Expected $w")
            i += w.length
            return v
        }

        fun obj(): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>()
            i++
            skipSpace()
            if (text.getOrNull(i) == '}') { i++; return m }
            while (true) {
                skipSpace()
                val k = str()
                skipSpace()
                if (text.getOrNull(i) != ':') fail("Expected ':'")
                i++
                m[k] = value()
                skipSpace()
                when (text.getOrNull(i)) {
                    ',' -> i++
                    '}' -> { i++; return m }
                    else -> fail("Expected ',' or '}'")
                }
            }
        }

        fun array(): List<Any?> {
            val l = ArrayList<Any?>()
            i++
            skipSpace()
            if (text.getOrNull(i) == ']') { i++; return l }
            while (true) {
                l += value()
                skipSpace()
                when (text.getOrNull(i)) {
                    ',' -> i++
                    ']' -> { i++; return l }
                    else -> fail("Expected ',' or ']'")
                }
            }
        }

        fun str(): String {
            if (text.getOrNull(i) != '"') fail("Expected a string")
            i++
            val sb = StringBuilder()
            while (true) {
                if (i >= text.length) fail("Unterminated string")
                val c = text[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        when (val e = text[i++]) {
                            'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r')
                            'b' -> sb.append('\b'); 'f' -> sb.append('\u000c')
                            'u' -> { sb.append(text.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                            else -> sb.append(e)
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        fun number(): Number {
            val start = i
            if (text[i] == '-') i++
            while (i < text.length && (text[i].isDigit() || text[i] in ".eE+-")) i++
            val s = text.substring(start, i)
            return if (s.any { it in ".eE" }) s.toDouble() else s.toLong()
        }
    }
}
