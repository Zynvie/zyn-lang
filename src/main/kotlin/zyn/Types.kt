package zyn

/**
 * Types used by the type checker.
 *
 *   SimpleType("Int"), SimpleType("List", [Int])   named types, built-in or declared
 *   FnType([Int], Bool)                             (Int) -> Bool
 *   NullableType(String)                            String?
 *   ParamType("T")                                  a generic parameter, inside the function that declares it
 *   VarType                                         an unknown that inference fills in, e.g. the T of a call to listOf()
 *   ErrorType                                       the type of something that already has an error; fits anywhere
 */
sealed class Type {
    override fun toString(): String = show(this)
}

data class SimpleType(val name: String, val args: List<Type> = emptyList()) : Type() {
    override fun toString() = show(this)
}

data class FnType(val params: List<Type>, val ret: Type) : Type() {
    override fun toString() = show(this)
}

data class NullableType(val inner: Type) : Type() {
    override fun toString() = show(this)
}

data class ParamType(val name: String) : Type() {
    override fun toString() = show(this)
}

class VarType(val id: Int) : Type() {
    var bound: Type? = null
}

object ErrorType : Type()

object Types {
    val INT = SimpleType("Int")
    val FLOAT = SimpleType("Float")
    val BOOL = SimpleType("Bool")
    val STRING = SimpleType("String")
    val CHAR = SimpleType("Char")
    val UNIT = SimpleType("Unit")
    val RANGE = SimpleType("Range")
    val ANY = SimpleType("Any")
    val NOTHING = SimpleType("Nothing")

    /** The type of the `null` literal. */
    val NULL = NullableType(NOTHING)

    fun list(t: Type) = SimpleType("List", listOf(t))
    fun mutableList(t: Type) = SimpleType("MutableList", listOf(t))
    fun map(k: Type, v: Type) = SimpleType("Map", listOf(k, v))
}

/** Follows bound VarTypes, and flattens `T??` to `T?`. */
fun norm(type: Type): Type {
    var t = type
    while (t is VarType && t.bound != null) t = t.bound!!
    if (t is NullableType) {
        val inner = norm(t.inner)
        return if (inner is NullableType || inner is ErrorType) inner else NullableType(inner)
    }
    return t
}

fun nullable(t: Type): Type = when (val n = norm(t)) {
    is NullableType, is ErrorType -> n
    else -> NullableType(n)
}

fun nonNull(t: Type): Type = when (val n = norm(t)) {
    is NullableType -> norm(n.inner)
    else -> n
}

fun isNullable(t: Type) = norm(t) is NullableType

/** Replaces generic parameters, e.g. T → Int. */
fun substitute(t: Type, map: Map<String, Type>): Type = when (val n = norm(t)) {
    is ParamType -> map[n.name] ?: n
    is SimpleType -> if (n.args.isEmpty()) n else SimpleType(n.name, n.args.map { substitute(it, map) })
    is FnType -> FnType(n.params.map { substitute(it, map) }, substitute(n.ret, map))
    is NullableType -> nullable(substitute(n.inner, map))
    else -> n
}

/** How a type is written in error messages. Unknown types show as `?`. */
fun show(t: Type): String = when (val n = norm(t)) {
    is SimpleType -> {
        val name = if ('.' in n.name) JavaInterop.shortName(n.name) else n.name // a Java class
        if (n.args.isEmpty()) name else name + n.args.joinToString(", ", "<", ">") { show(it) }
    }
    is FnType -> n.params.joinToString(", ", "(", ")") { show(it) } + " -> " + show(n.ret)
    is NullableType -> when (val inner = norm(n.inner)) {
        Types.NOTHING -> "null"
        is FnType -> "(${show(inner)})?"
        else -> show(inner) + "?"
    }
    is ParamType -> n.name
    is VarType, is ErrorType -> "?"
}

/**
 * Decides if one type can be used where another is expected, filling in unknown VarTypes on the way.
 * Bindings are recorded on a trail, so a failed attempt can be undone.
 */
class Unifier {
    /** The direct supertypes of a class type (its superclass and interfaces). Set by the checker. */
    var supertypes: (SimpleType) -> List<SimpleType> = { emptyList() }

    private var nextId = 0
    private val trail = mutableListOf<VarType>()

    fun fresh() = VarType(nextId++)

    fun mark() = trail.size

    fun undo(mark: Int) {
        while (trail.size > mark) trail.removeAt(trail.size - 1).bound = null
    }

    /** True if [actual] fits where [expected] is wanted. Undoes its bindings if not. */
    fun assignable(actual: Type, expected: Type): Boolean {
        val m = mark()
        val ok = sub(actual, expected)
        if (!ok) undo(m)
        return ok
    }

    /** True if the two types are the same (after filling in unknowns). */
    fun same(a: Type, b: Type): Boolean {
        val m = mark()
        val ok = sub(a, b) && sub(b, a)
        if (!ok) undo(m)
        return ok
    }

    private fun bind(v: VarType, t: Type): Boolean {
        if (occurs(v, t)) return false
        v.bound = t
        trail += v
        return true
    }

    private fun occurs(v: VarType, t: Type): Boolean = when (val n = norm(t)) {
        is VarType -> n === v
        is SimpleType -> n.args.any { occurs(v, it) }
        is FnType -> n.params.any { occurs(v, it) } || occurs(v, n.ret)
        is NullableType -> occurs(v, n.inner)
        else -> false
    }

    private fun sub(actual: Type, expected: Type): Boolean {
        val a = norm(actual)
        val b = norm(expected)
        if (a === b) return true
        if (a is ErrorType || b is ErrorType) return true
        if (a == Types.NOTHING) return true // Nothing fits anywhere (and teaches us nothing)
        if (a is VarType) return bind(a, b)
        if (b is VarType) return bind(b, a)

        if (b is NullableType) {
            if (a is NullableType) return a.inner == Types.NOTHING || sub(a.inner, b.inner)
            return sub(a, b.inner)
        }
        if (a is NullableType) return false
        if (b == Types.ANY) return true

        return when {
            a is SimpleType && b is SimpleType -> simpleSub(a, b)
            a is FnType && b is FnType ->
                a.params.size == b.params.size &&
                    b.params.zip(a.params).all { (bp, ap) -> sub(bp, ap) } && // parameters go the other way
                    sub(a.ret, b.ret)
            a is ParamType && b is ParamType -> a.name == b.name
            else -> false
        }
    }

    private fun invariant(a: Type, b: Type) = sub(a, b) && sub(b, a)

    private fun simpleSub(a: SimpleType, b: SimpleType): Boolean {
        if (a.name == b.name) {
            if (a.args.size != b.args.size) return false
            return when (a.name) {
                "MutableList" -> invariant(a.args[0], b.args[0])
                "MutableMap" -> invariant(a.args[0], b.args[0]) && invariant(a.args[1], b.args[1])
                "Map" -> invariant(a.args[0], b.args[0]) && sub(a.args[1], b.args[1])
                // Read-only lists and records can't be changed, so List<Int> fits List<Int?>, Box<Nothing> fits Box<Int>
                else -> a.args.zip(b.args).all { (x, y) -> sub(x, y) }
            }
        }
        return when (b.name) {
            "List" -> a.name == "MutableList" && sub(a.args[0], b.args[0])
            "Map" -> a.name == "MutableMap" && invariant(a.args[0], b.args[0]) && sub(a.args[1], b.args[1])
            "Iterable" -> when (a.name) {
                "List", "MutableList" -> sub(a.args[0], b.args[0])
                "Range" -> sub(Types.INT, b.args[0])
                else -> false
            }
            // Bounds used by built-in signatures
            "Number" -> a.name == "Int" || a.name == "Float"
            "Comparable" -> a.name in setOf("Int", "Float", "String", "Char", "Bool")
            // A class fits where its superclass or interfaces are expected
            else -> supertypes(a).any { sub(it, b) }
        }
    }
}
