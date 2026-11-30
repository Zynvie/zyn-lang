package zyn

/** A type written in source code. */
sealed interface TypeRef {
    val pos: Pos
}

/** `Int`, `String?` or `List<Int>` */
data class NamedType(val name: String, val args: List<TypeRef>, val nullable: Boolean, override val pos: Pos) : TypeRef {
    override fun toString(): String = buildString {
        append(name)
        if (args.isNotEmpty()) append(args.joinToString(", ", "<", ">"))
        if (nullable) append("?")
    }
}

/** `(Int, Int) -> Int` */
data class FunctionType(val params: List<TypeRef>, val returns: TypeRef, override val pos: Pos) : TypeRef {
    override fun toString() = params.joinToString(", ", "(", ")") + " -> " + returns
}

/** A function or lambda parameter. Lambda parameters may leave out the type. */
data class Param(val name: String, val type: TypeRef?, val pos: Pos)

// ---- Expressions ---------------------------------------------------------

sealed interface Expr {
    val pos: Pos
}

data class IntLit(val value: Long, override val pos: Pos) : Expr
data class FloatLit(val value: Double, override val pos: Pos) : Expr
data class StringLit(val value: String, override val pos: Pos) : Expr
data class CharLit(val value: Char, override val pos: Pos) : Expr
data class BoolLit(val value: Boolean, override val pos: Pos) : Expr
data class Variable(val name: String, override val pos: Pos) : Expr
data class Unary(val op: Token, val operand: Expr, override val pos: Pos) : Expr
data class Binary(val left: Expr, val op: Token, val right: Expr, override val pos: Pos) : Expr
data class Call(val callee: Expr, val args: List<Expr>, override val pos: Pos) : Expr

/** `"Hi {name}!"`: [parts] holds Strings and Exprs. */
data class StringTemplate(val parts: List<Any>, override val pos: Pos) : Expr

/** `obj.name`, e.g. `text.length` or the `step` in `(0..10).step(2)`. */
data class Get(val obj: Expr, val name: String, override val pos: Pos) : Expr

/** `start..end` (inclusive) or `start..<end` (exclusive). */
data class RangeExpr(val start: Expr, val end: Expr, val inclusive: Boolean, override val pos: Pos) : Expr

/**
 * `if cond { ... } else { ... }`. It's an expression, so it has a value: the last
 * expression in the branch that ran. `else if` is stored as an else block holding another IfExpr.
 */
data class IfExpr(val condition: Expr, val thenBlock: Block, val elseBlock: Block?, override val pos: Pos) : Expr

/**
 * `{ x: Int -> x * 2 }`, `{ a, b -> a + b }` or `{ it + 1 }`.
 * [params] is null when no `->` was written: the lambda then takes 0 or 1 arguments, named `it`.
 */
data class Lambda(val params: List<Param>?, val body: Block, override val pos: Pos) : Expr

/** `{ statements }`. Each block has its own scope. */
data class Block(val statements: List<Stmt>, val pos: Pos)

// ---- Statements ----------------------------------------------------------

sealed interface Stmt {
    val pos: Pos
}

/** `let x = ...` or `var x: Int = ...` */
data class LetStmt(
    val name: String,
    val mutable: Boolean,
    val type: TypeRef?,
    val value: Expr,
    override val pos: Pos,
) : Stmt

/** `x = ...`, `x += ...` and the other compound assignments. */
data class AssignStmt(val name: String, val op: Token, val value: Expr, override val pos: Pos) : Stmt

data class ExprStmt(val expr: Expr, override val pos: Pos) : Stmt

data class WhileStmt(val condition: Expr, val body: Block, override val pos: Pos) : Stmt

/** `for name in iterable { ... }` */
data class ForStmt(val name: String, val iterable: Expr, val body: Block, override val pos: Pos) : Stmt

data class BreakStmt(override val pos: Pos) : Stmt
data class ContinueStmt(override val pos: Pos) : Stmt

/**
 * `fn name(a: Int): Int { ... }` or `fn name(a: Int): Int = expr`.
 * Block bodies need `return`; expression bodies return their value.
 */
data class FnDecl(
    val name: String,
    val params: List<Param>,
    val returnType: TypeRef?,
    val body: Block,
    val expressionBody: Boolean,
    override val pos: Pos,
) : Stmt

data class ReturnStmt(val value: Expr?, override val pos: Pos) : Stmt
