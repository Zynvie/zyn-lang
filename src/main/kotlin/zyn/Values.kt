package zyn

/*
 * Runtime values. Most are plain Kotlin values:
 *   Int → Long, Float → Double, Bool → Boolean, String → String, Char → Char, Unit → Unit
 * The rest are defined here, plus functions (ZynCallable, in Interpreter.kt).
 */

/** Zyn's `null`. (The interpreter uses non-null Kotlin values everywhere, so null needs its own object.) */
object ZynNull {
    override fun toString() = "null"
}

/** An Int range like `0..10`, `0..<10` or `(0..10).step(2)`. Stored inclusively. */
data class ZynRange(val first: Long, val last: Long, val step: Long = 1) : Iterable<Long> {
    override fun iterator(): Iterator<Long> = iterator {
        var i = first
        if (step > 0) {
            while (i <= last) { yield(i); if (i > last - step) break; i += step }
        } else {
            while (i >= last) { yield(i); if (i < last - step) break; i += step }
        }
    }

    operator fun contains(x: Long): Boolean {
        val inBounds = if (step > 0) x in first..last else x in last..first
        return inBounds && (x - first) % step == 0L
    }

    override fun toString() = when (step) {
        1L -> "$first..$last"
        else -> "$first..$last step $step"
    }
}

/** A list. List literals are read-only; mutableListOf() and toMutableList() make mutable ones. */
class ZynList(val items: MutableList<Any>, val mutable: Boolean) {
    override fun equals(other: Any?) = other is ZynList && other.items == items
    override fun hashCode() = items.hashCode()
    override fun toString() = items.joinToString(", ", "[", "]") { stringify(it) }
}

/** A map that keeps insertion order. Map literals are read-only; mutableMapOf() makes mutable ones. */
class ZynMap(val entries: LinkedHashMap<Any, Any>, val mutable: Boolean) {
    override fun equals(other: Any?) = other is ZynMap && other.entries == entries
    override fun hashCode() = entries.hashCode()
    override fun toString() =
        if (entries.isEmpty()) "[:]" else entries.entries.joinToString(", ", "[", "]") { "${stringify(it.key)}: ${stringify(it.value)}" }
}

/**
 * The layout of a data type, or of one enum variant: its type name (`Shape`), its own name
 * (`Circle`) and fields. Records with the same shape object are the same kind of value.
 */
class RecordShape(val typeName: String, val name: String, val fields: List<Param>, val isVariant: Boolean) {
    val fieldNames = fields.map { it.name }
}

/** A value of a data type (`User("Ada", 36)`) or an enum variant (`Circle(2.0)`, `Red`). */
class ZynRecord(val shape: RecordShape, val values: List<Any>) {
    fun field(name: String): Any? = shape.fieldNames.indexOf(name).let { if (it < 0) null else values[it] }

    override fun equals(other: Any?) = other is ZynRecord && other.shape === shape && other.values == values
    override fun hashCode() = 31 * shape.hashCode() + values.hashCode()
    override fun toString() =
        if (shape.fields.isEmpty() && shape.isVariant) shape.name
        else if (shape.typeName == "Result" && values.size == 1) "${shape.name}(${stringify(values[0])})"
        else shape.fieldNames.zip(values).joinToString(", ", "${shape.name}(", ")") { (n, v) -> "$n=${stringify(v)}" }
}

/** The enum itself, as a value: `Shape`. Gives qualified access like `Shape.Circle` and `Color.entries`. */
class ZynEnumType(val name: String, val variants: LinkedHashMap<String, Any>) {
    override fun toString() = "enum $name"
}

/** An object made from a class. Fields are Bindings, so `energy += 5` inside a method can change them. */
class ZynObject(val klass: ZynClass, private val show: (ZynObject) -> String) {
    val fields = LinkedHashMap<String, Binding>()
    override fun toString() = show(this)
}

/** `super` inside a method: looks up methods starting at [klass] (the superclass), called on [obj]. */
class SuperValue(val obj: Any, val klass: ZynClass)

/** `import geometry`: the module, used as geometry.distance(...). */
class ZynModule(val name: String, val env: Environment) {
    override fun toString() = "<module $name>"
}

/** Stands in for a variant name used by two enums, so using it unqualified gives a clear error. */
class AmbiguousName(val name: String, val owners: List<String>)

fun readOnlyList(items: List<Any>) = ZynList(items.toMutableList(), mutable = false)

/** The name of a value's type, as shown in error messages. */
fun typeName(value: Any): String = when (value) {
    is Long -> "Int"
    is Double -> "Float"
    is Boolean -> "Bool"
    is String -> "String"
    is Char -> "Char"
    is Unit -> "Unit"
    is ZynNull -> "Null"
    is ZynRange -> "Range"
    is ZynList -> if (value.mutable) "MutableList" else "List"
    is ZynMap -> if (value.mutable) "MutableMap" else "Map"
    is ZynRecord -> value.shape.typeName
    is ZynEnumType -> "Enum"
    is ZynObject -> value.klass.name
    is ZynClass -> "Class"
    is ZynModule -> "Module"
    is ZynCallable -> "Function"
    else -> value::class.simpleName ?: "?"
}

/** Like [typeName], but mutable and read-only collections count as the same kind. */
fun kindName(value: Any): String = when (value) {
    is ZynList -> "List"
    is ZynMap -> "Map"
    else -> typeName(value)
}

/** How a value is printed. */
fun stringify(value: Any): String = when (value) {
    is Unit -> "Unit"
    else -> value.toString()
}

/** exit(code) in an interpreted program: unwinds to where it was started, which then ends with [code]. */
class ProgramExit(val code: Int, val pos: Pos) : RuntimeException(null, null, false, false)
