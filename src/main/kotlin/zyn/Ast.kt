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

/** A function, lambda or data field parameter. Lambda parameters may leave out the type. */
data class Param(
    val name: String,
    val type: TypeRef?,
    val pos: Pos,
    val default: Expr? = null,
    val vararg: Boolean = false, // only used by built-in signatures, like listOf(vararg items: T)
)

/** A generic type parameter: the `T` in `fn first<T>(...)`. [bound] limits what T can be (built-ins only). */
data class TypeParam(val name: String, val bound: String?, val pos: Pos)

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
/** `f(a, b)` or with named arguments: `user.copy(age = 37)` */
data class Call(
    val callee: Expr,
    val args: List<Expr>,
    override val pos: Pos,
    val named: List<Pair<String, Expr>> = emptyList(),
    val typeArgs: List<TypeRef> = emptyList(), // mutableListOf<String>()
    /** Where each named argument's name is written (for editors: rename and find references). */
    val namedPos: List<Pos> = emptyList(),
) : Expr

/** `value is String` or `result is Err`. A qualified variant is written with a dot in [target]'s name. */
data class IsExpr(val value: Expr, val target: NamedType, override val pos: Pos) : Expr

/** `"Hi {name}!"`: [parts] holds Strings and Exprs. */
data class StringTemplate(val parts: List<Any>, override val pos: Pos) : Expr

/** `obj.name` or `obj?.name`, e.g. `text.length` or the `step` in `(0..10).step(2)`. */
data class Get(val obj: Expr, val name: String, override val pos: Pos, val safe: Boolean = false) : Expr

/** `items[0]` or `ages["Ada"]` */
data class Index(val obj: Expr, val index: Expr, override val pos: Pos) : Expr

/** `[1, 2, 3]` */
data class ListLit(val items: List<Expr>, override val pos: Pos) : Expr

/** `["Ada": 36, "Linus": 54]`, or `[:]` for an empty map */
data class MapLit(val entries: List<Pair<Expr, Expr>>, override val pos: Pos) : Expr

data class NullLit(override val pos: Pos) : Expr

/** `try result`: the value of an Ok, or returns the Err from the current function. */
data class TryExpr(val value: Expr, override val pos: Pos) : Expr

/** `this`: the object a method was called on, or the receiver of an extension function. */
data class ThisExpr(override val pos: Pos) : Expr

/** `super`, only as `super.method(...)`: calls the superclass's version of a method. */
data class SuperExpr(override val pos: Pos) : Expr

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

/**
 * `match subject { pattern -> value ... }`, or without a subject:
 * `match { x > 0 -> "positive"  _ -> "other" }`
 */
data class MatchExpr(val subject: Expr?, val arms: List<MatchArm>, override val pos: Pos) : Expr

/** One branch of a match. With a subject it has a [pattern]; without one, a [condition]. */
data class MatchArm(val pattern: Pattern?, val condition: Expr?, val guard: Expr?, val body: Block, val pos: Pos)

// ---- Patterns (used by match) --------------------------------------------

sealed interface Pattern {
    val pos: Pos
}

/** `_` matches anything. */
data class WildcardPattern(override val pos: Pos) : Pattern

/** `42`, `"hi"`, `'c'`, `true` or `null`. [value] is the runtime value. */
data class LiteralPattern(val value: Any, override val pos: Pos) : Pattern

/** `0..<13` or `'a'..'z'` */
data class RangePattern(val start: Any, val end: Any, val inclusive: Boolean, override val pos: Pos) : Pattern

/**
 * A bare name. If it names an enum variant without fields (`Red`), it matches that variant.
 * Otherwise it matches anything and binds the value to the name (`x`).
 */
data class NamePattern(val name: String, override val pos: Pos) : Pattern

/** `Circle(r)`, `Rect(w, _)`, `Shape.Circle(r)` or `Color.Red`. [args] is null when there are no parentheses. */
data class ConstructorPattern(val path: List<String>, val args: List<Pattern>?, override val pos: Pos) : Pattern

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
    val annotations: List<Annotation> = emptyList(),
) : Stmt

/**
 * `@EventHandler` or `@Deprecated(since = "2")` before a declaration: a Java annotation, kept in the
 * compiled class files. [args] are (element name, value); a single value without a name is `value`.
 */
data class Annotation(val name: String, val args: List<Pair<String, Expr>>, val pos: Pos)

/** `x = ...`, `items[0] += ...`, `dog.energy -= 1` and so on. [target] is a Variable, Index or Get. */
data class AssignStmt(val target: Expr, val op: Token, val value: Expr, override val pos: Pos) : Stmt

data class ExprStmt(val expr: Expr, override val pos: Pos) : Stmt

data class WhileStmt(val condition: Expr, val body: Block, override val pos: Pos) : Stmt

/** `for x in items { ... }`, or with two names: `for key, value in map` / `for index, item in list` */
data class ForStmt(val names: List<String>, val iterable: Expr, val body: Block, override val pos: Pos) : Stmt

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
    val typeParams: List<TypeParam> = emptyList(),
    val receiver: TypeRef? = null, // an extension function: `fn String.shout()`
    val isOpen: Boolean = false,
    val isOverride: Boolean = false,
    val isAbstract: Boolean = false, // an interface method without a body
    val annotations: List<Annotation> = emptyList(),
) : Stmt

data class ReturnStmt(val value: Expr?, override val pos: Pos) : Stmt

/** `data User(name: String, age: Int = 0)` or `data Box<T>(value: T)` */
data class DataDecl(
    val name: String,
    val fields: List<Param>,
    override val pos: Pos,
    val typeParams: List<TypeParam> = emptyList(),
) : Stmt

/** `enum Shape { Circle(radius: Float), Empty }` or `enum Option<T> { Some(value: T), None }` */
data class EnumDecl(
    val name: String,
    val variants: List<EnumVariantDecl>,
    override val pos: Pos,
    val typeParams: List<TypeParam> = emptyList(),
) : Stmt

/** One variant. [fields] is null for a variant without data, like `Red`. */
data class EnumVariantDecl(val name: String, val fields: List<Param>?, val pos: Pos)

/**
 * `open class Animal(let name: String) : Speaker { ... }` or `interface Speaker { fn speak(): String }`.
 * [members] holds LetStmt (properties), FnDecl (methods) and InitBlock.
 */
data class ClassDecl(
    val name: String,
    val typeParams: List<TypeParam>,
    val params: List<ClassParam>,
    val supers: List<SuperRef>,
    val members: List<Stmt>,
    val isOpen: Boolean,
    val isInterface: Boolean,
    override val pos: Pos,
    val annotations: List<Annotation> = emptyList(),
) : Stmt

/** A constructor parameter. With `let`/`var` it's also a property. */
data class ClassParam(val param: Param, val property: Boolean, val mutable: Boolean)

/** `Animal(name)` (a superclass, with constructor arguments) or `Speaker` (an interface) after the ':'. */
data class SuperRef(val type: NamedType, val args: List<Expr>?, val named: List<Pair<String, Expr>>, val pos: Pos)

/** `init { ... }` in a class body: runs when an object is created. */
data class InitBlock(val body: Block, override val pos: Pos) : Stmt

/**
 * `import geometry` (use it as geometry.distance(...)) or `import geometry.{Point, distance}`.
 * [path] `utils.text` means the file utils/text.zyn. [names] is null for the first form.
 * With [java], it's `jimport java.util.UUID` or `jimport java.util.{List as JList, UUID}`: Java classes.
 * [aliases] maps an imported class's name (the last part of [path], or one of [names]) to the name it's used by.
 */
data class ImportStmt(
    val path: List<String>,
    val names: List<Pair<String, Pos>>?,
    override val pos: Pos,
    val java: Boolean = false,
    val aliases: Map<String, Pair<String, Pos>> = emptyMap(),
) : Stmt

/** `test "name" { ... }`: runs with `zyn test`, skipped by `zyn run`. */
data class TestDecl(val name: String, val body: Block, override val pos: Pos) : Stmt
