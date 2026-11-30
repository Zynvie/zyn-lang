package zyn

import zyn.TokenType.*

/** Something Zyn code can call, like `println`. User-defined functions arrive in M3. */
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

class Binding(var value: Any, val mutable: Boolean)

/** A scope holding variables. Each block will get its own child scope (M2). */
class Environment(private val parent: Environment? = null) {
    private val values = mutableMapOf<String, Binding>()

    fun define(name: String, value: Any, mutable: Boolean, pos: Pos) {
        if (name in values) throw runtimeError("'$name' is already defined", pos)
        values[name] = Binding(value, mutable)
    }

    fun lookup(name: String): Binding? = values[name] ?: parent?.lookup(name)
}

/**
 * Runs a program by walking the AST.
 *
 * Runtime values are plain Kotlin values:
 *   Int → Long, Float → Double, Bool → Boolean, String → String, Char → Char, Unit → Unit
 */
class Interpreter(private val output: (String) -> Unit = { print(it) }) {
    private val globals = Environment()
    private var env = globals

    init {
        val noPos = Pos(0, 0)
        globals.define("print", NativeFunction("print", 1..1) { _, args, _ ->
            output(stringify(args[0]))
        }, mutable = false, noPos)
        globals.define("println", NativeFunction("println", 0..1) { _, args, _ ->
            output((args.firstOrNull()?.let(::stringify) ?: "") + "\n")
        }, mutable = false, noPos)
    }

    fun run(program: List<Stmt>) {
        for (stmt in program) execute(stmt)
    }

    // ---- Statements ------------------------------------------------------

    private fun execute(stmt: Stmt) {
        when (stmt) {
            is LetStmt -> {
                val value = evaluate(stmt.value)
                if (stmt.type != null) checkType(stmt.type, value, stmt.value.pos)
                env.define(stmt.name, value, stmt.mutable, stmt.pos)
            }
            is AssignStmt -> assign(stmt)
            is ExprStmt -> evaluate(stmt.expr)
        }
    }

    private fun assign(stmt: AssignStmt) {
        val binding = env.lookup(stmt.name)
            ?: throw runtimeError("Unknown variable '${stmt.name}'", stmt.pos)
        if (!binding.mutable) {
            throw runtimeError(
                "Cannot change '${stmt.name}' because it was declared with 'let'. Use 'var' if it needs to change",
                stmt.pos,
            )
        }
        val right = evaluate(stmt.value)
        val newValue = when (stmt.op.type) {
            EQ -> right
            PLUS_EQ -> arithmetic(PLUS, binding.value, right, stmt.op.pos)
            MINUS_EQ -> arithmetic(MINUS, binding.value, right, stmt.op.pos)
            STAR_EQ -> arithmetic(STAR, binding.value, right, stmt.op.pos)
            SLASH_EQ -> arithmetic(SLASH, binding.value, right, stmt.op.pos)
            PERCENT_EQ -> arithmetic(PERCENT, binding.value, right, stmt.op.pos)
            else -> error("Unknown assignment operator ${stmt.op.type}")
        }
        // Variables keep their type. The type checker (M6) will catch this before the program runs.
        if (typeName(newValue) != typeName(binding.value)) {
            throw runtimeError(
                "'${stmt.name}' is ${typeName(binding.value)}, so it can't hold ${typeName(newValue)}",
                stmt.value.pos,
            )
        }
        binding.value = newValue
    }

    private fun checkType(type: TypeRef, value: Any, pos: Pos) {
        val known = setOf("Int", "Float", "Bool", "String", "Char", "Unit")
        if (type.name !in known) throw runtimeError("Unknown type '$type'", type.pos)
        if (type.args.isNotEmpty() || type.nullable) throw runtimeError("Type '$type' is not supported yet", type.pos)
        if (typeName(value) != type.name) {
            throw runtimeError("Expected a value of type ${type.name}, but got ${typeName(value)}", pos)
        }
    }

    // ---- Expressions -----------------------------------------------------

    fun evaluate(expr: Expr): Any = when (expr) {
        is IntLit -> expr.value
        is FloatLit -> expr.value
        is StringLit -> expr.value
        is CharLit -> expr.value
        is BoolLit -> expr.value
        is Variable -> env.lookup(expr.name)?.value
            ?: throw runtimeError("Unknown variable '${expr.name}'", expr.pos)
        is Unary -> unary(expr)
        is Binary -> binary(expr)
        is Call -> call(expr)
    }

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

        // && and || only evaluate the right side when needed.
        if (op == AND_AND || op == OR_OR) {
            val left = requireBool(evaluate(expr.left), expr.op)
            if (op == AND_AND && !left) return false
            if (op == OR_OR && left) return true
            return requireBool(evaluate(expr.right), expr.op)
        }

        val left = evaluate(expr.left)
        val right = evaluate(expr.right)
        return when (op) {
            PLUS, MINUS, STAR, SLASH, PERCENT -> arithmetic(op, left, right, expr.pos)
            EQ_EQ -> valuesEqual(left, right)
            BANG_EQ -> !valuesEqual(left, right)
            LT, LT_EQ, GT, GT_EQ -> {
                val cmp = compare(left, right, expr.op)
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

    private fun compare(a: Any, b: Any, op: Token): Int = when {
        a is Number && b is Number ->
            if (a is Long && b is Long) a.compareTo(b) else a.toDouble().compareTo(b.toDouble())
        a is String && b is String -> a.compareTo(b)
        a is Char && b is Char -> a.compareTo(b)
        else -> throw runtimeError("Cannot compare ${typeName(a)} and ${typeName(b)} with '${op.text}'", op.pos)
    }

    private fun call(expr: Call): Any {
        val callee = evaluate(expr.callee)
        if (callee !is ZynCallable) throw runtimeError("A ${typeName(callee)} is not a function", expr.pos)
        val args = expr.args.map { evaluate(it) }
        if (args.size !in callee.arity) {
            val expected = if (callee.arity.first == callee.arity.last) "${callee.arity.first}" else
                "${callee.arity.first} to ${callee.arity.last}"
            throw runtimeError("'${callee.name}' takes $expected argument(s), but got ${args.size}", expr.pos)
        }
        return callee.call(this, args, expr.pos)
    }

    // ---- Values ----------------------------------------------------------

    companion object {
        fun typeName(value: Any): String = when (value) {
            is Long -> "Int"
            is Double -> "Float"
            is Boolean -> "Bool"
            is String -> "String"
            is Char -> "Char"
            is Unit -> "Unit"
            is ZynCallable -> "Function"
            else -> value::class.simpleName ?: "?"
        }

        fun stringify(value: Any): String = when (value) {
            is Unit -> "Unit"
            else -> value.toString()
        }
    }
}
