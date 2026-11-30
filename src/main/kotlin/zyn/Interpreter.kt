package zyn

import zyn.TokenType.*

/** Something Zyn code can call: a built-in like `println`, a `fn`, or a lambda. */
interface ZynCallable {
    val name: String
    val arity: IntRange
    fun call(interpreter: Interpreter, args: List<Any>, pos: Pos): Any
}

class NativeFunction(
    override val name: String,
    override val arity: IntRange,
    private val body: (Interpreter, List<Any>, Pos) -> Any,
) : ZynCallable {
    override fun call(interpreter: Interpreter, args: List<Any>, pos: Pos) = body(interpreter, args, pos)
    override fun toString() = "<fn $name>"
}

/** A `fn` or a lambda, together with the scope it was created in (its closure). */
class ZynFunction(
    override val name: String,
    val params: List<Param>,
    val usesIt: Boolean, // a lambda without `->`: takes 0 or 1 arguments, named `it`
    val returnType: TypeRef?,
    val body: Block,
    val expressionBody: Boolean,
    val closure: Environment,
) : ZynCallable {
    override val arity: IntRange = if (usesIt) 0..1 else params.size..params.size
    override fun call(interpreter: Interpreter, args: List<Any>, pos: Pos) = interpreter.callFunction(this, args, pos)
    override fun toString() = if (name == "<lambda>") "<lambda>" else "<fn $name>"
}

/** A variable. [type] is the declared type, if one was written. */
class Binding(var value: Any, val mutable: Boolean, val type: TypeRef?)

// Thrown to unwind out of a loop body or function. Stack traces are disabled because they're not errors.
private object BreakSignal : RuntimeException(null, null, false, false) { private fun readResolve(): Any = BreakSignal }
private object ContinueSignal : RuntimeException(null, null, false, false) { private fun readResolve(): Any = ContinueSignal }
private class ReturnSignal(val value: Any) : RuntimeException(null, null, false, false)

/** A scope holding variables. Each block and each function call gets its own. */
class Environment(private val parent: Environment? = null) {
    private val values = mutableMapOf<String, Binding>()

    fun define(name: String, value: Any, mutable: Boolean, pos: Pos, type: TypeRef? = null) {
        if (name in values) throw runtimeError("'$name' is already defined", pos)
        values[name] = Binding(value, mutable, type)
    }

    fun lookup(name: String): Binding? = values[name] ?: parent?.lookup(name)
}

/** Runs a program by walking the AST. See Values.kt for how Zyn values are represented. */
class Interpreter(private val output: (String) -> Unit = { print(it) }) {
    /** Built-ins live in their own scope, so programs can reuse their names. */
    private val builtins = Environment()
    private val globals = Environment(builtins)
    private var env = globals
    private var callDepth = 0
    private val stdlib = Stdlib(this)

    init {
        fun builtin(name: String, arity: IntRange, body: (List<Any>, Pos) -> Any) =
            builtins.define(name, NativeFunction(name, arity) { _, args, pos -> body(args, pos) }, mutable = false, Pos(0, 0))

        builtin("print", 1..1) { args, _ -> output(stringify(args[0])) }
        builtin("println", 0..1) { args, _ -> output((args.firstOrNull()?.let(::stringify) ?: "") + "\n") }
        stdlib.install(builtins)
    }

    /**
     * Runs a program. If it declares `fn main()`, the top level may only declare things
     * (fn, let, var); those run first, then main is called.
     */
    fun run(program: List<Stmt>) {
        val main = program.filterIsInstance<FnDecl>().firstOrNull { it.name == "main" }
        if (main != null) {
            val loose = program.firstOrNull { it !is FnDecl && it !is LetStmt }
            if (loose != null) {
                throw runtimeError(
                    "This file has fn main(), so the top level can only declare things (fn, let, var). Move this code into main()",
                    loose.pos,
                )
            }
            if (main.params.isNotEmpty()) throw runtimeError("main() can't take parameters", main.pos)
        }
        executeStatements(program)
        if (main != null) {
            callValue(globals.lookup("main")!!.value as ZynCallable, emptyList(), main.pos)
        }
    }

    // ---- Statements ------------------------------------------------------

    /**
     * Runs statements in the current scope and returns the last expression's value.
     * Functions are defined first, so they can be called before the line that declares them.
     */
    private fun executeStatements(statements: List<Stmt>): Any {
        for (stmt in statements) if (stmt is FnDecl) defineFunction(stmt)
        var last: Any = Unit
        for (stmt in statements) {
            last = when (stmt) {
                is ExprStmt -> evaluate(stmt.expr)
                is FnDecl -> Unit
                else -> { execute(stmt); Unit }
            }
        }
        return last
    }

    private fun execute(stmt: Stmt) {
        when (stmt) {
            is LetStmt -> {
                stmt.type?.let(::validateType)
                val value = evaluate(stmt.value)
                if (stmt.type != null) checkType(stmt.type, value, stmt.value.pos) { "Expected a value of type $it" }
                env.define(stmt.name, value, stmt.mutable, stmt.pos, stmt.type)
            }
            is FnDecl -> defineFunction(stmt)
            is ReturnStmt -> throw ReturnSignal(stmt.value?.let { evaluate(it) } ?: Unit)
            is AssignStmt -> assign(stmt)
            is ExprStmt -> evaluate(stmt.expr)
            is WhileStmt -> {
                while (requireBool(evaluate(stmt.condition), "while", stmt.condition.pos)) {
                    try {
                        executeBlock(stmt.body)
                    } catch (_: BreakSignal) {
                        break
                    } catch (_: ContinueSignal) {
                        continue
                    }
                }
            }
            is ForStmt -> forLoop(stmt)
            is BreakStmt -> throw BreakSignal
            is ContinueStmt -> throw ContinueSignal
        }
    }

    /** Runs a block in a new scope and returns the value of its last expression (or Unit). */
    private fun executeBlock(block: Block, scope: Environment = Environment(env)): Any {
        val previous = env
        env = scope
        try {
            return executeStatements(block.statements)
        } finally {
            env = previous
        }
    }

    private fun defineFunction(decl: FnDecl) {
        decl.params.forEach { it.type?.let(::validateType) }
        decl.returnType?.let(::validateType)
        val fn = ZynFunction(decl.name, decl.params, false, decl.returnType, decl.body, decl.expressionBody, env)
        env.define(decl.name, fn, mutable = false, decl.pos)
    }

    private fun forLoop(stmt: ForStmt) {
        val iterable = evaluate(stmt.iterable)
        val twoNames = stmt.names.size == 2

        // Each row holds the values for the loop variables.
        val rows: Iterable<List<Any>> = when (iterable) {
            is ZynMap -> {
                if (!twoNames) {
                    throw runtimeError("Loop over a Map with two names: for key, value in ...", stmt.pos)
                }
                iterable.entries.entries.toList().map { listOf(it.key, it.value) }
            }
            is ZynList, is ZynRange, is String -> {
                val items: Iterable<Any> = when (iterable) {
                    is ZynList -> iterable.items.toList() // a copy, so changing the list in the loop is safe
                    is ZynRange -> iterable
                    else -> (iterable as String).asIterable()
                }
                if (twoNames) {
                    items.asSequence().withIndex().map { listOf<Any>(it.index.toLong(), it.value) }.asIterable()
                } else {
                    items.asSequence().map { listOf(it) }.asIterable()
                }
            }
            else -> throw runtimeError("Cannot loop over a ${typeName(iterable)}", stmt.iterable.pos)
        }

        for (row in rows) {
            val scope = Environment(env)
            stmt.names.zip(row).forEach { (name, value) -> scope.define(name, value, mutable = false, stmt.pos) }
            try {
                executeBlock(stmt.body, scope)
            } catch (_: BreakSignal) {
                break
            } catch (_: ContinueSignal) {
                continue
            }
        }
    }

    private fun assign(stmt: AssignStmt) {
        when (val target = stmt.target) {
            is Variable -> assignVariable(target, stmt)
            is Index -> assignIndex(target, stmt)
            else -> error("Invalid assignment target")
        }
    }

    /** Works out the new value for `=`, `+=`, `-=` and so on. */
    private fun combine(stmt: AssignStmt, old: () -> Any, right: Any): Any {
        val op = when (stmt.op.type) {
            EQ -> return right
            PLUS_EQ -> PLUS
            MINUS_EQ -> MINUS
            STAR_EQ -> STAR
            SLASH_EQ -> SLASH
            PERCENT_EQ -> PERCENT
            else -> error("Unknown assignment operator ${stmt.op.type}")
        }
        return arithmetic(op, old(), right, stmt.op.pos)
    }

    private fun assignVariable(target: Variable, stmt: AssignStmt) {
        val binding = env.lookup(target.name)
            ?: throw runtimeError("Unknown variable '${target.name}'", stmt.pos)
        if (!binding.mutable) {
            throw runtimeError(
                "Cannot change '${target.name}' because it was declared with 'let'. Use 'var' if it needs to change",
                stmt.pos,
            )
        }
        val newValue = combine(stmt, { binding.value }, evaluate(stmt.value))

        // Variables keep their type. The type checker (M6) will catch this before the program runs.
        if (binding.type != null) {
            checkType(binding.type, newValue, stmt.value.pos) { "'${target.name}' has type $it, so it can't hold this value" }
        } else if (kindName(newValue) != kindName(binding.value)) {
            val hint = if (binding.value == ZynNull) ". To allow other values, give it a type: var ${target.name}: String? = null" else ""
            throw runtimeError(
                "'${target.name}' is ${typeName(binding.value)}, so it can't hold ${typeName(newValue)}$hint",
                stmt.value.pos,
            )
        }
        binding.value = newValue
    }

    private fun assignIndex(target: Index, stmt: AssignStmt) {
        val obj = evaluate(target.obj)
        val index = evaluate(target.index)
        when (obj) {
            is ZynList -> {
                if (!obj.mutable) {
                    throw runtimeError("This List is read-only. Create it with mutableListOf() or call .toMutableList()", target.pos)
                }
                val i = index as? Long ?: throw runtimeError("List index must be an Int, but got ${typeName(index)}", target.index.pos)
                val at = stdlib.checkIndex(obj, i, target.pos)
                obj.items[at] = combine(stmt, { obj.items[at] }, evaluate(stmt.value))
            }
            is ZynMap -> {
                if (!obj.mutable) {
                    throw runtimeError("This Map is read-only. Create it with mutableMapOf() or call .toMutableMap()", target.pos)
                }
                obj.entries[index] = combine(stmt, {
                    obj.entries[index] ?: throw runtimeError("Key ${stringify(index)} is not in the map", target.pos)
                }, evaluate(stmt.value))
            }
            else -> throw runtimeError("Cannot assign to an index of a ${typeName(obj)}", target.pos)
        }
    }

    // ---- Functions -------------------------------------------------------

    private val maxCallDepth = 10_000

    fun callFunction(fn: ZynFunction, args: List<Any>, pos: Pos): Any {
        val scope = Environment(fn.closure)
        if (fn.usesIt) {
            if (args.isNotEmpty()) scope.define("it", args[0], mutable = false, pos)
        } else {
            fn.params.zip(args).forEach { (param, arg) ->
                if (param.type != null) {
                    checkType(param.type, arg, pos) { "Argument '${param.name}' of '${fn.name}' must be $it" }
                }
                scope.define(param.name, arg, mutable = false, param.pos)
            }
        }

        if (callDepth >= maxCallDepth) {
            throw runtimeError("Stack overflow: more than $maxCallDepth nested calls. Is there a recursion without an end?", pos)
        }
        callDepth++
        val result = try {
            val value = executeBlock(fn.body, scope)
            when {
                fn.expressionBody || fn.name == "<lambda>" -> value
                fn.returnType != null && !isUnit(fn.returnType) ->
                    throw runtimeError("'${fn.name}' reached its end without returning a ${fn.returnType}", fn.body.pos)
                else -> Unit
            }
        } catch (r: ReturnSignal) {
            r.value
        } finally {
            callDepth--
        }

        if (fn.returnType != null) {
            checkType(fn.returnType, result, pos) { "'${fn.name}' must return $it" }
        }
        return result
    }

    private fun isUnit(type: TypeRef) = type is NamedType && type.name == "Unit" && !type.nullable

    /** Calls any function value with already evaluated arguments. Used by the standard library too. */
    fun callValue(callee: ZynCallable, args: List<Any>, pos: Pos): Any {
        if (args.size !in callee.arity) {
            val expected = when {
                callee.arity.first == callee.arity.last -> "${callee.arity.first}"
                callee.arity.last == Int.MAX_VALUE -> "at least ${callee.arity.first}"
                else -> "${callee.arity.first} to ${callee.arity.last}"
            }
            val noun = if (expected == "1") "argument" else "arguments"
            throw runtimeError("'${callee.name}' takes $expected $noun, but got ${args.size}", pos)
        }
        return callee.call(this, args, pos)
    }

    // ---- Types -----------------------------------------------------------
    // Until the type checker arrives (M6), types are checked while the program runs.
    // Element types, like the Int in List<Int>, aren't checked yet.

    private val knownTypes = setOf(
        "Int", "Float", "Bool", "String", "Char", "Unit", "Range", "Any",
        "List", "MutableList", "Map", "MutableMap",
    )
    private val typeParamCounts = mapOf("List" to 1, "MutableList" to 1, "Map" to 2, "MutableMap" to 2)

    private fun validateType(type: TypeRef) {
        when (type) {
            is FunctionType -> { type.params.forEach(::validateType); validateType(type.returns) }
            is NamedType -> {
                if (type.name !in knownTypes) throw runtimeError("Unknown type '${type.name}'", type.pos)
                val expected = typeParamCounts[type.name] ?: 0
                if (type.args.isNotEmpty() && type.args.size != expected) {
                    val example = if (expected == 2) "${type.name}<String, Int>" else if (expected == 1) "${type.name}<Int>" else type.name
                    throw runtimeError("'${type.name}' takes $expected type argument(s), like $example", type.pos)
                }
                type.args.forEach(::validateType)
            }
        }
    }

    private fun matchesType(type: TypeRef, value: Any): Boolean = when (type) {
        is FunctionType -> value is ZynCallable
        is NamedType -> when {
            value == ZynNull -> type.nullable
            type.name == "Any" -> true
            type.name == "List" -> value is ZynList
            type.name == "Map" -> value is ZynMap
            else -> typeName(value) == type.name
        }
    }

    /** Throws if [value] isn't a [type]. [describe] gets the type and returns the start of the message. */
    private fun checkType(type: TypeRef, value: Any, pos: Pos, describe: (String) -> String) {
        if (!matchesType(type, value)) {
            val got = if (value == ZynNull) "null" else typeName(value)
            throw runtimeError("${describe(type.toString())}, but got $got", pos)
        }
    }

    // ---- Expressions -----------------------------------------------------

    fun evaluate(expr: Expr): Any = when (expr) {
        is IntLit -> expr.value
        is FloatLit -> expr.value
        is StringLit -> expr.value
        is CharLit -> expr.value
        is BoolLit -> expr.value
        is NullLit -> ZynNull
        is Variable -> env.lookup(expr.name)?.value
            ?: throw runtimeError("Unknown variable '${expr.name}'", expr.pos)
        is Unary -> unary(expr)
        is Binary -> binary(expr)
        is Call -> call(expr)
        is StringTemplate -> expr.parts.joinToString("") { if (it is Expr) stringify(evaluate(it)) else it as String }
        is IfExpr -> {
            if (requireBool(evaluate(expr.condition), "if", expr.condition.pos)) executeBlock(expr.thenBlock)
            else expr.elseBlock?.let { executeBlock(it) } ?: Unit
        }
        is RangeExpr -> {
            val start = evaluate(expr.start)
            val end = evaluate(expr.end)
            if (start !is Long || end !is Long) {
                throw runtimeError("Ranges need Int values, but got ${typeName(start)} and ${typeName(end)}", expr.pos)
            }
            if (expr.inclusive) ZynRange(start, end)
            else exact(expr.pos) { ZynRange(start, Math.subtractExact(end, 1)) }
        }
        is Get -> {
            val obj = evaluate(expr.obj)
            if (expr.safe && obj == ZynNull) ZynNull else getMember(obj, expr.name, expr.pos)
        }
        is Index -> index(evaluate(expr.obj), evaluate(expr.index), expr)
        is ListLit -> readOnlyList(expr.items.map { evaluate(it) })
        is MapLit -> {
            val entries = LinkedHashMap<Any, Any>()
            for ((k, v) in expr.entries) entries[evaluate(k)] = evaluate(v)
            ZynMap(entries, mutable = false)
        }
        is Lambda -> {
            expr.params?.forEach { it.type?.let(::validateType) }
            ZynFunction("<lambda>", expr.params ?: emptyList(), expr.params == null, null, expr.body, true, env)
        }
    }

    private fun requireBool(value: Any, keyword: String, pos: Pos): Boolean =
        value as? Boolean ?: throw runtimeError("The condition of '$keyword' must be a Bool, but got ${typeName(value)}", pos)

    private fun index(obj: Any, index: Any, expr: Index): Any = when (obj) {
        is ZynList -> {
            val i = index as? Long ?: throw runtimeError("List index must be an Int, but got ${typeName(index)}", expr.index.pos)
            obj.items[stdlib.checkIndex(obj, i, expr.pos)]
        }
        is String -> {
            val i = index as? Long ?: throw runtimeError("String index must be an Int, but got ${typeName(index)}", expr.index.pos)
            if (i < 0 || i >= obj.length) throw runtimeError("Index $i is out of bounds for a String of length ${obj.length}", expr.pos)
            obj[i.toInt()]
        }
        // A missing key gives null, so `ages["Bob"] ?? 0` works.
        is ZynMap -> obj.entries[index] ?: ZynNull
        is ZynNull -> throw runtimeError("Cannot index into null", expr.pos)
        else -> throw runtimeError("Cannot use [ ] on a ${typeName(obj)}", expr.pos)
    }

    // ---- Members ---------------------------------------------------------

    /** Properties stored on values. Methods come from the standard library. */
    private fun property(obj: Any, name: String): Any? = when (obj) {
        is String -> when (name) {
            "length" -> obj.length.toLong()
            "indices" -> ZynRange(0, obj.length - 1L)
            else -> null
        }
        is ZynList -> when (name) {
            "size" -> obj.items.size.toLong()
            "indices" -> ZynRange(0, obj.items.size - 1L)
            else -> null
        }
        is ZynMap -> when (name) {
            "size" -> obj.entries.size.toLong()
            "keys" -> readOnlyList(obj.entries.keys.toList())
            "values" -> readOnlyList(obj.entries.values.toList())
            else -> null
        }
        is Char -> if (name == "code") obj.code.toLong() else null
        else -> null
    }

    private fun getMember(obj: Any, name: String, pos: Pos): Any {
        if (obj == ZynNull) {
            throw runtimeError("Cannot use '.$name' on null. Use '?.$name' to get null instead, or '??' for a default", pos)
        }
        return property(obj, name)
            ?: stdlib.bind(obj, name)
            ?: throw runtimeError("${typeName(obj)} has no member '$name'", pos)
    }

    // ---- Operators -------------------------------------------------------

    private fun unary(expr: Unary): Any {
        val value = evaluate(expr.operand)
        return when (expr.op.type) {
            MINUS -> when (value) {
                is Long -> exact(expr.pos) { Math.negateExact(value) }
                is Double -> -value
                else -> throw runtimeError("Cannot negate a ${typeName(value)}", expr.pos)
            }
            BANG -> {
                val bool = value as? Boolean
                    ?: throw runtimeError("'!' needs a Bool, but got ${typeName(value)}", expr.pos)
                !bool
            }
            else -> error("Unknown unary operator ${expr.op.type}")
        }
    }

    private fun binary(expr: Binary): Any {
        val op = expr.op.type

        // &&, || and ?? only evaluate the right side when needed.
        if (op == AND_AND || op == OR_OR) {
            val left = requireBool(evaluate(expr.left), expr.op)
            if (op == AND_AND && !left) return false
            if (op == OR_OR && left) return true
            return requireBool(evaluate(expr.right), expr.op)
        }
        if (op == QUESTION_QUESTION) {
            val left = evaluate(expr.left)
            return if (left == ZynNull) evaluate(expr.right) else left
        }

        val left = evaluate(expr.left)
        val right = evaluate(expr.right)
        return when (op) {
            PLUS, MINUS, STAR, SLASH, PERCENT -> arithmetic(op, left, right, expr.pos)
            EQ_EQ -> valuesEqual(left, right)
            BANG_EQ -> !valuesEqual(left, right)
            LT, LT_EQ, GT, GT_EQ -> {
                val cmp = compareValues(left, right, expr.op.pos, expr.op.text)
                when (op) {
                    LT -> cmp < 0
                    LT_EQ -> cmp <= 0
                    GT -> cmp > 0
                    else -> cmp >= 0
                }
            }
            else -> error("Unknown binary operator $op")
        }
    }

    private fun requireBool(value: Any, op: Token): Boolean =
        value as? Boolean ?: throw runtimeError("'${op.text}' needs Bool values, but got ${typeName(value)}", op.pos)

    fun arithmetic(op: TokenType, left: Any, right: Any, pos: Pos): Any {
        if (op == PLUS && left is String) return left + stringify(right)
        if (op == PLUS && left is ZynList && right is ZynList) return readOnlyList(left.items + right.items)

        if (left is Long && right is Long) {
            return exact(pos) {
                when (op) {
                    PLUS -> Math.addExact(left, right)
                    MINUS -> Math.subtractExact(left, right)
                    STAR -> Math.multiplyExact(left, right)
                    SLASH -> if (right == 0L) throw runtimeError("Division by zero", pos) else left / right
                    PERCENT -> if (right == 0L) throw runtimeError("Division by zero", pos) else left % right
                    else -> error("not arithmetic: $op")
                }
            }
        }

        // An Int mixed with a Float becomes a Float.
        if ((left is Long || left is Double) && (right is Long || right is Double)) {
            val a = (left as Number).toDouble()
            val b = (right as Number).toDouble()
            return when (op) {
                PLUS -> a + b
                MINUS -> a - b
                STAR -> a * b
                SLASH -> a / b
                PERCENT -> a % b
                else -> error("not arithmetic: $op")
            }
        }

        val symbol = mapOf(PLUS to "+", MINUS to "-", STAR to "*", SLASH to "/", PERCENT to "%")[op]
        throw runtimeError("Cannot use '$symbol' on ${typeName(left)} and ${typeName(right)}", pos)
    }

    private fun <T> exact(pos: Pos, block: () -> T): T =
        try { block() } catch (e: ArithmeticException) { throw runtimeError("Int overflow: the result is too large", pos) }

    private fun valuesEqual(a: Any, b: Any): Boolean =
        if (a is Number && b is Number) a.toDouble() == b.toDouble() else a == b

    /** Compares numbers, strings, chars and bools. Used by < > and by sorting. */
    fun compareValues(a: Any, b: Any, pos: Pos, op: String = "compare"): Int = when {
        a is Number && b is Number ->
            if (a is Long && b is Long) a.compareTo(b) else a.toDouble().compareTo(b.toDouble())
        a is String && b is String -> a.compareTo(b)
        a is Char && b is Char -> a.compareTo(b)
        a is Boolean && b is Boolean -> a.compareTo(b)
        else -> {
            val how = if (op == "compare") "" else " with '$op'"
            throw runtimeError("Cannot compare ${typeName(a)} and ${typeName(b)}$how", pos)
        }
    }

    private fun call(expr: Call): Any {
        val callee = when (val c = expr.callee) {
            is Variable -> env.lookup(c.name)?.value ?: throw runtimeError("Unknown function '${c.name}'", c.pos)
            is Get -> {
                // `a?.f()` is null when a is null, without calling anything.
                val obj = evaluate(c.obj)
                if (c.safe && obj == ZynNull) return ZynNull
                getMember(obj, c.name, c.pos)
            }
            else -> evaluate(c)
        }
        if (callee !is ZynCallable) throw runtimeError("A ${typeName(callee)} is not a function", expr.pos)
        val args = expr.args.map { evaluate(it) }
        return callValue(callee, args, expr.pos)
    }
}
