package zyn

import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Opcodes.*
import zyn.TokenType.*

/*
 * The compiler: turns a type-checked Zyn file into a JVM class.
 *
 *   geometry.zyn → class GeometryZyn
 *     - each top-level fn      → a static method
 *     - each top-level let/var → a static field
 *     - the top-level code     → static method zyn$run()
 *     - main(String[])         → starts zyn$run() through the runtime (zyn.runtime.Zyn)
 *
 * Bytecode is written with ASM. Types come from the type checker, which must run first.
 * Features the compiler can't handle yet stop with a "Compile error" that says so.
 */

/** How a Zyn value is stored on the JVM. */
enum class JType(val desc: String, val slots: Int) {
    LONG("J", 2), DOUBLE("D", 2), BOOL("Z", 1), CHAR("C", 1),
    STRING("Ljava/lang/String;", 1), OBJECT("Ljava/lang/Object;", 1), VOID("V", 0);
}

private const val RT = "zyn/runtime/Zyn"

/** Where `continue` and `break` jump to in a loop. */
private class Loop(val continueLabel: Label, val breakLabel: Label)

fun compileError(message: String, pos: Pos) = ZynError("Compile error", message, pos)

private fun notYet(what: String, milestone: String, pos: Pos): Nothing =
    throw compileError("The compiler can't handle $what yet (coming in $milestone). 'zyn run' can run it", pos)

/** The JVM class name for a file: "bench.zyn" → "BenchZyn". */
fun classNameFor(file: String): String {
    val base = file.substringAfterLast('/').removeSuffix(".zyn")
        .split('-', '_', '.').filter { it.isNotEmpty() }
        .joinToString("") { part -> part.replaceFirstChar { it.uppercase() } }
        .filter { it.isLetterOrDigit() }
    return (if (base.isEmpty() || !base[0].isLetter()) "Program$base" else base) + "Zyn"
}

class Compiler(private val checker: Checker, private val file: String) {
    val className = classNameFor(file)

    private val globals = mutableMapOf<String, JType>()
    private val functions = mutableMapOf<String, FnDecl>()
    private lateinit var cw: ClassWriter

    /** Compiles the program. Returns the class files: JVM internal name → bytes. */
    fun compile(program: List<Stmt>): Map<String, ByteArray> {
        cw = object : ClassWriter(COMPUTE_FRAMES) {
            // Only needed when two branches leave different types on the stack: Object fits both.
            override fun getCommonSuperClass(type1: String, type2: String) = if (type1 == type2) type1 else "java/lang/Object"
        }
        cw.visit(V17, ACC_PUBLIC or ACC_FINAL or ACC_SUPER, className, null, "java/lang/Object", null)
        cw.visitSource(file, null)

        for (stmt in program) {
            when (stmt) {
                is FnDecl -> {
                    if (stmt.receiver != null) notYet("extension functions", "C5", stmt.pos)
                    if (stmt.typeParams.isNotEmpty()) notYet("generic functions", "C5", stmt.pos)
                    functions[stmt.name] = stmt
                }
                is LetStmt -> {
                    val type = valueType(checker.letTypes.getValue(stmt), stmt.pos)
                    globals[stmt.name] = type
                    cw.visitField(ACC_PUBLIC or ACC_STATIC, stmt.name, type.desc, null, null).visitEnd()
                }
                is DataDecl, is EnumDecl -> notYet("data types and enums", "C4", stmt.pos)
                is ClassDecl -> notYet("classes", "C5", stmt.pos)
                is ImportStmt -> notYet("imports", "C6", stmt.pos)
                else -> {}
            }
        }
        for (fn in functions.values) compileFunction(fn)
        compileRun(program)
        compileMain()
        cw.visitEnd()
        return mapOf(className to cw.toByteArray())
    }

    // ---- Types ---------------------------------------------------------------

    /** The JVM type for storing a value. Unit values are stored as the Unit object. */
    private fun valueType(t: Type, pos: Pos): JType = when (val n = norm(t)) {
        Types.INT -> JType.LONG
        Types.FLOAT -> JType.DOUBLE
        Types.BOOL -> JType.BOOL
        Types.CHAR -> JType.CHAR
        Types.STRING -> JType.STRING
        Types.UNIT -> JType.OBJECT
        // Collections, ranges, nullable values and generic values are objects (numbers boxed as Long, Double, ...)
        else -> when {
            n is NullableType || n is VarType || n is ParamType || n == Types.ANY -> JType.OBJECT
            n is SimpleType && n.name in setOf("List", "MutableList", "Map", "MutableMap", "Range", "Iterable") -> JType.OBJECT
            else -> notYet("values of type ${show(n)}", milestoneFor(n), pos)
        }
    }

    /** The JVM type for a function's result: Unit (and Nothing) return nothing. */
    private fun returnType(t: Type, pos: Pos): JType = when (norm(t)) {
        Types.UNIT, Types.NOTHING -> JType.VOID
        else -> valueType(t, pos)
    }

    private fun milestoneFor(t: Type): String = when {
        t is FnType -> "C3"
        t is SimpleType && (checker.isDataName(t.name) || checker.enumInfo(t.name) != null) -> "C4"
        else -> "C5"
    }

    private fun descriptor(params: List<JType>, ret: JType) = params.joinToString("", "(", ")") { it.desc } + ret.desc

    // ---- Methods -------------------------------------------------------------

    private fun compileFunction(fn: FnDecl) {
        val sig = checker.fnSigs[fn] ?: throw compileError("'${fn.name}' was never type-checked", fn.pos)
        val params = sig.params.map { valueType(it.type, fn.pos) }
        val ret = returnType(sig.ret, fn.pos)
        val mv = cw.visitMethod(ACC_PUBLIC or ACC_STATIC, fn.name, descriptor(params, ret), null, null)
        mv.visitCode()
        val gen = MethodGen(mv, ret, fn.name, topLevel = false)
        fn.params.zip(params).forEach { (p, t) -> gen.declare(p.name, t) }

        if (fn.expressionBody) {
            val expr = (fn.body.statements.single() as ExprStmt).expr
            gen.line(expr.pos)
            gen.returnValue(gen.expr(expr), expr)
        } else {
            gen.statements(fn.body.statements)
            if (ret == JType.VOID) {
                mv.visitInsn(Opcodes.RETURN)
            } else {
                // The type checker makes sure this can't be reached; the JVM still wants something here.
                gen.throwError("'${fn.name}' reached its end without returning a value")
            }
        }
        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }

    /** zyn$run(): the top-level code, then main() if there is one. */
    private fun compileRun(program: List<Stmt>) {
        val mv = cw.visitMethod(ACC_PUBLIC or ACC_STATIC, "zyn\$run", "()V", null, null)
        mv.visitCode()
        val gen = MethodGen(mv, JType.VOID, "zyn\$run", topLevel = true)
        gen.statements(program.filter { it !is FnDecl && it !is TestDecl })
        if ("main" in functions) mv.visitMethodInsn(INVOKESTATIC, className, "main", "()V", false)
        mv.visitInsn(Opcodes.RETURN)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }

    /** The standard Java entry point, so `java -jar` can run the program. */
    private fun compileMain() {
        val mv = cw.visitMethod(ACC_PUBLIC or ACC_STATIC, "main", "([Ljava/lang/String;)V", null, null)
        mv.visitCode()
        mv.visitLdcInsn(org.objectweb.asm.Type.getObjectType(className))
        mv.visitMethodInsn(INVOKESTATIC, RT, "start", "(Ljava/lang/Class;)V", false)
        mv.visitInsn(Opcodes.RETURN)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }

    /** Writes the bytecode of one method. */
    private inner class MethodGen(
        val mv: MethodVisitor,
        val returnType: JType,
        val name: String,
        val topLevel: Boolean,
    ) {
        private val scopes = ArrayDeque<MutableMap<String, Pair<Int, JType>>>().apply { addLast(mutableMapOf()) }
        private var nextSlot = 0
        private val loops = ArrayDeque<Loop>()

        fun declare(name: String?, type: JType): Int {
            val slot = nextSlot
            nextSlot += maxOf(1, type.slots)
            if (name != null) scopes.last()[name] = slot to type
            return slot
        }

        private fun local(name: String): Pair<Int, JType>? {
            for (scope in scopes.reversed()) scope[name]?.let { return it }
            return null
        }

        private inline fun <T> scoped(block: () -> T): T {
            scopes.addLast(mutableMapOf())
            try { return block() } finally { scopes.removeLast() }
        }

        fun line(pos: Pos) {
            val label = Label()
            mv.visitLabel(label)
            mv.visitLineNumber(pos.line, label)
        }

        fun throwError(message: String) {
            mv.visitTypeInsn(NEW, "zyn/runtime/ZynException")
            mv.visitInsn(DUP)
            mv.visitLdcInsn(message)
            mv.visitMethodInsn(INVOKESPECIAL, "zyn/runtime/ZynException", "<init>", "(Ljava/lang/String;)V", false)
            mv.visitInsn(ATHROW)
        }

        private fun typeOf(e: Expr): Type = checker.exprTypes[e] ?: throw compileError("This expression was never type-checked", e.pos)

        private fun isNothing(e: Expr) = norm(typeOf(e)) == Types.NOTHING

        // ---- Loading and storing ----

        private fun load(slot: Int, type: JType) = mv.visitVarInsn(
            when (type) {
                JType.LONG -> LLOAD; JType.DOUBLE -> DLOAD; JType.BOOL, JType.CHAR -> ILOAD
                else -> ALOAD
            }, slot,
        )

        private fun store(slot: Int, type: JType) = mv.visitVarInsn(
            when (type) {
                JType.LONG -> LSTORE; JType.DOUBLE -> DSTORE; JType.BOOL, JType.CHAR -> ISTORE
                else -> ASTORE
            }, slot,
        )

        private fun pop(type: JType) {
            when (type.slots) {
                2 -> mv.visitInsn(POP2)
                1 -> mv.visitInsn(POP)
            }
        }

        private fun pushLong(v: Long) = when (v) {
            0L -> mv.visitInsn(LCONST_0)
            1L -> mv.visitInsn(LCONST_1)
            else -> mv.visitLdcInsn(v)
        }

        private fun pushInt(v: Int) = when (v) {
            in -1..5 -> mv.visitInsn(ICONST_0 + v)
            in Byte.MIN_VALUE..Byte.MAX_VALUE -> mv.visitIntInsn(BIPUSH, v)
            in Short.MIN_VALUE..Short.MAX_VALUE -> mv.visitIntInsn(SIPUSH, v)
            else -> mv.visitLdcInsn(v)
        }

        /** Converts the value on the stack from one type to another, boxing and unboxing as needed. */
        private fun coerce(from: JType, to: JType, pos: Pos) {
            when {
                from == to -> {}
                to == JType.VOID -> pop(from)
                from == JType.VOID && to == JType.OBJECT -> pushUnit()
                from == JType.LONG && to == JType.DOUBLE -> mv.visitInsn(L2D)
                from == JType.STRING && to == JType.OBJECT -> {}
                to == JType.OBJECT -> box(from)
                from == JType.OBJECT -> unbox(to)
                else -> throw compileError("Can't convert $from to $to here", pos)
            }
        }

        private fun box(type: JType) {
            val (owner, desc) = when (type) {
                JType.LONG -> "java/lang/Long" to "(J)Ljava/lang/Long;"
                JType.DOUBLE -> "java/lang/Double" to "(D)Ljava/lang/Double;"
                JType.BOOL -> "java/lang/Boolean" to "(Z)Ljava/lang/Boolean;"
                else -> "java/lang/Character" to "(C)Ljava/lang/Character;"
            }
            mv.visitMethodInsn(INVOKESTATIC, owner, "valueOf", desc, false)
        }

        private fun unbox(type: JType) {
            when (type) {
                // Through Number, so an Int that arrives where a Float is wanted still works
                JType.LONG -> { mv.visitTypeInsn(CHECKCAST, "java/lang/Number"); mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Number", "longValue", "()J", false) }
                JType.DOUBLE -> { mv.visitTypeInsn(CHECKCAST, "java/lang/Number"); mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Number", "doubleValue", "()D", false) }
                JType.BOOL -> { mv.visitTypeInsn(CHECKCAST, "java/lang/Boolean"); mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false) }
                JType.CHAR -> { mv.visitTypeInsn(CHECKCAST, "java/lang/Character"); mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Character", "charValue", "()C", false) }
                JType.STRING -> mv.visitTypeInsn(CHECKCAST, "java/lang/String")
                else -> {}
            }
        }

        /** What an expression's value should be on the stack: VOID for Unit and Nothing. */
        private fun wanted(e: Expr): JType = returnType(typeOf(e), e.pos)

        private fun pushUnit() = mv.visitFieldInsn(GETSTATIC, "zyn/runtime/Unit", "INSTANCE", "Lzyn/runtime/Unit;")

        /** Turns the value on the stack into a String, the way Zyn prints it. */
        private fun toStr(type: JType) {
            when (type) {
                JType.STRING -> {}
                JType.VOID -> mv.visitLdcInsn("Unit")
                else -> mv.visitMethodInsn(INVOKESTATIC, RT, "str", "(${if (type == JType.STRING) "Ljava/lang/Object;" else type.desc})Ljava/lang/String;", false)
            }
        }

        // ---- Statements ----

        fun statements(list: List<Stmt>) {
            for (s in list) statement(s)
        }

        fun statement(s: Stmt) {
            line(s.pos)
            when (s) {
                is ExprStmt -> pop(expr(s.expr))
                is LetStmt -> {
                    val type = valueType(checker.letTypes.getValue(s), s.pos)
                    coerce(expr(s.value), type, s.value.pos)
                    if (topLevel && scopes.size == 1) {
                        mv.visitFieldInsn(PUTSTATIC, className, s.name, type.desc)
                    } else {
                        // Declared after the value, so `let x = x + 1` uses the outer x
                        store(declare(s.name, type), type)
                    }
                }
                is AssignStmt -> assign(s)
                is ReturnStmt -> {
                    if (s.value == null) {
                        mv.visitInsn(Opcodes.RETURN)
                    } else {
                        returnValue(expr(s.value), s.value)
                    }
                }
                is WhileStmt -> {
                    val top = Label()
                    val end = Label()
                    mv.visitLabel(top)
                    condition(s.condition, end)
                    loops.addLast(Loop(top, end))
                    block(s.body)
                    loops.removeLast()
                    mv.visitJumpInsn(GOTO, top)
                    mv.visitLabel(end)
                }
                is ForStmt -> forLoop(s)
                is BreakStmt -> mv.visitJumpInsn(GOTO, loops.last().breakLabel)
                is ContinueStmt -> mv.visitJumpInsn(GOTO, loops.last().continueLabel)
                is FnDecl -> notYet("functions inside functions", "C3", s.pos)
                is TestDecl -> {}
                else -> notYet("this statement", "a later milestone", s.pos)
            }
        }

        fun returnValue(type: JType, value: Expr) {
            if (isNothing(value)) return
            if (returnType == JType.VOID) {
                pop(type)
                mv.visitInsn(Opcodes.RETURN)
                return
            }
            coerce(type, returnType, value.pos)
            mv.visitInsn(
                when (returnType) {
                    JType.LONG -> LRETURN; JType.DOUBLE -> DRETURN; JType.BOOL, JType.CHAR -> IRETURN
                    else -> ARETURN
                },
            )
        }

        private fun block(b: Block) = scoped { statements(b.statements) }

        /** Compiles a block whose last expression is its value, of type [type] (VOID: no value). */
        private fun blockValue(b: Block, type: JType) = scoped {
            val stmts = b.statements
            val last = stmts.lastOrNull()
            if (type == JType.VOID || last !is ExprStmt) {
                statements(stmts)
            } else {
                statements(stmts.dropLast(1))
                line(last.pos)
                val t = expr(last.expr)
                if (!isNothing(last.expr)) coerce(t, type, last.pos)
            }
        }

        private fun assignIndex(s: AssignStmt, target: Index) {
            val objType = norm(typeOf(target.obj)) as SimpleType
            val isMap = objType.name == "Map" || objType.name == "MutableMap"
            val elemType = valueType(elementType(objType), s.pos)
            val obj = declare(null, JType.OBJECT)
            expr(target.obj)
            store(obj, JType.OBJECT)
            val key = declare(null, if (isMap) JType.OBJECT else JType.LONG)
            if (isMap) coerce(expr(target.index), JType.OBJECT, target.index.pos) else expr(target.index)
            store(key, if (isMap) JType.OBJECT else JType.LONG)

            load(obj, JType.OBJECT)
            load(key, if (isMap) JType.OBJECT else JType.LONG)
            if (s.op.type == EQ) {
                coerce(expr(s.value), JType.OBJECT, s.value.pos)
            } else {
                // items[i] += x: read the current value first
                load(obj, JType.OBJECT)
                load(key, if (isMap) JType.OBJECT else JType.LONG)
                if (isMap) mv.visitMethodInsn(INVOKESTATIC, RT, "mapGetExisting", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", false)
                else mv.visitMethodInsn(INVOKESTATIC, RT, "listGet", "(Ljava/lang/Object;J)Ljava/lang/Object;", false)
                unbox(elemType)
                val op = when (s.op.type) {
                    PLUS_EQ -> PLUS; MINUS_EQ -> MINUS; STAR_EQ -> STAR; SLASH_EQ -> SLASH
                    else -> PERCENT
                }
                coerce(arithmetic(op, elemType, expr(s.value), elemType, s.pos), JType.OBJECT, s.pos)
            }
            if (isMap) mv.visitMethodInsn(INVOKESTATIC, RT, "mapPut", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V", false)
            else mv.visitMethodInsn(INVOKESTATIC, RT, "listSet", "(Ljava/lang/Object;JLjava/lang/Object;)V", false)
        }

        private fun assign(s: AssignStmt) {
            if (s.target is Index) return assignIndex(s, s.target)
            val target = s.target as? Variable ?: notYet("assigning to properties", "C5", s.pos)
            val local = local(target.name)
            val type = local?.second ?: globals[target.name] ?: throw compileError("Unknown variable '${target.name}'", target.pos)
            if (s.op.type == EQ) {
                coerce(expr(s.value), type, s.value.pos)
            } else {
                loadVariable(target.name, target.pos)
                val right = expr(s.value)
                val op = when (s.op.type) {
                    PLUS_EQ -> PLUS; MINUS_EQ -> MINUS; STAR_EQ -> STAR; SLASH_EQ -> SLASH
                    else -> PERCENT
                }
                arithmetic(op, type, right, type, s.pos)
            }
            if (local != null) store(local.first, type) else mv.visitFieldInsn(PUTSTATIC, className, target.name, type.desc)
        }

        /** for x in list / string / range, for i, x in list, for key, value in map. */
        private fun iteratorLoop(s: ForStmt) = scoped {
            val iterType = typeOf(s.iterable)
            val isMap = (norm(iterType) as SimpleType).name.let { it == "Map" || it == "MutableMap" }
            val types = loopTypes(iterType, s.names.size).map { valueType(it, s.pos) }
            val iterator = declare(null, JType.OBJECT)
            expr(s.iterable)
            mv.visitMethodInsn(INVOKESTATIC, RT, "iterator", "(Ljava/lang/Object;)Ljava/util/Iterator;", false)
            store(iterator, JType.OBJECT)
            val withIndex = s.names.size == 2 && !isMap
            val index = if (withIndex) declare(null, JType.LONG) else -1
            if (withIndex) { mv.visitInsn(LCONST_0); store(index, JType.LONG) }

            val top = Label()
            val next = Label()
            val done = Label()
            mv.visitLabel(top)
            load(iterator, JType.OBJECT)
            mv.visitMethodInsn(INVOKEINTERFACE, "java/util/Iterator", "hasNext", "()Z", true)
            mv.visitJumpInsn(IFEQ, done)
            scoped {
                load(iterator, JType.OBJECT)
                mv.visitMethodInsn(INVOKEINTERFACE, "java/util/Iterator", "next", "()Ljava/lang/Object;", true)
                if (isMap) {
                    mv.visitTypeInsn(CHECKCAST, "java/util/Map\$Entry")
                    val entry = declare(null, JType.OBJECT)
                    store(entry, JType.OBJECT)
                    for ((i, method) in listOf("getKey", "getValue").withIndex()) {
                        load(entry, JType.OBJECT)
                        mv.visitMethodInsn(INVOKEINTERFACE, "java/util/Map\$Entry", method, "()Ljava/lang/Object;", true)
                        unbox(types[i])
                        store(declare(s.names[i], types[i]), types[i])
                    }
                } else {
                    val itemType = types.last()
                    unbox(itemType)
                    val item = declare(s.names.last(), itemType)
                    store(item, itemType)
                    if (withIndex) {
                        load(index, JType.LONG)
                        store(declare(s.names[0], JType.LONG), JType.LONG)
                    }
                }
                loops.addLast(Loop(next, done))
                block(s.body)
                loops.removeLast()
            }
            mv.visitLabel(next)
            if (withIndex) {
                load(index, JType.LONG)
                mv.visitInsn(LCONST_1)
                mv.visitInsn(LADD)
                store(index, JType.LONG)
            }
            mv.visitJumpInsn(GOTO, top)
            mv.visitLabel(done)
        }

        /** for i in a..b / a..<b is compiled to a plain counting loop; anything else uses an iterator. */
        private fun forLoop(s: ForStmt) {
            val range = s.iterable as? RangeExpr
            if (range == null || s.names.size != 1) return iteratorLoop(s)
            scoped {
                val counter = declare(null, JType.LONG)
                val end = declare(null, JType.LONG)
                coerce(expr(range.start), JType.LONG, range.start.pos)
                store(counter, JType.LONG)
                coerce(expr(range.end), JType.LONG, range.end.pos)
                if (!range.inclusive) {
                    pushLong(1)
                    mv.visitMethodInsn(INVOKESTATIC, RT, "sub", "(JJ)J", false)
                }
                store(end, JType.LONG)

                val top = Label()
                val next = Label()
                val done = Label()
                mv.visitLabel(top)
                load(counter, JType.LONG)
                load(end, JType.LONG)
                mv.visitInsn(LCMP)
                mv.visitJumpInsn(IFGT, done)
                scoped {
                    val loopVar = declare(s.names[0], JType.LONG)
                    load(counter, JType.LONG)
                    store(loopVar, JType.LONG)
                    loops.addLast(Loop(next, done))
                    block(s.body)
                    loops.removeLast()
                }
                // Stop at the end without adding 1, so a range ending at the largest Int doesn't overflow
                mv.visitLabel(next)
                load(counter, JType.LONG)
                load(end, JType.LONG)
                mv.visitInsn(LCMP)
                mv.visitJumpInsn(IFGE, done)
                load(counter, JType.LONG)
                mv.visitInsn(LCONST_1)
                mv.visitInsn(LADD)
                store(counter, JType.LONG)
                mv.visitJumpInsn(GOTO, top)
                mv.visitLabel(done)
            }
        }

        /** Jumps to [ifFalse] when the condition is false. */
        private fun condition(cond: Expr, ifFalse: Label) {
            coerce(expr(cond), JType.BOOL, cond.pos)
            mv.visitJumpInsn(IFEQ, ifFalse)
        }

        // ---- Expressions: each pushes its value and returns its JVM type ----

        /** Pushes the value of [e] as the JVM type of its Zyn type (unboxing after smart casts, for example). */
        fun expr(e: Expr): JType {
            val produced = exprRaw(e)
            val want = wanted(e)
            coerce(produced, want, e.pos)
            return want
        }

        private fun exprRaw(e: Expr): JType = when (e) {
            is IntLit -> { pushLong(e.value); JType.LONG }
            is FloatLit -> { mv.visitLdcInsn(e.value); JType.DOUBLE }
            is BoolLit -> { mv.visitInsn(if (e.value) ICONST_1 else ICONST_0); JType.BOOL }
            is CharLit -> { pushInt(e.value.code); JType.CHAR }
            is StringLit -> { mv.visitLdcInsn(e.value); JType.STRING }
            is Variable -> loadVariable(e.name, e.pos)
            is StringTemplate -> {
                mv.visitTypeInsn(NEW, "java/lang/StringBuilder")
                mv.visitInsn(DUP)
                mv.visitMethodInsn(INVOKESPECIAL, "java/lang/StringBuilder", "<init>", "()V", false)
                for (part in e.parts) {
                    if (part is Expr) toStr(expr(part)) else mv.visitLdcInsn(part as String)
                    mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false)
                }
                mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/StringBuilder", "toString", "()Ljava/lang/String;", false)
                JType.STRING
            }
            is Unary -> unary(e)
            is Binary -> binary(e)
            is IfExpr -> ifExpr(e)
            is Call -> call(e)
            is NullLit -> { mv.visitInsn(ACONST_NULL); JType.OBJECT }
            is ListLit -> {
                objectArray(e.items)
                mv.visitMethodInsn(INVOKESTATIC, RT, "list", "([Ljava/lang/Object;)Ljava/util/List;", false)
                JType.OBJECT
            }
            is MapLit -> {
                objectArray(e.entries.flatMap { listOf(it.first, it.second) })
                mv.visitMethodInsn(INVOKESTATIC, RT, "map", "([Ljava/lang/Object;)Ljava/util/Map;", false)
                JType.OBJECT
            }
            is RangeExpr -> {
                expr(e.start)
                expr(e.end)
                mv.visitInsn(if (e.inclusive) ICONST_1 else ICONST_0)
                mv.visitMethodInsn(INVOKESTATIC, RT, "range", "(JJZ)Lzyn/runtime/Range;", false)
                JType.OBJECT
            }
            is Index -> index(e)
            is Get -> get(e)
            is Lambda -> notYet("lambdas", "C3", e.pos)
            is MatchExpr -> notYet("match", "C4", e.pos)
            is IsExpr -> notYet("'is'", "C4", e.pos)
            else -> notYet("this expression", "a later milestone", e.pos)
        }

        /** Pushes an Object[] holding the (boxed) values of [items]. */
        private fun objectArray(items: List<Expr>) {
            pushInt(items.size)
            mv.visitTypeInsn(ANEWARRAY, "java/lang/Object")
            for ((i, item) in items.withIndex()) {
                mv.visitInsn(DUP)
                pushInt(i)
                coerce(expr(item), JType.OBJECT, item.pos)
                mv.visitInsn(AASTORE)
            }
        }

        private fun index(e: Index): JType {
            val objType = norm(typeOf(e.obj)) as SimpleType
            expr(e.obj)
            return when (objType.name) {
                "String" -> {
                    expr(e.index)
                    mv.visitMethodInsn(INVOKESTATIC, RT, "charAt", "(Ljava/lang/String;J)C", false)
                    JType.CHAR
                }
                "Map", "MutableMap" -> {
                    coerce(expr(e.index), JType.OBJECT, e.index.pos)
                    mv.visitMethodInsn(INVOKESTATIC, RT, "mapGet", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", false)
                    JType.OBJECT
                }
                else -> {
                    expr(e.index)
                    mv.visitMethodInsn(INVOKESTATIC, RT, "listGet", "(Ljava/lang/Object;J)Ljava/lang/Object;", false)
                    JType.OBJECT
                }
            }
        }

        /** obj.name, or obj?.name: null when obj is null. */
        private fun get(e: Get): JType {
            val objType = nonNull(typeOf(e.obj))
            if (!e.safe) {
                expr(e.obj)
                return property(objType, e.name, e.pos)
            }
            val isNull = Label()
            val end = Label()
            coerce(expr(e.obj), JType.OBJECT, e.pos)
            mv.visitInsn(DUP)
            mv.visitJumpInsn(IFNULL, isNull)
            unbox(valueType(objType, e.pos))
            coerce(property(objType, e.name, e.pos), JType.OBJECT, e.pos)
            mv.visitJumpInsn(GOTO, end)
            mv.visitLabel(isNull) // the null from DUP is the result
            mv.visitLabel(end)
            return JType.OBJECT
        }

        /** Reads a property of the value on the stack. */
        private fun property(objType: Type, name: String, pos: Pos): JType {
            val t = norm(objType) as? SimpleType ?: notYet("this member", "C5", pos)
            fun rt(method: String, desc: String, result: JType): JType {
                mv.visitMethodInsn(INVOKESTATIC, RT, method, desc, false)
                return result
            }
            return when ("${t.name}.$name") {
                "String.length" -> {
                    mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/String", "length", "()I", false)
                    mv.visitInsn(I2L)
                    JType.LONG
                }
                "Char.code" -> { mv.visitInsn(I2L); JType.LONG }
                "String.indices", "List.indices", "MutableList.indices" -> rt("indices", "(Ljava/lang/Object;)Lzyn/runtime/Range;", JType.OBJECT)
                "List.size", "MutableList.size", "Map.size", "MutableMap.size" -> rt("size", "(Ljava/lang/Object;)J", JType.LONG)
                "Map.keys", "MutableMap.keys" -> rt("keys", "(Ljava/lang/Object;)Ljava/util/List;", JType.OBJECT)
                "Map.values", "MutableMap.values" -> rt("values", "(Ljava/lang/Object;)Ljava/util/List;", JType.OBJECT)
                else -> notYet("the member '$name' of ${show(t)}", if (checker.isDataName(t.name)) "C4" else "C5", pos)
            }
        }

        private fun loadVariable(name: String, pos: Pos): JType {
            local(name)?.let { (slot, type) -> load(slot, type); return type }
            globals[name]?.let { type -> mv.visitFieldInsn(GETSTATIC, className, name, type.desc); return type }
            if (name in functions) notYet("functions as values", "C3", pos)
            notYet("'$name' here", "a later milestone", pos)
        }

        private fun unary(e: Unary): JType {
            val t = expr(e.operand)
            return when (e.op.type) {
                MINUS -> if (t == JType.LONG) {
                    mv.visitMethodInsn(INVOKESTATIC, RT, "neg", "(J)J", false)
                    JType.LONG
                } else {
                    mv.visitInsn(DNEG)
                    JType.DOUBLE
                }
                else -> { // !
                    mv.visitInsn(ICONST_1)
                    mv.visitInsn(IXOR)
                    JType.BOOL
                }
            }
        }

        /** Applies + - * / % to the two values on the stack (the right one has type [right]). */
        private fun arithmetic(op: TokenType, left: JType, right: JType, result: JType, pos: Pos): JType {
            if (left == JType.STRING && op == PLUS) {
                // left is under right on the stack: concat(left, str(right))
                toStr(right)
                mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/String", "concat", "(Ljava/lang/String;)Ljava/lang/String;", false)
                return JType.STRING
            }
            if (result == JType.OBJECT) { // list + list
                mv.visitMethodInsn(INVOKESTATIC, RT, "concat", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/util/List;", false)
                return JType.OBJECT
            }
            if (result == JType.LONG) {
                val method = mapOf(PLUS to "add", MINUS to "sub", STAR to "mul", SLASH to "div", PERCENT to "rem").getValue(op)
                mv.visitMethodInsn(INVOKESTATIC, RT, method, "(JJ)J", false)
                return JType.LONG
            }
            // Float arithmetic. The right value is on top, so convert it; the left one was converted already.
            coerce(right, JType.DOUBLE, pos)
            mv.visitInsn(mapOf(PLUS to DADD, MINUS to DSUB, STAR to DMUL, SLASH to DDIV, PERCENT to DREM).getValue(op))
            return JType.DOUBLE
        }

        private fun binary(e: Binary): JType {
            val op = e.op.type
            if (op == AND_AND || op == OR_OR) {
                val shortCut = Label()
                val end = Label()
                coerce(expr(e.left), JType.BOOL, e.left.pos)
                mv.visitJumpInsn(if (op == AND_AND) IFEQ else IFNE, shortCut)
                coerce(expr(e.right), JType.BOOL, e.right.pos)
                mv.visitJumpInsn(GOTO, end)
                mv.visitLabel(shortCut)
                mv.visitInsn(if (op == AND_AND) ICONST_0 else ICONST_1)
                mv.visitLabel(end)
                return JType.BOOL
            }
            if (op == QUESTION_QUESTION) {
                // left ?? right: the left value unless it's null
                val end = Label()
                coerce(expr(e.left), JType.OBJECT, e.left.pos)
                mv.visitInsn(DUP)
                mv.visitJumpInsn(IFNONNULL, end)
                mv.visitInsn(POP)
                coerce(expr(e.right), JType.OBJECT, e.right.pos)
                mv.visitLabel(end)
                return JType.OBJECT
            }

            if (op in setOf(PLUS, MINUS, STAR, SLASH, PERCENT)) {
                val result = valueType(typeOf(e), e.pos)
                var left = expr(e.left)
                if (result == JType.DOUBLE) {
                    coerce(left, JType.DOUBLE, e.left.pos)
                    left = JType.DOUBLE
                }
                val right = expr(e.right)
                return arithmetic(op, left, right, result, e.pos)
            }

            // Comparisons and equality
            val lt = valueType(typeOf(e.left), e.left.pos)
            val rt = valueType(typeOf(e.right), e.right.pos)
            val numeric = lt in setOf(JType.LONG, JType.DOUBLE) && rt in setOf(JType.LONG, JType.DOUBLE)
            val trueLabel = Label()
            val end = Label()
            when {
                numeric && lt == JType.LONG && rt == JType.LONG -> {
                    expr(e.left); expr(e.right)
                    mv.visitInsn(LCMP)
                    mv.visitJumpInsn(intCompare(op), trueLabel)
                }
                numeric -> {
                    coerce(expr(e.left), JType.DOUBLE, e.pos)
                    coerce(expr(e.right), JType.DOUBLE, e.pos)
                    // DCMPG for < and <=, DCMPL for the rest, so NaN makes every comparison false
                    mv.visitInsn(if (op == LT || op == LT_EQ) DCMPG else DCMPL)
                    mv.visitJumpInsn(intCompare(op), trueLabel)
                }
                lt == JType.BOOL || lt == JType.CHAR -> {
                    expr(e.left); expr(e.right)
                    mv.visitJumpInsn(
                        mapOf(EQ_EQ to IF_ICMPEQ, BANG_EQ to IF_ICMPNE, LT to IF_ICMPLT, LT_EQ to IF_ICMPLE, GT to IF_ICMPGT, GT_EQ to IF_ICMPGE).getValue(op),
                        trueLabel,
                    )
                }
                op == EQ_EQ || op == BANG_EQ -> {
                    coerce(expr(e.left), JType.OBJECT, e.pos)
                    coerce(expr(e.right), JType.OBJECT, e.pos)
                    mv.visitMethodInsn(INVOKESTATIC, RT, "eq", "(Ljava/lang/Object;Ljava/lang/Object;)Z", false)
                    mv.visitJumpInsn(if (op == EQ_EQ) IFNE else IFEQ, trueLabel)
                }
                else -> { // String < String
                    expr(e.left); expr(e.right)
                    mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/String", "compareTo", "(Ljava/lang/String;)I", false)
                    mv.visitJumpInsn(intCompare(op), trueLabel)
                }
            }
            mv.visitInsn(ICONST_0)
            mv.visitJumpInsn(GOTO, end)
            mv.visitLabel(trueLabel)
            mv.visitInsn(ICONST_1)
            mv.visitLabel(end)
            return JType.BOOL
        }

        /** The jump for "the int on the stack, compared with 0, means [op] is true". */
        private fun intCompare(op: TokenType) =
            mapOf(EQ_EQ to IFEQ, BANG_EQ to IFNE, LT to IFLT, LT_EQ to IFLE, GT to IFGT, GT_EQ to IFGE).getValue(op)

        private fun ifExpr(e: IfExpr): JType {
            val t = returnType(typeOf(e), e.pos) // VOID when used as a statement
            val elseLabel = Label()
            val end = Label()
            condition(e.condition, elseLabel)
            blockValue(e.thenBlock, t)
            mv.visitJumpInsn(GOTO, end)
            mv.visitLabel(elseLabel)
            e.elseBlock?.let { blockValue(it, t) }
            mv.visitLabel(end)
            return t
        }

        private fun call(e: Call): JType {
            val usedSig = checker.callSigs[e]
            val isPrint = e.callee is Variable && (e.callee as Variable).name.let { it == "print" || it == "println" }
            if (usedSig != null && usedSig in checker.builtinSigSet && !isPrint) return builtinCall(e, usedSig)
            val callee = e.callee as? Variable ?: notYet("calling methods and function values", "C5", e.pos)
            val name = callee.name
            if (local(name) != null || name in globals) notYet("calling function values", "C3", e.pos)

            val fn = functions[name]
            if (fn == null) {
                if (name == "println" || name == "print") return printCall(e, name)
                notYet("the built-in function '$name'", "C2", e.pos)
            }

            val sig = checker.fnSigs.getValue(fn)
            val paramTypes = sig.params.map { valueType(it.type, fn.pos) }

            // Arguments run in the order they're written, then go to their parameters.
            val slots = arrayOfNulls<Int>(sig.params.size)
            val inOrder = e.named.isNotEmpty()
            for ((i, arg) in e.args.withIndex()) {
                val t = expr(arg)
                coerce(t, paramTypes[i], arg.pos)
                if (inOrder) slots[i] = declare(null, paramTypes[i]).also { store(it, paramTypes[i]) }
            }
            for ((argName, arg) in e.named) {
                val i = sig.params.indexOfFirst { it.name == argName }
                coerce(expr(arg), paramTypes[i], arg.pos)
                slots[i] = declare(null, paramTypes[i]).also { store(it, paramTypes[i]) }
            }
            for (i in sig.params.indices) {
                if (i < e.args.size && !inOrder) continue // already on the stack
                val slot = slots[i]
                if (slot != null) {
                    load(slot, paramTypes[i])
                } else {
                    val default = fn.params[i].default!!
                    coerce(expr(default), paramTypes[i], default.pos)
                }
            }
            val ret = returnType(sig.ret, e.pos)
            mv.visitMethodInsn(INVOKESTATIC, className, name, descriptor(paramTypes, ret), false)
            return ret
        }

        /** A call to a built-in: list.take(2), take(list, 2), sqrt(x), "a".uppercase(), xs?.size() ... */
        private fun builtinCall(e: Call, sig: Sig): JType {
            if (takesFunction(sig)) notYet("'${sig.name}' (it takes a function)", "C3", e.pos)
            val receiverExpr: Expr? = when {
                sig.receiver == null -> null
                e.callee is Get -> (e.callee as Get).obj
                else -> e.args[0]
            }
            val args = if (sig.receiver != null && e.callee !is Get) e.args.drop(1) else e.args
            val safe = (e.callee as? Get)?.safe == true
            val paramTypes = sig.params.map { valueType(it.type, e.pos).let { t -> if (it.vararg) JType.OBJECT else t } }
            val receiverType = sig.receiver?.let { valueType(it, e.pos) }
            val ret = returnType(sig.ret, e.pos)
            val desc = buildString {
                append("(")
                receiverType?.let { append(it.desc) }
                sig.params.forEachIndexed { i, p -> append(if (p.vararg) "[Ljava/lang/Object;" else paramTypes[i].desc) }
                append(")")
                append(ret.desc)
            }

            val isNull = Label()
            val end = Label()
            if (receiverExpr != null) {
                if (safe) {
                    coerce(expr(receiverExpr), JType.OBJECT, e.pos)
                    mv.visitInsn(DUP)
                    mv.visitJumpInsn(IFNULL, isNull)
                    unbox(receiverType!!)
                } else {
                    coerce(expr(receiverExpr), receiverType!!, receiverExpr.pos)
                }
            }
            pushArgs(sig, args, e.named, paramTypes)
            mv.visitMethodInsn(INVOKESTATIC, "zyn/runtime/Std", stdName(sig), desc, false)
            if (!safe) return ret
            coerce(ret, JType.OBJECT, e.pos)
            mv.visitJumpInsn(GOTO, end)
            mv.visitLabel(isNull)
            mv.visitLabel(end)
            return JType.OBJECT
        }

        /** Pushes arguments in parameter order. They run in the order they're written. vararg ones go into an array. */
        private fun pushArgs(sig: Sig, positional: List<Expr>, named: List<Pair<String, Expr>>, paramTypes: List<JType>) {
            val varargIndex = sig.params.indexOfFirst { it.vararg }
            if (varargIndex >= 0) {
                // Only built-ins like listOf have vararg, and they have nothing after it
                positional.take(varargIndex).forEachIndexed { i, a -> coerce(expr(a), paramTypes[i], a.pos) }
                objectArray(positional.drop(varargIndex))
                return
            }
            val inOrder = named.isNotEmpty()
            val slots = arrayOfNulls<Int>(sig.params.size)
            for ((i, arg) in positional.withIndex()) {
                coerce(expr(arg), paramTypes[i], arg.pos)
                if (inOrder) slots[i] = declare(null, paramTypes[i]).also { store(it, paramTypes[i]) }
            }
            for ((argName, arg) in named) {
                val i = sig.params.indexOfFirst { it.name == argName }
                coerce(expr(arg), paramTypes[i], arg.pos)
                slots[i] = declare(null, paramTypes[i]).also { store(it, paramTypes[i]) }
            }
            if (inOrder) for (i in sig.params.indices) slots[i]?.let { load(it, paramTypes[i]) }
        }

        private fun printCall(e: Call, name: String): JType {
            if (e.args.isEmpty()) {
                mv.visitMethodInsn(INVOKESTATIC, RT, "println", "()V", false)
            } else {
                toStr(expr(e.args[0]))
                mv.visitMethodInsn(INVOKESTATIC, RT, name, "(Ljava/lang/String;)V", false)
            }
            return JType.VOID
        }
    }
}
