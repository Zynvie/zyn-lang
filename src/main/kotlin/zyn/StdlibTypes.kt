package zyn

/**
 * The types of Zyn's built-in functions, written in Zyn's own syntax.
 * Each must match an implementation in Stdlib.kt or Interpreter.kt.
 * Names starting with __ are the prelude's helpers (it gives them a friendlier form), not for programs.
 *
 * Extra syntax used only here:
 *   fn Iterable<T>.map<T, R>(...)   a method on a receiver (Iterable covers List, MutableList and Range)
 *   vararg items: T                any number of arguments
 *   <N: Number>                    N must be Int or Float;  <T: Comparable>  T must be Int, Float, String, Char or Bool
 *   Several lines with the same name are overloads; the first that fits is used.
 */
val STDLIB_SIGNATURES = """
fn panic(message: String): Nothing
fn assert(condition: Bool): Unit
fn assert(condition: Bool, message: String): Unit
fn assertEq<T>(actual: T, expected: T): Unit
fn print(value: Any?): Unit
fn println(): Unit
fn println(value: Any?): Unit
fn args(): List<String>
fn listOf<T>(vararg items: T): List<T>
fn mutableListOf<T>(vararg items: T): MutableList<T>
fn mutableMapOf<K, V>(): MutableMap<K, V>
fn sqrt<N: Number>(x: N): Float
fn pow<A: Number, B: Number>(base: A, exponent: B): Float
fn abs<N: Number>(x: N): N
fn floor<N: Number>(x: N): Int
fn ceil<N: Number>(x: N): Int
fn round<N: Number>(x: N): Int
fn minOf<T: Comparable>(a: T, b: T): T
fn maxOf<T: Comparable>(a: T, b: T): T
fn exit(code: Int): Nothing
fn __eprint(text: String): Unit
fn env(name: String): String?
fn readLine(): String?
fn readInput(): String
fn readInput(byteCount: Int): String?
fn fileExists(path: String): Bool
fn isDirectory(path: String): Bool
fn __readFile(path: String): List<String>
fn __writeFile(path: String, text: String): String?
fn __listFiles(path: String): List<String>
fn __makeDirectory(path: String): String?
fn __deleteFile(path: String): String?
fn __runCommand(command: List<String>): List<String>
fn __runAttached(command: List<String>): List<String>
fn __catch(action: () -> Unit): String?

fn Iterable<T>.map<T, R>(transform: (T) -> R): List<R>
fn Iterable<T>.mapIndexed<T, R>(transform: (Int, T) -> R): List<R>
fn Iterable<T>.flatMap<T, R>(transform: (T) -> List<R>): List<R>
fn Iterable<T>.filter<T>(predicate: (T) -> Bool): List<T>
fn Iterable<T>.forEach<T>(action: (T) -> Unit): Unit
fn Iterable<T>.count<T>(): Int
fn Iterable<T>.count<T>(predicate: (T) -> Bool): Int
fn Iterable<T>.any<T>(): Bool
fn Iterable<T>.any<T>(predicate: (T) -> Bool): Bool
fn Iterable<T>.all<T>(predicate: (T) -> Bool): Bool
fn Iterable<T>.none<T>(): Bool
fn Iterable<T>.none<T>(predicate: (T) -> Bool): Bool
fn Iterable<T>.find<T>(predicate: (T) -> Bool): T?
fn Iterable<T>.first<T>(): T
fn Iterable<T>.first<T>(predicate: (T) -> Bool): T
fn Iterable<T>.last<T>(): T
fn Iterable<T>.last<T>(predicate: (T) -> Bool): T
fn Iterable<T>.firstOrNull<T>(): T?
fn Iterable<T>.lastOrNull<T>(): T?
fn List<T>.indexOf<T>(item: T): Int
fn List<T>.contains<T>(item: T): Bool
fn Range.contains(value: Int): Bool
fn Iterable<T>.isEmpty<T>(): Bool
fn Iterable<T>.isNotEmpty<T>(): Bool
fn Iterable<N>.sum<N: Number>(): N
fn Iterable<T>.sumOf<T, N: Number>(selector: (T) -> N): N
fn Iterable<N>.average<N: Number>(): Float
fn Iterable<T>.min<T: Comparable>(): T
fn Iterable<T>.max<T: Comparable>(): T
fn Iterable<T>.minBy<T, C: Comparable>(selector: (T) -> C): T
fn Iterable<T>.maxBy<T, C: Comparable>(selector: (T) -> C): T
fn Iterable<T>.minOrNull<T: Comparable>(): T?
fn Iterable<T>.maxOrNull<T: Comparable>(): T?
fn Iterable<T>.minByOrNull<T, C: Comparable>(selector: (T) -> C): T?
fn Iterable<T>.maxByOrNull<T, C: Comparable>(selector: (T) -> C): T?
fn Iterable<T>.sorted<T: Comparable>(): List<T>
fn Iterable<T>.sortedDescending<T: Comparable>(): List<T>
fn Iterable<T>.sortedBy<T, C: Comparable>(selector: (T) -> C): List<T>
fn Iterable<T>.sortedByDescending<T, C: Comparable>(selector: (T) -> C): List<T>
fn List<T>.reversed<T>(): List<T>
fn Range.reversed(): Range
fn Range.step(step: Int): Range
fn Iterable<T>.take<T>(count: Int): List<T>
fn Iterable<T>.drop<T>(count: Int): List<T>
fn Iterable<T>.chunked<T>(size: Int): List<List<T>>
fn Iterable<T>.distinct<T>(): List<T>
fn List<List<T>>.flatten<T>(): List<T>
fn Iterable<T>.joinToString<T>(): String
fn Iterable<T>.joinToString<T>(separator: String): String
fn Iterable<T>.joinToString<T>(separator: String, transform: (T) -> Any?): String
fn Iterable<T>.fold<T, R>(initial: R, operation: (R, T) -> R): R
fn Iterable<T>.reduce<T>(operation: (T, T) -> T): T
fn Iterable<T>.groupBy<T, K>(key: (T) -> K): Map<K, List<T>>
fn Iterable<T>.toList<T>(): List<T>
fn Iterable<T>.toMutableList<T>(): MutableList<T>
fn String.toList(): List<Char>
fn String.toMutableList(): MutableList<Char>

fn MutableList<T>.add<T>(item: T): Unit
fn MutableList<T>.addAll<T>(items: List<T>): Unit
fn MutableList<T>.insert<T>(index: Int, item: T): Unit
fn MutableList<T>.removeAt<T>(index: Int): T
fn MutableList<T>.remove<T>(item: T): Bool
fn MutableList<T>.clear<T>(): Unit

fn Map<K, V>.containsKey<K, V>(key: K): Bool
fn Map<K, V>.contains<K, V>(key: K): Bool
fn Map<K, V>.getOrDefault<K, V>(key: K, default: V): V
fn Map<K, V>.isEmpty<K, V>(): Bool
fn Map<K, V>.isNotEmpty<K, V>(): Bool
fn Map<K, V>.toMutableMap<K, V>(): MutableMap<K, V>
fn Map<K, V>.forEach<K, V>(action: (K, V) -> Unit): Unit
fn Map<K, V>.map<K, V, R>(transform: (K, V) -> R): List<R>
fn Map<K, V>.filter<K, V>(predicate: (K, V) -> Bool): Map<K, V>
fn Map<K, V>.count<K, V>(): Int
fn Map<K, V>.count<K, V>(predicate: (K, V) -> Bool): Int
fn Map<K, V>.any<K, V>(predicate: (K, V) -> Bool): Bool
fn Map<K, V>.all<K, V>(predicate: (K, V) -> Bool): Bool
fn MutableMap<K, V>.remove<K, V>(key: K): V?
fn MutableMap<K, V>.clear<K, V>(): Unit

fn String.uppercase(): String
fn String.lowercase(): String
fn String.trim(): String
fn String.isEmpty(): Bool
fn String.isNotEmpty(): Bool
fn String.isBlank(): Bool
fn String.utf8Size(): Int
fn String.contains(text: String): Bool
fn String.contains(char: Char): Bool
fn String.startsWith(prefix: String): Bool
fn String.endsWith(suffix: String): Bool
fn String.indexOf(text: String): Int
fn String.split(separator: String): List<String>
fn String.lines(): List<String>
fn String.replace(old: String, new: String): String
fn String.reversed(): String
fn String.repeat(times: Int): String
fn String.substring(start: Int): String
fn String.substring(start: Int, end: Int): String
fn String.toIntOrNull(): Int?
fn String.toFloatOrNull(): Float?

fn Char.isDigit(): Bool
fn Char.isLetter(): Bool
fn Char.isWhitespace(): Bool
fn Char.uppercase(): Char
fn Char.lowercase(): Char

fn Int.repeat(action: (Int) -> Unit): Unit
fn Int.toFloat(): Float
fn Int.toChar(): Char
fn Float.toInt(): Int
fn Int.toString(): String
fn Float.toString(): String
fn Bool.toString(): String
fn Char.toString(): String
"""

/** Built-in constants and their types. */
val STDLIB_CONSTANTS = mapOf("PI" to Types.FLOAT)
