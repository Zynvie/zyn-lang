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
val STDLIB_SIGNATURES: String = libText("signatures.txt")

/** Built-in constants and their types. */
val STDLIB_CONSTANTS = mapOf("PI" to Types.FLOAT)
