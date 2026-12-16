package zyn

/**
 * The prelude: Zyn code that every program can use, written in Zyn itself (lib/prelude.zyn).
 * It runs before the program, in a scope between the built-ins and the program's own names,
 * so a program can define its own `Result` if it wants to.
 */
val PRELUDE: String = libText("prelude.zyn")

/** The file name the prelude's code has (in error messages, and for the compilers). */
const val PRELUDE_FILE = "<prelude>"

/** The prelude, parsed. */
fun preludeProgram(): List<Stmt> = Parser(Lexer(PRELUDE, file = PRELUDE_FILE).tokenize()).parseProgram()

/** A file of lib/ (the built-ins' signatures, the prelude, their docs, Zyn's version), which the jar holds. */
fun libText(name: String): String =
    object {}.javaClass.getResource("/lib/$name")?.readText() ?: error("lib/$name is missing from Zyn's jar")
