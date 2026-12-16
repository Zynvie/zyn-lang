package zyn

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Zyn's built-in functions.
 *
 * "Methods" take a receiver and work both ways:
 *     list.filter { it > 2 }      as a method
 *     list |> filter { it > 2 }   in a pipe
 *     filter(list) { it > 2 }     as a plain call
 * One name can have different versions for different receivers (contains works on
 * String, List, Range and Map).
 */
class Stdlib(private val interp: Interpreter) {
    private class Method(val arity: IntRange, val body: (receiver: Any, args: List<Any>, pos: Pos) -> Any)

    /** method name → receiver kind (see [kindName]) → implementation */
    private val methods = mutableMapOf<String, MutableMap<String, Method>>()
    private val functions = mutableListOf<NativeFunction>()
    private val constants = mutableMapOf<String, Any>()

    private val seq = arrayOf("List", "Range") // things that hold a sequence of items

    /** Defines everything in [env]. */
    fun install(env: Environment) {
        val noPos = Pos(0, 0)
        for ((name, versions) in methods) {
            val min = versions.values.minOf { it.arity.first } + 1
            val max = versions.values.maxOf { it.arity.last }.let { if (it == Int.MAX_VALUE) it else it + 1 }
            env.define(name, NativeFunction(name, min..max) { _, args, pos -> dispatch(name, args[0], args.drop(1), pos) }, false, noPos)
        }
        for (fn in functions) env.define(fn.name, fn, false, noPos)
        for ((name, value) in constants) env.define(name, value, false, noPos)
    }

    /** Finds a method for `obj.name`, already bound to obj. */
    fun bind(obj: Any, name: String): ZynCallable? {
        val method = methods[name]?.get(kindName(obj)) ?: return null
        return NativeFunction(name, method.arity) { _, args, pos -> method.body(obj, args, pos) }
    }

    private fun dispatch(name: String, receiver: Any, args: List<Any>, pos: Pos): Any {
        val method = methods.getValue(name)[kindName(receiver)]
            ?: throw runtimeError("'$name' can't be used on a ${typeName(receiver)}", pos)
        if (args.size !in method.arity) {
            val n = method.arity.first
            val expected = if (method.arity.first == method.arity.last) "$n" else "${method.arity.first} to ${method.arity.last}"
            throw runtimeError("'$name' takes $expected argument${if (expected == "1") "" else "s"}, but got ${args.size}", pos)
        }
        return method.body(receiver, args, pos)
    }

    private fun method(name: String, vararg receivers: String, arity: IntRange = 0..0, body: (Any, List<Any>, Pos) -> Any) {
        val versions = methods.getOrPut(name) { mutableMapOf() }
        for (r in receivers) versions[r] = Method(arity, body)
    }

    private fun function(name: String, arity: IntRange, body: (List<Any>, Pos) -> Any) {
        functions += NativeFunction(name, arity) { _, args, pos -> body(args, pos) }
    }

    // ---- Argument helpers ------------------------------------------------

    private fun items(v: Any): Iterable<Any> = when (v) {
        is ZynList -> v.items
        is ZynRange -> v
        is String -> v.toList()
        else -> error("not a sequence: ${typeName(v)}")
    }

    private fun list(v: Any): List<Any> = items(v).toList()

    private fun fn(v: Any, name: String, pos: Pos): ZynCallable =
        v as? ZynCallable ?: throw runtimeError("'$name' needs a function, but got ${typeName(v)}", pos)

    private fun int(v: Any, name: String, pos: Pos): Long =
        v as? Long ?: throw runtimeError("'$name' needs an Int, but got ${typeName(v)}", pos)

    private fun str(v: Any, name: String, pos: Pos): String =
        v as? String ?: throw runtimeError("'$name' needs a String, but got ${typeName(v)}", pos)

    private fun num(v: Any, name: String, pos: Pos): Double = when (v) {
        is Long -> v.toDouble()
        is Double -> v
        else -> throw runtimeError("'$name' needs a number, but got ${typeName(v)}", pos)
    }

    private fun call(f: ZynCallable, pos: Pos, vararg args: Any) = interp.callValue(f, args.toList(), pos)

    private fun test(f: ZynCallable, name: String, pos: Pos, vararg args: Any): Boolean {
        val result = interp.callValue(f, args.toList(), pos)
        return result as? Boolean
            ?: throw runtimeError("The function given to '$name' must return a Bool, but returned ${typeName(result)}", pos)
    }

    private fun mutableList(v: Any, name: String, pos: Pos): ZynList {
        val list = v as ZynList
        if (!list.mutable) {
            throw runtimeError("Can't $name: this List is read-only. Create it with mutableListOf() or call .toMutableList()", pos)
        }
        return list
    }

    private fun mutableMap(v: Any, name: String, pos: Pos): ZynMap {
        val map = v as ZynMap
        if (!map.mutable) {
            throw runtimeError("Can't $name: this Map is read-only. Create it with mutableMapOf() or call .toMutableMap()", pos)
        }
        return map
    }

    private fun compare(a: Any, b: Any, pos: Pos) = interp.compareValues(a, b, pos)

    private fun sum(values: List<Any>, name: String, pos: Pos): Any {
        if (values.all { it is Long }) {
            return values.fold(0L) { acc, v ->
                try { Math.addExact(acc, v as Long) } catch (e: ArithmeticException) { throw runtimeError("Int overflow in $name", pos) }
            }
        }
        return values.sumOf { num(it, name, pos) }
    }

    private fun requireNotEmpty(values: List<Any>, name: String, pos: Pos) {
        if (values.isEmpty()) throw runtimeError("'$name' was called on an empty list", pos)
    }

    init {
        sequences()
        listMutation()
        maps()
        strings()
        numbers()
        globals()
        system()
    }

    // ---- Lists and ranges ------------------------------------------------

    private fun sequences() {
        method("map", *seq, arity = 1..1) { r, a, p -> val f = fn(a[0], "map", p); readOnlyList(items(r).map { call(f, p, it) }) }
        method("mapIndexed", *seq, arity = 1..1) { r, a, p ->
            val f = fn(a[0], "mapIndexed", p)
            readOnlyList(items(r).mapIndexed { i, x -> call(f, p, i.toLong(), x) })
        }
        method("flatMap", *seq, arity = 1..1) { r, a, p ->
            val f = fn(a[0], "flatMap", p)
            readOnlyList(items(r).flatMap { x ->
                val result = call(f, p, x)
                (result as? ZynList)?.items ?: throw runtimeError("The function given to 'flatMap' must return a List", p)
            })
        }
        method("filter", *seq, arity = 1..1) { r, a, p -> val f = fn(a[0], "filter", p); readOnlyList(items(r).filter { test(f, "filter", p, it) }) }
        method("forEach", *seq, arity = 1..1) { r, a, p -> val f = fn(a[0], "forEach", p); items(r).forEach { call(f, p, it) } }
        method("count", *seq, arity = 0..1) { r, a, p ->
            if (a.isEmpty()) list(r).size.toLong()
            else { val f = fn(a[0], "count", p); items(r).count { test(f, "count", p, it) }.toLong() }
        }
        method("any", *seq, arity = 0..1) { r, a, p ->
            if (a.isEmpty()) items(r).any() else { val f = fn(a[0], "any", p); items(r).any { test(f, "any", p, it) } }
        }
        method("all", *seq, arity = 1..1) { r, a, p -> val f = fn(a[0], "all", p); items(r).all { test(f, "all", p, it) } }
        method("none", *seq, arity = 0..1) { r, a, p ->
            if (a.isEmpty()) items(r).none() else { val f = fn(a[0], "none", p); items(r).none { test(f, "none", p, it) } }
        }
        method("find", *seq, arity = 1..1) { r, a, p -> val f = fn(a[0], "find", p); items(r).firstOrNull { test(f, "find", p, it) } ?: ZynNull }
        method("first", *seq, arity = 0..1) { r, a, p ->
            if (a.isEmpty()) { val l = list(r); requireNotEmpty(l, "first", p); l.first() }
            else { val f = fn(a[0], "first", p); items(r).firstOrNull { test(f, "first", p, it) } ?: throw runtimeError("'first' found no matching item", p) }
        }
        method("last", *seq, arity = 0..1) { r, a, p ->
            if (a.isEmpty()) { val l = list(r); requireNotEmpty(l, "last", p); l.last() }
            else { val f = fn(a[0], "last", p); list(r).lastOrNull { test(f, "last", p, it) } ?: throw runtimeError("'last' found no matching item", p) }
        }
        method("firstOrNull", *seq) { r, _, _ -> items(r).firstOrNull() ?: ZynNull }
        method("lastOrNull", *seq) { r, _, _ -> list(r).lastOrNull() ?: ZynNull }
        method("indexOf", "List", arity = 1..1) { r, a, _ -> (r as ZynList).items.indexOf(a[0]).toLong() }
        method("contains", "List", arity = 1..1) { r, a, _ -> a[0] in (r as ZynList).items }
        method("contains", "Range", arity = 1..1) { r, a, _ -> val x = a[0]; x is Long && x in (r as ZynRange) }
        method("isEmpty", *seq) { r, _, _ -> !items(r).iterator().hasNext() }
        method("isNotEmpty", *seq) { r, _, _ -> items(r).iterator().hasNext() }

        method("sum", *seq) { r, _, p -> sum(list(r), "sum", p) }
        method("sumOf", *seq, arity = 1..1) { r, a, p -> val f = fn(a[0], "sumOf", p); sum(items(r).map { call(f, p, it) }, "sumOf", p) }
        method("average", *seq) { r, _, p ->
            val l = list(r)
            requireNotEmpty(l, "average", p)
            l.sumOf { num(it, "average", p) } / l.size
        }
        method("min", *seq) { r, _, p -> val l = list(r); requireNotEmpty(l, "min", p); l.reduce { x, y -> if (compare(y, x, p) < 0) y else x } }
        method("max", *seq) { r, _, p -> val l = list(r); requireNotEmpty(l, "max", p); l.reduce { x, y -> if (compare(y, x, p) > 0) y else x } }
        method("minBy", *seq, arity = 1..1) { r, a, p ->
            val f = fn(a[0], "minBy", p); val l = list(r); requireNotEmpty(l, "minBy", p)
            l.map { it to call(f, p, it) }.reduce { x, y -> if (compare(y.second, x.second, p) < 0) y else x }.first
        }
        method("maxBy", *seq, arity = 1..1) { r, a, p ->
            val f = fn(a[0], "maxBy", p); val l = list(r); requireNotEmpty(l, "maxBy", p)
            l.map { it to call(f, p, it) }.reduce { x, y -> if (compare(y.second, x.second, p) > 0) y else x }.first
        }

        method("minOrNull", *seq) { r, _, p -> list(r).reduceOrNull { x, y -> if (compare(y, x, p) < 0) y else x } ?: ZynNull }
        method("maxOrNull", *seq) { r, _, p -> list(r).reduceOrNull { x, y -> if (compare(y, x, p) > 0) y else x } ?: ZynNull }
        method("minByOrNull", *seq, arity = 1..1) { r, a, p ->
            val f = fn(a[0], "minByOrNull", p)
            list(r).map { it to call(f, p, it) }.reduceOrNull { x, y -> if (compare(y.second, x.second, p) < 0) y else x }?.first ?: ZynNull
        }
        method("maxByOrNull", *seq, arity = 1..1) { r, a, p ->
            val f = fn(a[0], "maxByOrNull", p)
            list(r).map { it to call(f, p, it) }.reduceOrNull { x, y -> if (compare(y.second, x.second, p) > 0) y else x }?.first ?: ZynNull
        }

        method("sorted", *seq) { r, _, p -> readOnlyList(list(r).sortedWith { x, y -> compare(x, y, p) }) }
        method("sortedDescending", *seq) { r, _, p -> readOnlyList(list(r).sortedWith { x, y -> compare(y, x, p) }) }
        method("sortedBy", *seq, arity = 1..1) { r, a, p ->
            val f = fn(a[0], "sortedBy", p)
            readOnlyList(list(r).map { it to call(f, p, it) }.sortedWith { x, y -> compare(x.second, y.second, p) }.map { it.first })
        }
        method("sortedByDescending", *seq, arity = 1..1) { r, a, p ->
            val f = fn(a[0], "sortedByDescending", p)
            readOnlyList(list(r).map { it to call(f, p, it) }.sortedWith { x, y -> compare(y.second, x.second, p) }.map { it.first })
        }
        method("reversed", "List") { r, _, _ -> readOnlyList((r as ZynList).items.reversed()) }
        method("reversed", "Range") { r, _, _ -> val range = r as ZynRange; ZynRange(range.last, range.first, -range.step) }
        method("step", "Range", arity = 1..1) { r, a, p ->
            val range = r as ZynRange
            val n = int(a[0], "step", p)
            if (n <= 0) throw runtimeError("step must be positive, but got $n", p)
            range.copy(step = if (range.step > 0) n else -n)
        }
        method("take", *seq, arity = 1..1) { r, a, p -> readOnlyList(items(r).take(nonNegative(a[0], "take", p))) }
        method("drop", *seq, arity = 1..1) { r, a, p -> readOnlyList(items(r).drop(nonNegative(a[0], "drop", p))) }
        method("chunked", *seq, arity = 1..1) { r, a, p ->
            val n = int(a[0], "chunked", p)
            if (n <= 0) throw runtimeError("chunked needs a size above 0", p)
            readOnlyList(items(r).chunked(n.toInt()).map { readOnlyList(it) })
        }
        method("distinct", *seq) { r, _, _ -> readOnlyList(items(r).distinct()) }
        method("flatten", "List") { r, _, p ->
            readOnlyList((r as ZynList).items.flatMap { (it as? ZynList)?.items ?: throw runtimeError("flatten needs a List of Lists", p) })
        }
        method("joinToString", *seq, arity = 0..2) { r, a, p ->
            val separator = if (a.isNotEmpty()) str(a[0], "joinToString", p) else ", "
            val transform = a.getOrNull(1)?.let { fn(it, "joinToString", p) }
            items(r).joinToString(separator) { stringify(if (transform != null) call(transform, p, it) else it) }
        }
        method("fold", *seq, arity = 2..2) { r, a, p -> val f = fn(a[1], "fold", p); items(r).fold(a[0]) { acc, x -> call(f, p, acc, x) } }
        method("reduce", *seq, arity = 1..1) { r, a, p ->
            val f = fn(a[0], "reduce", p); val l = list(r); requireNotEmpty(l, "reduce", p)
            l.reduce { acc, x -> call(f, p, acc, x) }
        }
        method("groupBy", *seq, arity = 1..1) { r, a, p ->
            val f = fn(a[0], "groupBy", p)
            val groups = LinkedHashMap<Any, Any>()
            for (x in items(r)) ((groups.getOrPut(call(f, p, x)) { ZynList(mutableListOf(), false) }) as ZynList).items += x
            ZynMap(groups, mutable = false)
        }
        method("toList", *seq, "String") { r, _, _ -> readOnlyList(items(r).toList()) }
        method("toMutableList", *seq, "String") { r, _, _ -> ZynList(items(r).toMutableList(), mutable = true) }
    }

    /** Strings are shown in quotes in assertion messages, so "1" and 1 look different. */
    private fun show(v: Any): String = if (v is String) "\"$v\"" else stringify(v)

    private fun nonNegative(v: Any, name: String, pos: Pos): Int {
        val n = int(v, name, pos)
        if (n < 0) throw runtimeError("'$name' needs a count of 0 or more, but got $n", pos)
        return n.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    private fun listMutation() {
        method("add", "List", arity = 1..1) { r, a, p -> mutableList(r, "add", p).items.add(a[0]); Unit }
        method("addAll", "List", arity = 1..1) { r, a, p ->
            val other = a[0] as? ZynList ?: throw runtimeError("addAll needs a List", p)
            mutableList(r, "addAll", p).items.addAll(other.items); Unit
        }
        method("insert", "List", arity = 2..2) { r, a, p ->
            val list = mutableList(r, "insert", p)
            val i = int(a[0], "insert", p)
            if (i < 0 || i > list.items.size) throw runtimeError("Index $i is out of bounds for inserting into a List of size ${list.items.size}", p)
            list.items.add(i.toInt(), a[1]); Unit
        }
        method("removeAt", "List", arity = 1..1) { r, a, p ->
            val list = mutableList(r, "removeAt", p)
            list.items.removeAt(checkIndex(list, int(a[0], "removeAt", p), p))
        }
        method("remove", "List", arity = 1..1) { r, a, p -> mutableList(r, "remove", p).items.remove(a[0]) }
        method("clear", "List") { r, _, p -> mutableList(r, "clear", p).items.clear() }
    }

    fun checkIndex(list: ZynList, i: Long, pos: Pos): Int {
        if (i < 0 || i >= list.items.size) {
            throw runtimeError("Index $i is out of bounds for a List of size ${list.items.size}", pos)
        }
        return i.toInt()
    }

    // ---- Maps ------------------------------------------------------------

    private fun maps() {
        fun entries(r: Any) = (r as ZynMap).entries.entries
        method("containsKey", "Map", arity = 1..1) { r, a, _ -> (r as ZynMap).entries.containsKey(a[0]) }
        method("contains", "Map", arity = 1..1) { r, a, _ -> (r as ZynMap).entries.containsKey(a[0]) }
        method("getOrDefault", "Map", arity = 2..2) { r, a, _ -> (r as ZynMap).entries[a[0]] ?: a[1] }
        method("isEmpty", "Map") { r, _, _ -> (r as ZynMap).entries.isEmpty() }
        method("isNotEmpty", "Map") { r, _, _ -> (r as ZynMap).entries.isNotEmpty() }
        method("remove", "Map", arity = 1..1) { r, a, p -> mutableMap(r, "remove", p).entries.remove(a[0]) ?: ZynNull }
        method("clear", "Map") { r, _, p -> mutableMap(r, "clear", p).entries.clear() }
        method("toMutableMap", "Map") { r, _, _ -> ZynMap(LinkedHashMap((r as ZynMap).entries), mutable = true) }

        // Lambdas over maps get (key, value)
        method("forEach", "Map", arity = 1..1) { r, a, p -> val f = fn(a[0], "forEach", p); entries(r).forEach { call(f, p, it.key, it.value) } }
        method("map", "Map", arity = 1..1) { r, a, p -> val f = fn(a[0], "map", p); readOnlyList(entries(r).map { call(f, p, it.key, it.value) }) }
        method("filter", "Map", arity = 1..1) { r, a, p ->
            val f = fn(a[0], "filter", p)
            val result = LinkedHashMap<Any, Any>()
            for (e in entries(r)) if (test(f, "filter", p, e.key, e.value)) result[e.key] = e.value
            ZynMap(result, mutable = false)
        }
        method("count", "Map", arity = 0..1) { r, a, p ->
            if (a.isEmpty()) entries(r).size.toLong()
            else { val f = fn(a[0], "count", p); entries(r).count { test(f, "count", p, it.key, it.value) }.toLong() }
        }
        method("any", "Map", arity = 1..1) { r, a, p -> val f = fn(a[0], "any", p); entries(r).any { test(f, "any", p, it.key, it.value) } }
        method("all", "Map", arity = 1..1) { r, a, p -> val f = fn(a[0], "all", p); entries(r).all { test(f, "all", p, it.key, it.value) } }
    }

    // ---- Strings and characters ------------------------------------------

    private fun strings() {
        fun s(r: Any) = r as String
        method("uppercase", "String") { r, _, _ -> s(r).uppercase() }
        method("lowercase", "String") { r, _, _ -> s(r).lowercase() }
        method("trim", "String") { r, _, _ -> s(r).trim() }
        method("isEmpty", "String") { r, _, _ -> s(r).isEmpty() }
        method("isNotEmpty", "String") { r, _, _ -> s(r).isNotEmpty() }
        method("isBlank", "String") { r, _, _ -> s(r).isBlank() }
        method("utf8Size", "String") { r, _, _ -> zyn.runtime.Std.string_utf8Size(s(r)) }
        method("contains", "String", arity = 1..1) { r, a, p ->
            when (val x = a[0]) {
                is Char -> x in s(r)
                else -> str(x, "contains", p) in s(r)
            }
        }
        method("startsWith", "String", arity = 1..1) { r, a, p -> s(r).startsWith(str(a[0], "startsWith", p)) }
        method("endsWith", "String", arity = 1..1) { r, a, p -> s(r).endsWith(str(a[0], "endsWith", p)) }
        method("indexOf", "String", arity = 1..1) { r, a, p -> s(r).indexOf(str(a[0], "indexOf", p)).toLong() }
        method("split", "String", arity = 1..1) { r, a, p -> readOnlyList(s(r).split(str(a[0], "split", p))) }
        method("lines", "String") { r, _, _ -> readOnlyList(s(r).lines()) }
        method("replace", "String", arity = 2..2) { r, a, p -> s(r).replace(str(a[0], "replace", p), str(a[1], "replace", p)) }
        method("reversed", "String") { r, _, _ -> s(r).reversed() }
        method("repeat", "String", arity = 1..1) { r, a, p -> s(r).repeat(nonNegative(a[0], "repeat", p)) }
        method("substring", "String", arity = 1..2) { r, a, p ->
            val text = s(r)
            val start = int(a[0], "substring", p)
            val end = if (a.size > 1) int(a[1], "substring", p) else text.length.toLong()
            if (start < 0 || end > text.length || start > end) {
                throw runtimeError("substring($start, $end) is out of bounds for a String of length ${text.length}", p)
            }
            text.substring(start.toInt(), end.toInt())
        }
        method("toIntOrNull", "String") { r, _, _ -> s(r).trim().toLongOrNull() ?: ZynNull }
        method("toFloatOrNull", "String") { r, _, _ -> s(r).trim().toDoubleOrNull() ?: ZynNull }

        fun c(r: Any) = r as Char
        method("isDigit", "Char") { r, _, _ -> c(r).isDigit() }
        method("isLetter", "Char") { r, _, _ -> c(r).isLetter() }
        method("isWhitespace", "Char") { r, _, _ -> c(r).isWhitespace() }
        method("uppercase", "Char") { r, _, _ -> c(r).uppercaseChar() }
        method("lowercase", "Char") { r, _, _ -> c(r).lowercaseChar() }
    }

    // ---- Numbers ---------------------------------------------------------

    private fun numbers() {
        // repeat(3) { ... } runs the lambda 3 times, passing 0, 1, 2. ("ab".repeat(3) is in strings().)
        method("repeat", "Int", arity = 1..1) { r, a, p ->
            val action = fn(a[0], "repeat", p)
            for (i in 0 until r as Long) call(action, p, i)
        }
        method("toFloat", "Int") { r, _, _ -> (r as Long).toDouble() }
        method("toChar", "Int") { r, _, p -> javaCall(p) { zyn.runtime.Std.int_toChar(r as Long) } }
        method("toInt", "Float") { r, _, _ -> (r as Double).toLong() }
        method("toString", "Int", "Float", "Bool", "Char") { r, _, _ -> stringify(r) }

        // The command-line arguments: zyn run app.zyn a b c → [a, b, c]
        function("args", 0..0) { _, _ -> readOnlyList(interp.programArgs) }
        function("sqrt", 1..1) { a, p -> sqrt(num(a[0], "sqrt", p)) }
        function("pow", 2..2) { a, p -> num(a[0], "pow", p).pow(num(a[1], "pow", p)) }
        function("abs", 1..1) { a, p ->
            when (val x = a[0]) {
                is Long -> if (x == Long.MIN_VALUE) throw runtimeError("Int overflow", p) else abs(x)
                else -> abs(num(x, "abs", p))
            }
        }
        function("floor", 1..1) { a, p -> floor(num(a[0], "floor", p)).toLong() }
        function("ceil", 1..1) { a, p -> ceil(num(a[0], "ceil", p)).toLong() }
        // Halves round up (2.5 → 3), the same on every backend
        function("round", 1..1) { a, p -> Math.round(num(a[0], "round", p)) }
        function("minOf", 2..2) { a, p -> if (compare(a[1], a[0], p) < 0) a[1] else a[0] }
        function("maxOf", 2..2) { a, p -> if (compare(a[1], a[0], p) > 0) a[1] else a[0] }
        constants["PI"] = Math.PI
    }

    // ---- The system: files, other programs, the environment, exit ----------
    // The JVM runtime's versions (Std.java), so both give the same results and messages.

    /** A value from the JVM runtime as the interpreter's: lists, and null. */
    private fun fromJava(v: Any?): Any = when (v) {
        null -> ZynNull
        is List<*> -> readOnlyList(v.map { fromJava(it) })
        else -> v
    }

    /** Runs a JVM runtime function, turning its errors into Zyn runtime errors at [pos]. */
    private fun javaCall(pos: Pos, f: () -> Any?): Any = try {
        fromJava(f())
    } catch (e: zyn.runtime.ZynException) {
        throw ZynError(e.kind, e.message ?: "", pos)
    }

    private fun system() {
        function("exit", 1..1) { a, p -> throw ProgramExit(int(a[0], "exit", p).toInt(), p) }
        function("__eprint", 1..1) { a, p -> zyn.runtime.Std.fn___eprint(str(a[0], "eprint", p)); Unit }
        function("env", 1..1) { a, p -> fromJava(System.getenv(str(a[0], "env", p))) }
        function("readLine", 0..0) { _, p -> javaCall(p) { zyn.runtime.Std.fn_readLine() } }
        function("readInput", 0..1) { a, p ->
            javaCall(p) { if (a.isEmpty()) zyn.runtime.Std.fn_readInput() else zyn.runtime.Std.fn_readInput(int(a[0], "readInput", p)) }
        }
        function("fileExists", 1..1) { a, p -> zyn.runtime.Std.fn_fileExists(str(a[0], "fileExists", p)) }
        function("isDirectory", 1..1) { a, p -> zyn.runtime.Std.fn_isDirectory(str(a[0], "isDirectory", p)) }
        function("__readFile", 1..1) { a, p -> javaCall(p) { zyn.runtime.Std.fn___readFile(str(a[0], "readFile", p)) } }
        function("__writeFile", 2..2) { a, p -> javaCall(p) { zyn.runtime.Std.fn___writeFile(str(a[0], "writeFile", p), str(a[1], "writeFile", p)) } }
        function("__listFiles", 1..1) { a, p -> javaCall(p) { zyn.runtime.Std.fn___listFiles(str(a[0], "listFiles", p)) } }
        function("__makeDirectory", 1..1) { a, p -> javaCall(p) { zyn.runtime.Std.fn___makeDirectory(str(a[0], "makeDirectory", p)) } }
        function("__deleteFile", 1..1) { a, p -> javaCall(p) { zyn.runtime.Std.fn___deleteFile(str(a[0], "deleteFile", p)) } }
        function("__runCommand", 1..1) { a, p ->
            val command = (a[0] as ZynList).items.map { str(it, "runCommand", p) }
            javaCall(p) { zyn.runtime.Std.fn___runCommand(command) }
        }
        function("__catch", 1..1) { a, p ->
            val action = fn(a[0], "runCatching", p)
            fromJava(try {
                call(action, p)
                null
            } catch (e: ZynError) {
                e.message
            } catch (e: StackOverflowError) {
                "Stack overflow. Is there a recursion without an end?"
            })
        }
        function("__runAttached", 1..1) { a, p ->
            val command = (a[0] as ZynList).items.map { str(it, "runAttached", p) }
            javaCall(p) { zyn.runtime.Std.fn___runAttached(command) }
        }
        function("__startProcess", 1..1) { a, p ->
            val command = (a[0] as ZynList).items.map { str(it, "startProcess", p) }
            javaCall(p) { zyn.runtime.Std.fn___startProcess(command) }
        }
        function("__processWrite", 2..2) { a, p -> javaCall(p) { zyn.runtime.Std.fn___processWrite(int(a[0], "write", p), str(a[1], "write", p)) } }
        function("__processReadLine", 1..1) { a, p -> javaCall(p) { zyn.runtime.Std.fn___processReadLine(int(a[0], "readLine", p)) } }
        function("__processCloseInput", 1..1) { a, p -> javaCall(p) { zyn.runtime.Std.fn___processCloseInput(int(a[0], "closeInput", p)); Unit } }
        function("__processWait", 1..1) { a, p -> javaCall(p) { zyn.runtime.Std.fn___processWait(int(a[0], "wait", p)) } }
    }

    // ---- Creating collections --------------------------------------------

    private fun globals() {
        function("panic", 1..1) { a, p -> throw ZynError("Panic", stringify(a[0]), p) }
        function("assert", 1..2) { a, p ->
            if (a[0] != true) throw ZynError("Assertion failed", if (a.size > 1) stringify(a[1]) else "the condition was false", p)
        }
        function("assertEq", 2..2) { a, p ->
            if (!interp.valuesEqual(a[0], a[1])) {
                throw ZynError("Assertion failed", "expected ${show(a[1])}, but got ${show(a[0])}", p)
            }
        }
        function("listOf", 0..Int.MAX_VALUE) { a, _ -> readOnlyList(a) }
        function("mutableListOf", 0..Int.MAX_VALUE) { a, _ -> ZynList(a.toMutableList(), mutable = true) }
        function("mutableMapOf", 0..0) { _, _ -> ZynMap(LinkedHashMap(), mutable = true) }
    }
}
