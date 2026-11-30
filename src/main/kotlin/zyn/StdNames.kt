package zyn

/**
 * How built-in functions are named in the compilers' runtimes (Std.java for the JVM, zyn.c natively):
 *   fn_listOf, seq_take (List or Range), list_add, map_keys, string_uppercase, char_isDigit, ...
 * Both compilers use this, so a new built-in only needs implementing in each runtime.
 */
fun stdPrefix(receiver: Type?): String {
    if (receiver == null) return "fn"
    val n = norm(receiver) as? SimpleType ?: error("Unexpected built-in receiver $receiver")
    return when (n.name) {
        "Iterable" -> "seq"
        "List", "MutableList" -> "list"
        "Map", "MutableMap" -> "map"
        "Range" -> "range"
        "String" -> "string"
        "Char" -> "char"
        "Int" -> "int"
        "Float" -> "float"
        "Bool" -> "bool"
        else -> error("Unexpected built-in receiver ${n.name}")
    }
}

fun stdName(sig: Sig): String = stdPrefix(sig.receiver) + "_" + sig.name

/** True if the built-in takes a function, like filter { ... }. Those come with lambdas (milestone 3). */
fun takesFunction(sig: Sig): Boolean = sig.params.any { norm(it.type) is FnType }

/** The element types of something a `for` loop can go through, by number of loop variables. */
fun loopTypes(iterable: Type, names: Int): List<Type> {
    val t = norm(iterable) as SimpleType
    return when (t.name) {
        "Map", "MutableMap" -> t.args
        "List", "MutableList" -> if (names == 2) listOf(Types.INT, t.args[0]) else listOf(t.args[0])
        "String" -> if (names == 2) listOf(Types.INT, Types.CHAR) else listOf(Types.CHAR)
        else -> if (names == 2) listOf(Types.INT, Types.INT) else listOf(Types.INT) // Range
    }
}

/** The element type that `x[i]` gives, and that `x[i] = ...` stores. */
fun elementType(collection: Type): Type {
    val t = norm(collection) as SimpleType
    return when (t.name) {
        "List", "MutableList" -> t.args[0]
        "Map", "MutableMap" -> t.args[1]
        else -> Types.CHAR // String
    }
}
