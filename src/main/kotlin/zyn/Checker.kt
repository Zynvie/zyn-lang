package zyn

import zyn.TokenType.*

/*
 * The type checker. It reads the whole program before it runs and reports type errors.
 *
 * - Types are inferred: `let x = 5` is an Int. Unknowns (like the element type of `mutableListOf()`)
 *   are VarTypes, filled in by later uses.
 * - Null safety: a `String?` can't be used as a `String` until it's checked (`if x != null`, `?.`, `??`).
 * - Generics: `fn first<T>(items: List<T>): T?`, `data Box<T>(value: T)`.
 * - `match` must cover every case.
 *
 * The interpreter still checks at runtime too, as a safety net.
 */

// ---- Function signatures -------------------------------------------------

class SigParam(val name: String, val type: Type, val hasDefault: Boolean, val vararg: Boolean = false)

enum class SigKind { FUNCTION, CONSTRUCTOR, METHOD }

/** The type of something callable: a fn, a constructor or a built-in. Type parameters are ParamTypes. */
class Sig(
    val name: String,
    val typeParams: List<TypeParam>,
    val receiver: Type?,
    val params: List<SigParam>,
    val ret: Type,
    val kind: SigKind,
)

// ---- Declared types --------------------------------------------------------

class DataInfo(val name: String, val typeParams: List<String>) {
    var fields: List<Pair<String, Type>> = emptyList()
    fun type() = SimpleType(name, typeParams.map { ParamType(it) })
}

class EnumInfo(val name: String, val typeParams: List<String>) {
    var variants: List<VariantInfo> = emptyList()
    fun type() = SimpleType(name, typeParams.map { ParamType(it) })
}

/** [fields] is null for a variant without data, like `Red`. */
class VariantInfo(val enum: EnumInfo, val name: String, val fields: List<Pair<String, Type>>?)

// ---- Names in scope ------------------------------------------------------

sealed class Sym

class VarSym(val type: Type, val mutable: Boolean, val declaredType: Boolean) : Sym() {
    var used = false
}

class FnSym(val decl: FnDecl, val declScope: Scope) : Sym() {
    var sig: Sig? = null
    var inferring = false
    var bodyChecked = false
}

class ConstructorSym(val sig: Sig, val data: DataInfo?, val variant: VariantInfo?) : Sym()
class UnitVariantSym(val variant: VariantInfo) : Sym()
class EnumTypeSym(val info: EnumInfo) : Sym()
class AmbiguousSym(val name: String, val owners: List<String>) : Sym()
class BuiltinSym(val sigs: List<Sig>) : Sym()

class Scope(val parent: Scope?) {
    val symbols = mutableMapOf<String, Sym>()
    val types = mutableMapOf<String, Any>() // DataInfo or EnumInfo
    val typeParams = mutableSetOf<String>()
    val pendingFunctions = mutableListOf<FnSym>()

    fun lookup(name: String): Sym? = symbols[name] ?: parent?.lookup(name)
    fun lookupType(name: String): Any? = types[name] ?: parent?.lookupType(name)
    fun isTypeParam(name: String): Boolean = name in typeParams || parent?.isTypeParam(name) == true
}

/** A narrowed type for a name, from a check like `x != null`. */
private data class Fact(val name: String, val type: Type)

private class Facts(val whenTrue: List<Fact>, val whenFalse: List<Fact>)

private class FnContext(val name: String, val returnType: Type)

class Checker {
    private val u = Unifier()
    private var errors = mutableListOf<ZynError>()
    private val builtins = Scope(null)
    private var scope = Scope(builtins)
    private val fnStack = ArrayDeque<FnContext>()
    private val methods = mutableMapOf<String, MutableList<Sig>>()

    /** If-expressions whose then-branch never finishes (return, break, ...), for narrowing after them. */
    private val divergingThen = HashSet<IfExpr>()

    /** Checks a program. Returns the errors found, sorted by position. */
    fun check(program: List<Stmt>): List<ZynError> {
        loadBuiltins()
        checkStatements(program, expected = null, used = false)
        return errors
            .distinctBy { Triple(it.pos, it.message, it.kind) }
            .sortedWith(compareBy({ it.pos?.line ?: 0 }, { it.pos?.col ?: 0 }))
    }

    private fun error(message: String, pos: Pos) {
        errors += ZynError("Type error", message, pos)
    }

    /** Runs [block] without reporting its errors. Returns true (and keeps its inferences) if it had none. */
    private fun attempt(block: () -> Unit): Boolean {
        val saved = errors
        errors = mutableListOf()
        val mark = u.mark()
        block()
        val ok = errors.isEmpty()
        errors = saved
        if (!ok) u.undo(mark)
        return ok
    }

    private inline fun <T> inScope(newScope: Scope = Scope(scope), block: () -> T): T {
        val saved = scope
        scope = newScope
        try {
            return block()
        } finally {
            scope = saved
        }
    }

    // ---- Built-ins ---------------------------------------------------------

    private fun loadBuiltins() {
        val decls = Parser(Lexer(STDLIB_SIGNATURES).tokenize(), signatures = true).parseSignatures()
        val functions = mutableMapOf<String, MutableList<Sig>>()
        inScope(builtins) {
            for (decl in decls) {
                val sig = signatureOf(decl, allowBounds = true)
                if (decl.receiver != null) methods.getOrPut(decl.name) { mutableListOf() } += sig
                else functions.getOrPut(decl.name) { mutableListOf() } += sig
            }
        }
        // Methods can also be called as plain functions: filter(list) { ... }, list |> filter { ... }
        for ((name, sigs) in methods) functions.getOrPut(name) { mutableListOf() } += sigs
        for ((name, sigs) in functions) builtins.symbols[name] = BuiltinSym(sigs)
        for ((name, type) in STDLIB_CONSTANTS) builtins.symbols[name] = VarSym(type, mutable = false, declaredType = true)
    }

    private fun signatureOf(decl: FnDecl, allowBounds: Boolean = false): Sig {
        return withTypeParams(decl.typeParams.map { it.name }) {
            val params = decl.params.map {
                SigParam(it.name, resolveType(it.type!!, allowBounds), it.default != null, it.vararg)
            }
            val ret = decl.returnType?.let { resolveType(it, allowBounds) } ?: Types.UNIT
            val receiver = decl.receiver?.let { resolveType(it, allowBounds) }
            Sig(decl.name, decl.typeParams, receiver, params, ret, if (receiver != null) SigKind.METHOD else SigKind.FUNCTION)
        }
    }

    private inline fun <T> withTypeParams(names: List<String>, block: () -> T): T {
        if (names.isEmpty()) return block()
        val s = Scope(scope)
        s.typeParams += names
        return inScope(s, block)
    }

    // ---- Type annotations ----------------------------------------------------

    private val builtinTypes = setOf("Int", "Float", "Bool", "String", "Char", "Unit", "Range", "Any", "Nothing")
    private val genericBuiltins = mapOf("List" to 1, "MutableList" to 1, "Map" to 2, "MutableMap" to 2)

    private fun resolveType(ref: TypeRef, allowBounds: Boolean = false): Type = when (ref) {
        is FunctionType -> FnType(ref.params.map { resolveType(it, allowBounds) }, resolveType(ref.returns, allowBounds))
        is NamedType -> {
            val base = resolveNamed(ref, allowBounds)
            if (ref.nullable) nullable(base) else base
        }
    }

    private fun resolveNamed(ref: NamedType, allowBounds: Boolean): Type {
        val name = ref.name
        val args = ref.args.map { resolveType(it, allowBounds) }
        fun expectArgs(count: Int, example: String): Type {
            if (args.size == count) return SimpleType(name, args)
            if (args.isEmpty()) error("'$name' needs type arguments, like $example", ref.pos)
            else error("'$name' takes $count type argument${if (count == 1) "" else "s"}, but got ${args.size}", ref.pos)
            return ErrorType
        }
        return when {
            name in builtinTypes -> {
                if (args.isNotEmpty()) error("'$name' doesn't take type arguments", ref.pos)
                SimpleType(name)
            }
            name in genericBuiltins -> {
                val n = genericBuiltins.getValue(name)
                expectArgs(n, if (n == 1) "$name<Int>" else "$name<String, Int>")
            }
            allowBounds && name == "Iterable" -> SimpleType(name, args)
            scope.isTypeParam(name) -> {
                if (args.isNotEmpty()) error("The type parameter '$name' doesn't take type arguments", ref.pos)
                ParamType(name)
            }
            else -> when (val info = scope.lookupType(name)) {
                is DataInfo -> if (info.typeParams.isEmpty()) noArgs(name, args, ref) else
                    expectArgs(info.typeParams.size, "$name<${info.typeParams.joinToString(", ") { "Int" }}>")
                is EnumInfo -> if (info.typeParams.isEmpty()) noArgs(name, args, ref) else
                    expectArgs(info.typeParams.size, "$name<${info.typeParams.joinToString(", ") { "Int" }}>")
                else -> {
                    error("Unknown type '$name'", ref.pos)
                    ErrorType
                }
            }
        }
    }

    private fun noArgs(name: String, args: List<Type>, ref: NamedType): Type {
        if (args.isNotEmpty()) error("'$name' doesn't take type arguments", ref.pos)
        return SimpleType(name)
    }

    // ---- Statements --------------------------------------------------------

    /**
     * Checks statements in the current scope. Returns the type of the last expression if [used],
     * Nothing if the statements never finish (return, break, ...), and Unit otherwise.
     */
    private fun checkStatements(statements: List<Stmt>, expected: Type?, used: Boolean): Type {
        val base = scope
        hoist(statements)
        var result: Type = Types.UNIT
        var diverges = false
        try {
            for ((i, stmt) in statements.withIndex()) {
                val last = i == statements.lastIndex
                if (stmt is ExprStmt && last && used) {
                    result = checkExpr(stmt.expr, expected)
                    if (norm(result) == Types.NOTHING) diverges = true
                } else if (checkStatement(stmt)) {
                    diverges = true
                }

                // `if x == null { return }` means x isn't null below
                val expr = (stmt as? ExprStmt)?.expr
                if (expr is IfExpr && expr.elseBlock == null && expr in divergingThen) {
                    val facts = facts(expr.condition).whenFalse
                    if (facts.isNotEmpty()) {
                        scope = Scope(scope)
                        for (f in facts) scope.symbols[f.name] = VarSym(f.type, mutable = false, declaredType = false)
                    }
                }
            }
            // Function bodies are checked last, so they can use everything declared around them.
            for (fn in base.pendingFunctions) checkFunctionBody(fn)
        } finally {
            scope = base
        }
        return when {
            diverges -> Types.NOTHING
            used && statements.lastOrNull() is ExprStmt -> result
            else -> Types.UNIT
        }
    }

    private fun checkBlock(block: Block, expected: Type?, used: Boolean, newScope: Scope = Scope(scope)): Type =
        inScope(newScope) { checkStatements(block.statements, expected, used) }

    /** Defines the types and functions declared in a block, so they can be used before their line. */
    private fun hoist(statements: List<Stmt>) {
        val dataDecls = statements.filterIsInstance<DataDecl>()
        val enumDecls = statements.filterIsInstance<EnumDecl>()
        val infos = mutableListOf<Pair<Stmt, Any>>()

        for (d in dataDecls) registerType(d.name, d.pos, DataInfo(d.name, d.typeParams.map { it.name }))?.let { infos += d to it }
        for (e in enumDecls) registerType(e.name, e.pos, EnumInfo(e.name, e.typeParams.map { it.name }))?.let { infos += e to it }

        for ((decl, info) in infos) {
            when (decl) {
                is DataDecl -> defineData(decl, info as DataInfo)
                is EnumDecl -> defineEnum(decl, info as EnumInfo)
                else -> {}
            }
        }

        for (stmt in statements.filterIsInstance<FnDecl>()) {
            if (scope.symbols.containsKey(stmt.name)) {
                error("'${stmt.name}' is already defined", stmt.pos)
                continue
            }
            val sym = FnSym(stmt, scope)
            scope.symbols[stmt.name] = sym
            scope.pendingFunctions += sym
        }
    }

    private fun registerType(name: String, pos: Pos, info: Any): Any? {
        if (name in builtinTypes || name in genericBuiltins) {
            error("'$name' is a built-in type name", pos)
            return null
        }
        if (scope.types.containsKey(name)) {
            error("The type '$name' is already defined", pos)
            return null
        }
        scope.types[name] = info
        return info
    }

    private fun fieldsOf(params: List<Param>): List<Pair<String, Type>> = params.map { it.name to resolveType(it.type!!) }

    private fun defineData(decl: DataDecl, info: DataInfo) {
        val outer = scope
        withTypeParams(info.typeParams) {
            info.fields = fieldsOf(decl.fields)
            val sig = Sig(
                decl.name, decl.typeParams, null,
                decl.fields.zip(info.fields).map { (p, f) -> SigParam(f.first, f.second, p.default != null) },
                info.type(), SigKind.CONSTRUCTOR,
            )
            defineSymbol(outer, decl.name, ConstructorSym(sig, info, null), decl.pos)
            checkDefaults(decl.fields, info.fields)
        }
    }

    private fun defineEnum(decl: EnumDecl, info: EnumInfo) {
        val outer = scope
        withTypeParams(info.typeParams) {
            info.variants = decl.variants.map { VariantInfo(info, it.name, it.fields?.let(::fieldsOf)) }
            defineSymbol(outer, decl.name, EnumTypeSym(info), decl.pos)
            for ((v, vDecl) in info.variants.zip(decl.variants)) {
                val sym = variantSym(v, vDecl.fields ?: emptyList(), decl)
                val existing = outer.symbols[v.name]
                outer.symbols[v.name] = when (existing) {
                    null -> sym
                    is AmbiguousSym -> AmbiguousSym(v.name, existing.owners + info.name)
                    is UnitVariantSym -> AmbiguousSym(v.name, listOf(existing.variant.enum.name, info.name))
                    is ConstructorSym -> if (existing.variant != null) AmbiguousSym(v.name, listOf(existing.variant.enum.name, info.name)) else {
                        error("The variant '${v.name}' clashes with something else named '${v.name}'", vDecl.pos)
                        existing
                    }
                    else -> {
                        error("The variant '${v.name}' clashes with something else named '${v.name}'", vDecl.pos)
                        existing
                    }
                }
                vDecl.fields?.let { checkDefaults(it, v.fields!!) }
            }
        }
    }

    private fun variantSym(v: VariantInfo, params: List<Param>, decl: EnumDecl): Sym {
        if (v.fields == null) return UnitVariantSym(v)
        val sig = Sig(
            v.name, decl.typeParams, null,
            params.zip(v.fields).map { (p, f) -> SigParam(f.first, f.second, p.default != null) },
            v.enum.type(), SigKind.CONSTRUCTOR,
        )
        return ConstructorSym(sig, null, v)
    }

    private fun checkDefaults(params: List<Param>, fields: List<Pair<String, Type>>) {
        for ((p, f) in params.zip(fields)) {
            val default = p.default ?: continue
            val t = checkExpr(default, f.second)
            if (!u.assignable(t, f.second)) error("The default for '${p.name}' must be ${f.second}, but got ${show(t)}", default.pos)
        }
    }

    private fun defineSymbol(target: Scope, name: String, sym: Sym, pos: Pos) {
        if (target.symbols.containsKey(name)) {
            error("'$name' is already defined", pos)
            return
        }
        target.symbols[name] = sym
    }

    /** Checks one statement. Returns true if it never finishes normally (return, break, continue, ...). */
    private fun checkStatement(stmt: Stmt): Boolean {
        when (stmt) {
            is ExprStmt -> return norm(checkExpr(stmt.expr, null, used = false)) == Types.NOTHING
            is LetStmt -> checkLet(stmt)
            is AssignStmt -> checkAssign(stmt)
            is FnDecl, is DataDecl, is EnumDecl -> {} // handled by hoist
            is ReturnStmt -> {
                checkReturn(stmt)
                return true
            }
            is BreakStmt, is ContinueStmt -> return true
            is WhileStmt -> {
                val cond = checkExpr(stmt.condition, Types.BOOL)
                requireBool(cond, "The condition of 'while'", stmt.condition.pos)
                checkBlock(stmt.body, null, used = false, newScope = narrowedScope(facts(stmt.condition).whenTrue))
            }
            is ForStmt -> checkFor(stmt)
        }
        return false
    }

    private fun checkLet(stmt: LetStmt) {
        val declared = stmt.type?.let { resolveType(it) }
        val t = checkExpr(stmt.value, declared)
        val type = if (declared != null) {
            if (!u.assignable(t, declared)) {
                error("Expected a value of type ${show(declared)}, but got ${showValue(t)}", stmt.value.pos)
            }
            declared
        } else {
            if (norm(t) == Types.NULL) {
                error("Can't tell the type from null alone. Write it like: ${if (stmt.mutable) "var" else "let"} ${stmt.name}: String? = null", stmt.pos)
                ErrorType
            } else {
                if (norm(t) == Types.NOTHING) Types.NOTHING else t
            }
        }
        if (scope.symbols.containsKey(stmt.name)) {
            error("'${stmt.name}' is already defined", stmt.pos)
            return
        }
        scope.symbols[stmt.name] = VarSym(type, stmt.mutable, declared != null)
    }

    private fun showValue(t: Type) = if (norm(t) == Types.NULL) "null" else show(t)

    private fun checkAssign(stmt: AssignStmt) {
        when (val target = stmt.target) {
            is Variable -> {
                when (val sym = scope.lookup(target.name)) {
                    null -> {
                        error("Unknown variable '${target.name}'", target.pos)
                        checkExpr(stmt.value)
                    }
                    is VarSym -> {
                        if (!sym.mutable) {
                            error("Cannot change '${target.name}' because it was declared with 'let'. Use 'var' if it needs to change", stmt.pos)
                        }
                        val newType = assignedType(stmt, sym.type)
                        if (!u.assignable(newType, sym.type)) {
                            val message = if (sym.declaredType) {
                                "'${target.name}' has type ${show(sym.type)}, so it can't hold ${showValue(newType)}"
                            } else {
                                "'${target.name}' is ${show(sym.type)}, so it can't hold ${showValue(newType)}"
                            }
                            error(message, stmt.value.pos)
                        }
                    }
                    else -> {
                        error("Only variables can be assigned to, and '${target.name}' isn't one", target.pos)
                        checkExpr(stmt.value)
                    }
                }
            }
            is Index -> {
                val objType = nonNullForAccess(checkExpr(target.obj), "[ ]", target.pos)
                val o = norm(objType)
                val elementType: Type = when {
                    o is ErrorType -> ErrorType
                    o is SimpleType && o.name == "MutableList" -> {
                        requireType(checkExpr(target.index, Types.INT), Types.INT, "List index", target.index.pos)
                        o.args[0]
                    }
                    o is SimpleType && o.name == "MutableMap" -> {
                        val k = checkExpr(target.index, o.args[0])
                        if (!u.assignable(k, o.args[0])) error("Map key must be ${show(o.args[0])}, but got ${show(k)}", target.index.pos)
                        o.args[1]
                    }
                    o is SimpleType && (o.name == "List" || o.name == "Map") -> {
                        val make = if (o.name == "List") "mutableListOf() or call .toMutableList()" else "mutableMapOf() or call .toMutableMap()"
                        error("This ${o.name} is read-only. Create it with $make", target.pos)
                        checkExpr(target.index)
                        ErrorType
                    }
                    else -> {
                        error("Cannot assign to an index of a ${show(o)}", target.pos)
                        ErrorType
                    }
                }
                val newType = assignedType(stmt, elementType)
                if (!u.assignable(newType, elementType)) {
                    error("This holds ${show(elementType)}, so it can't hold ${showValue(newType)}", stmt.value.pos)
                }
            }
            else -> checkExpr(stmt.value)
        }
    }

    /** The type a variable gets from `=`, `+=`, ... */
    private fun assignedType(stmt: AssignStmt, current: Type): Type {
        val value = checkExpr(stmt.value, if (stmt.op.type == EQ) current else null)
        val op = when (stmt.op.type) {
            EQ -> return value
            PLUS_EQ -> PLUS
            MINUS_EQ -> MINUS
            STAR_EQ -> STAR
            SLASH_EQ -> SLASH
            else -> PERCENT
        }
        return arithmeticType(op, current, value, stmt.op.pos)
    }

    private fun checkReturn(stmt: ReturnStmt) {
        val ctx = fnStack.lastOrNull() ?: return
        val expected = ctx.returnType
        val isUnit = norm(expected) == Types.UNIT
        if (stmt.value == null) {
            if (!isUnit && norm(expected) !is ErrorType) error("'${ctx.name}' must return ${show(expected)}, so 'return' needs a value", stmt.pos)
            return
        }
        val t = checkExpr(stmt.value, if (isUnit) null else expected)
        if (isUnit && norm(t) != Types.UNIT) {
            error("'${ctx.name}' has no return type, so it can't return a value. Add one: fn ${ctx.name}(...): ${show(t)}", stmt.value.pos)
        } else if (!u.assignable(t, expected)) {
            error("'${ctx.name}' must return ${show(expected)}, but got ${showValue(t)}", stmt.value.pos)
        }
    }

    private fun checkFor(stmt: ForStmt) {
        val t = norm(checkExpr(stmt.iterable))
        val two = stmt.names.size == 2
        val types: List<Type> = when {
            t is ErrorType -> stmt.names.map { ErrorType }
            t is SimpleType && (t.name == "Map" || t.name == "MutableMap") -> {
                if (!two) error("Loop over a Map with two names: for key, value in ...", stmt.pos)
                t.args
            }
            t is SimpleType && (t.name == "List" || t.name == "MutableList") -> if (two) listOf(Types.INT, t.args[0]) else listOf(t.args[0])
            t == Types.RANGE -> if (two) listOf(Types.INT, Types.INT) else listOf(Types.INT)
            t == Types.STRING -> if (two) listOf(Types.INT, Types.CHAR) else listOf(Types.CHAR)
            t is VarType -> {
                error("Can't work out what this is, so it can't be looped over. Add a type annotation", stmt.iterable.pos)
                stmt.names.map { ErrorType }
            }
            else -> {
                error("Cannot loop over a ${show(t)}", stmt.iterable.pos)
                stmt.names.map { ErrorType }
            }
        }
        val loopScope = Scope(scope)
        stmt.names.zip(types).forEach { (n, type) -> loopScope.symbols[n] = VarSym(type, mutable = false, declaredType = false) }
        checkBlock(stmt.body, null, used = false, newScope = loopScope)
    }

    // ---- Functions -----------------------------------------------------------

    private fun sigOf(sym: FnSym): Sig {
        sym.sig?.let { return it }
        val decl = sym.decl
        return inScope(sym.declScope) {
            withTypeParams(decl.typeParams.map { it.name }) {
                val params = decl.params.map { SigParam(it.name, resolveType(it.type!!), it.default != null) }
                val ret: Type = when {
                    decl.returnType != null -> resolveType(decl.returnType)
                    !decl.expressionBody -> Types.UNIT
                    sym.inferring -> {
                        error("'${decl.name}' calls itself, so it needs a return type, like: fn ${decl.name}(...): Int", decl.pos)
                        ErrorType
                    }
                    else -> {
                        // Infer the return type from the body: fn double(x: Int) = x * 2
                        sym.inferring = true
                        val partial = Sig(decl.name, decl.typeParams, null, params, ErrorType, SigKind.FUNCTION)
                        sym.sig = partial
                        val t = checkFunctionBodyWith(sym, partial, inferred = true)
                        sym.inferring = false
                        sym.sig = null
                        t
                    }
                }
                val sig = Sig(decl.name, decl.typeParams, null, params, ret, SigKind.FUNCTION)
                sym.sig = sig
                sig
            }
        }
    }

    private fun checkFunctionBody(sym: FnSym) {
        if (sym.bodyChecked) return
        val sig = sigOf(sym)
        if (sym.bodyChecked) return // inferring the return type checked it
        checkFunctionBodyWith(sym, sig, inferred = false)
    }

    private fun checkFunctionBodyWith(sym: FnSym, sig: Sig, inferred: Boolean): Type {
        sym.bodyChecked = true
        val decl = sym.decl
        val bodyScope = Scope(sym.declScope)
        bodyScope.typeParams += decl.typeParams.map { it.name }
        return inScope(bodyScope) {
            for ((p, sp) in decl.params.zip(sig.params)) {
                p.default?.let { d ->
                    val t = checkExpr(d, sp.type)
                    if (!u.assignable(t, sp.type)) error("The default for '${p.name}' must be ${show(sp.type)}, but got ${show(t)}", d.pos)
                }
                scope.symbols[p.name] = VarSym(sp.type, mutable = false, declaredType = true)
            }
            fnStack.addLast(FnContext(decl.name, if (inferred) ErrorType else sig.ret))
            try {
                if (decl.expressionBody) {
                    val expr = (decl.body.statements.single() as ExprStmt).expr
                    val t = checkExpr(expr, if (inferred) null else sig.ret)
                    if (!inferred && !u.assignable(t, sig.ret)) {
                        error("'${decl.name}' must return ${show(sig.ret)}, but got ${showValue(t)}", expr.pos)
                    }
                    t
                } else {
                    val t = checkStatements(decl.body.statements, null, used = false)
                    val ret = norm(sig.ret)
                    if (ret != Types.UNIT && ret !is ErrorType && norm(t) != Types.NOTHING) {
                        error("'${decl.name}' can reach its end without returning a ${show(ret)}", decl.body.pos)
                    }
                    Types.UNIT
                }
            } finally {
                fnStack.removeLast()
            }
        }
    }

    // ---- Expressions ---------------------------------------------------------

    /**
     * Returns the type of [expr]. [expected] is the type the surrounding code wants, which helps
     * inference (lambda parameters, empty lists). [used] is false when the value is thrown away,
     * so `if`/`match` branches may have different types.
     */
    private fun checkExpr(expr: Expr, expected: Type? = null, used: Boolean = true): Type = when (expr) {
        is IntLit -> Types.INT
        is FloatLit -> Types.FLOAT
        is StringLit -> Types.STRING
        is CharLit -> Types.CHAR
        is BoolLit -> Types.BOOL
        is NullLit -> Types.NULL
        is Variable -> variableType(expr)
        is StringTemplate -> {
            expr.parts.forEach { if (it is Expr) checkExpr(it) }
            Types.STRING
        }
        is Unary -> unaryType(expr)
        is Binary -> binaryType(expr, expected)
        is RangeExpr -> {
            val a = checkExpr(expr.start, Types.INT)
            val b = checkExpr(expr.end, Types.INT)
            if (!u.assignable(a, Types.INT) || !u.assignable(b, Types.INT)) {
                error("Ranges need Int values, but got ${show(a)} and ${show(b)}", expr.pos)
            }
            Types.RANGE
        }
        is IfExpr -> ifType(expr, expected, used)
        is MatchExpr -> matchType(expr, expected, used)
        is ListLit -> listType(expr, expected)
        is MapLit -> mapType(expr, expected)
        is Index -> indexType(expr)
        is Get -> getType(expr)
        is Call -> callType(expr, expected)
        is Lambda -> lambdaType(expr, expected)
        is IsExpr -> {
            checkExpr(expr.value)
            resolveIsTarget(expr.target)
            Types.BOOL
        }
    }

    private fun variableType(expr: Variable): Type = when (val sym = scope.lookup(expr.name)) {
        null -> {
            error("Unknown variable '${expr.name}'", expr.pos)
            ErrorType
        }
        is VarSym -> {
            sym.used = true
            sym.type
        }
        is FnSym -> instantiateAsValue(sigOf(sym))
        is ConstructorSym -> instantiateAsValue(sym.sig)
        is UnitVariantSym -> variantValueType(sym.variant)
        is EnumTypeSym -> {
            error("'${expr.name}' is an enum type. Use one of its variants, like ${expr.name}.${sym.info.variants.first().name}", expr.pos)
            ErrorType
        }
        is AmbiguousSym -> ambiguous(sym, expr.pos)
        is BuiltinSym -> {
            val sig = sym.sigs.first()
            if (sym.sigs.size == 1 && sig.receiver == null) instantiateAsValue(sig) else {
                error("'${expr.name}' can only be called, not used as a value. Wrap it in a lambda: { ${expr.name}(it) }", expr.pos)
                ErrorType
            }
        }
    }

    private fun ambiguous(sym: AmbiguousSym, pos: Pos): Type {
        val options = sym.owners.joinToString(" or ") { "$it.${sym.name}" }
        error("'${sym.name}' is a variant of ${sym.owners.joinToString(" and ")}. Write $options", pos)
        return ErrorType
    }

    /** The type of a fieldless variant like `None`: unused type parameters become Nothing, so it fits any Option<T>. */
    private fun variantValueType(v: VariantInfo): Type = SimpleType(v.enum.name, v.enum.typeParams.map { Types.NOTHING })

    private fun instantiateAsValue(sig: Sig): Type {
        val map = sig.typeParams.associate { it.name to (u.fresh() as Type) }
        return FnType(sig.params.map { substitute(it.type, map) }, substitute(sig.ret, map))
    }

    private fun requireBool(t: Type, what: String, pos: Pos) {
        if (!u.assignable(t, Types.BOOL)) error("$what must be a Bool, but got ${show(t)}", pos)
    }

    private fun requireType(t: Type, expected: Type, what: String, pos: Pos) {
        if (!u.assignable(t, expected)) error("$what must be ${show(expected)}, but got ${show(t)}", pos)
    }

    private fun unaryType(expr: Unary): Type {
        val t = checkExpr(expr.operand)
        val n = norm(t)
        return when (expr.op.type) {
            MINUS -> when {
                n is ErrorType -> ErrorType
                n is VarType -> { u.assignable(n, Types.INT); Types.INT }
                n == Types.INT || n == Types.FLOAT -> n
                else -> { error("Cannot negate a ${show(n)}", expr.pos); ErrorType }
            }
            else -> {
                if (!u.assignable(t, Types.BOOL)) error("'!' needs a Bool, but got ${show(t)}", expr.pos)
                Types.BOOL
            }
        }
    }

    private fun isNumber(t: Type) = norm(t).let { it == Types.INT || it == Types.FLOAT }

    /** If one side is still unknown and the other is a plain type, assume they're the same: `{ it + 1 }`. */
    private fun guessFrom(a: Type, b: Type) {
        val na = norm(a)
        val nb = norm(b)
        if (na is VarType && nb !is VarType && nb !is ErrorType) u.assignable(na, nb)
        else if (nb is VarType && na !is VarType && na !is ErrorType) u.assignable(nb, na)
    }

    private fun arithmeticType(op: TokenType, left: Type, right: Type, pos: Pos): Type {
        guessFrom(left, right)
        val a = norm(left)
        val b = norm(right)
        if (a is ErrorType || b is ErrorType) return ErrorType
        val symbol = mapOf(PLUS to "+", MINUS to "-", STAR to "*", SLASH to "/", PERCENT to "%")[op]
        if (a is VarType || b is VarType) {
            error("Can't work out the types for '$symbol'. Add type annotations, like { a: Int, b: Int -> a + b }", pos)
            return ErrorType
        }
        if (op == PLUS && a == Types.STRING) return Types.STRING
        if (op == PLUS && a is SimpleType && b is SimpleType && a.name in setOf("List", "MutableList") && b.name in setOf("List", "MutableList")) {
            val joined = join(listOf(Types.list(a.args[0]), Types.list(b.args[0])))
            if (joined != null) return joined
        }
        if (a == Types.INT && b == Types.INT) return Types.INT
        if (isNumber(a) && isNumber(b)) return Types.FLOAT
        error("Cannot use '$symbol' on ${show(a)} and ${show(b)}", pos)
        return ErrorType
    }

    private fun binaryType(expr: Binary, expected: Type?): Type {
        val op = expr.op.type
        when (op) {
            AND_AND, OR_OR -> {
                val left = checkExpr(expr.left, Types.BOOL)
                val leftFacts = facts(expr.left)
                val right = inScope(narrowedScope(if (op == AND_AND) leftFacts.whenTrue else leftFacts.whenFalse)) {
                    checkExpr(expr.right, Types.BOOL)
                }
                for (t in listOf(left, right)) {
                    if (!u.assignable(t, Types.BOOL)) error("'${expr.op.text}' needs Bool values, but got ${show(t)}", expr.pos)
                }
                return Types.BOOL
            }
            QUESTION_QUESTION -> {
                val left = checkExpr(expr.left, expected?.let { nullable(it) })
                val right = checkExpr(expr.right, expected ?: nonNull(left))
                val l = nonNull(left)
                guessFrom(l, right)
                return join(listOf(l, right)) ?: run {
                    error("The two sides of '??' have different types: ${show(l)} and ${show(right)}", expr.pos)
                    ErrorType
                }
            }
            else -> {}
        }

        val left = checkExpr(expr.left)
        val right = checkExpr(expr.right)
        return when (op) {
            PLUS, MINUS, STAR, SLASH, PERCENT -> arithmeticType(op, left, right, expr.pos)
            EQ_EQ, BANG_EQ -> {
                guessFrom(left, right)
                val comparable = (isNumber(left) && isNumber(right)) ||
                    u.assignable(left, right) || u.assignable(right, left) ||
                    u.assignable(nonNull(left), nonNull(right)) || u.assignable(nonNull(right), nonNull(left))
                if (!comparable) {
                    error("Comparing ${showValue(left)} and ${showValue(right)} with '${expr.op.text}' is always ${op == BANG_EQ}", expr.pos)
                }
                Types.BOOL
            }
            else -> { // < <= > >=
                guessFrom(left, right)
                val a = norm(left)
                val b = norm(right)
                val ok = a is ErrorType || b is ErrorType || (isNumber(a) && isNumber(b)) ||
                    (a == b && a in setOf(Types.STRING, Types.CHAR, Types.BOOL))
                if (!ok) error("Cannot compare ${show(a)} and ${show(b)} with '${expr.op.text}'", expr.op.pos)
                Types.BOOL
            }
        }
    }

    /** The common type of several branches, or null if they don't fit together. Nothing (from return/break) is ignored. */
    private fun join(types: List<Type>): Type? {
        val real = types.filter { norm(it) != Types.NOTHING }
        if (real.isEmpty()) return Types.NOTHING
        var result = real.first()
        for (t in real.drop(1)) {
            result = join2(result, t) ?: return null
        }
        return result
    }

    private fun join2(a: Type, b: Type): Type? {
        if (u.assignable(b, a)) return a
        if (u.assignable(a, b)) return b
        val na = norm(a)
        val nb = norm(b)
        if (na is NullableType || nb is NullableType) {
            val inner = join2(nonNull(na), nonNull(nb)) ?: return null
            return nullable(inner)
        }
        return null
    }

    // ---- if and smart casts ------------------------------------------------

    /** What we learn from a condition being true or false, e.g. `x != null` means x isn't null. */
    private fun facts(cond: Expr): Facts {
        fun nonNullFact(e: Expr): List<Fact> {
            if (e !is Variable) return emptyList()
            val sym = scope.lookup(e.name) as? VarSym ?: return emptyList()
            if (sym.mutable || !isNullable(sym.type)) return emptyList()
            return listOf(Fact(e.name, nonNull(sym.type)))
        }
        return when {
            cond is Binary && (cond.op.type == BANG_EQ || cond.op.type == EQ_EQ) &&
                (cond.right is NullLit || cond.left is NullLit) -> {
                val other = if (cond.right is NullLit) cond.left else cond.right
                val f = nonNullFact(other)
                if (cond.op.type == BANG_EQ) Facts(f, emptyList()) else Facts(emptyList(), f)
            }
            cond is Binary && cond.op.type == AND_AND -> {
                val a = facts(cond.left)
                val b = inScope(narrowedScope(a.whenTrue)) { facts(cond.right) }
                Facts(a.whenTrue + b.whenTrue, emptyList())
            }
            cond is Binary && cond.op.type == OR_OR -> {
                val a = facts(cond.left)
                val b = inScope(narrowedScope(a.whenFalse)) { facts(cond.right) }
                Facts(emptyList(), a.whenFalse + b.whenFalse)
            }
            cond is Unary && cond.op.type == BANG -> facts(cond.operand).let { Facts(it.whenFalse, it.whenTrue) }
            cond is IsExpr && cond.value is Variable -> {
                val sym = scope.lookup(cond.value.name) as? VarSym
                val target = isTargetType(cond.target)
                if (sym == null || sym.mutable || target == null) Facts(emptyList(), emptyList())
                else Facts(listOf(Fact(cond.value.name, target)), emptyList())
            }
            else -> Facts(emptyList(), emptyList())
        }
    }

    private fun narrowedScope(facts: List<Fact>): Scope {
        val s = Scope(scope)
        for (f in facts) s.symbols[f.name] = VarSym(f.type, mutable = false, declaredType = false)
        return s
    }

    private fun ifType(expr: IfExpr, expected: Type?, used: Boolean): Type {
        val cond = checkExpr(expr.condition, Types.BOOL)
        requireBool(cond, "The condition of 'if'", expr.condition.pos)
        val f = facts(expr.condition)
        val valueWanted = used && expr.elseBlock != null
        val thenType = checkBlock(expr.thenBlock, expected, valueWanted, narrowedScope(f.whenTrue))
        if (norm(thenType) == Types.NOTHING) divergingThen += expr
        val elseType = expr.elseBlock?.let { checkBlock(it, expected, valueWanted, narrowedScope(f.whenFalse)) }

        if (elseType == null) return Types.UNIT
        if (norm(thenType) == Types.NOTHING && norm(elseType) == Types.NOTHING) return Types.NOTHING
        if (!used) return Types.UNIT
        return join(listOf(thenType, elseType)) ?: run {
            error("The branches of 'if' have different types: ${show(thenType)} and ${show(elseType)}", expr.pos)
            ErrorType
        }
    }

    // ---- Collections --------------------------------------------------------

    private fun elementExpected(expected: Type?, vararg names: String): List<Type>? {
        val e = expected?.let { nonNull(it) } as? SimpleType ?: return null
        return if (e.name in names) e.args else null
    }

    private fun listType(expr: ListLit, expected: Type?): Type {
        val elemExpected = elementExpected(expected, "List", "MutableList")?.get(0)
        if (expr.items.isEmpty()) return Types.list(elemExpected ?: u.fresh())
        val types = expr.items.map { checkExpr(it, elemExpected) }
        val elem = join(types) ?: run {
            error("List items have different types: ${types.map { show(it) }.distinct().joinToString(" and ")}", expr.pos)
            ErrorType
        }
        return Types.list(elem)
    }

    private fun mapType(expr: MapLit, expected: Type?): Type {
        val args = elementExpected(expected, "Map", "MutableMap")
        if (expr.entries.isEmpty()) return Types.map(args?.get(0) ?: u.fresh(), args?.get(1) ?: u.fresh())
        val keys = expr.entries.map { checkExpr(it.first, args?.get(0)) }
        val values = expr.entries.map { checkExpr(it.second, args?.get(1)) }
        val k = join(keys) ?: run { error("Map keys have different types", expr.pos); ErrorType }
        val v = join(values) ?: run { error("Map values have different types", expr.pos); ErrorType }
        return Types.map(k, v)
    }

    private fun nonNullForAccess(t: Type, what: String, pos: Pos): Type {
        val n = norm(t)
        if (n is NullableType) {
            error("Cannot use $what on a ${show(n)}, which might be null. Check it with 'if x != null' first, or use '??' for a default", pos)
            return ErrorType
        }
        return n
    }

    private fun indexType(expr: Index): Type {
        val o = norm(nonNullForAccess(checkExpr(expr.obj), "[ ]", expr.pos))
        return when {
            o is ErrorType -> { checkExpr(expr.index); ErrorType }
            o is SimpleType && (o.name == "List" || o.name == "MutableList") -> {
                requireType(checkExpr(expr.index, Types.INT), Types.INT, "List index", expr.index.pos)
                o.args[0]
            }
            o == Types.STRING -> {
                requireType(checkExpr(expr.index, Types.INT), Types.INT, "String index", expr.index.pos)
                Types.CHAR
            }
            o is SimpleType && (o.name == "Map" || o.name == "MutableMap") -> {
                val k = checkExpr(expr.index, o.args[0])
                if (!u.assignable(k, o.args[0])) error("Map key must be ${show(o.args[0])}, but got ${show(k)}", expr.index.pos)
                nullable(o.args[1]) // a missing key gives null
            }
            o is VarType -> {
                error("Can't work out what this is, so it can't be indexed. Add a type annotation", expr.pos)
                ErrorType
            }
            else -> {
                error("Cannot use [ ] on a ${show(o)}", expr.pos)
                checkExpr(expr.index)
                ErrorType
            }
        }
    }

    // ---- Members -------------------------------------------------------------

    /** `x.name`, or `x?.name`. The receiver of a safe call may be null; the result then is too. */
    private fun receiverType(objType: Type, name: String, safe: Boolean, pos: Pos): Type? {
        val n = norm(objType)
        if (n is ErrorType) return null
        if (n is NullableType) {
            if (!safe) {
                error("Cannot use '.$name' on a ${show(n)}, which might be null. Use '?.$name' to get null instead, or '??' for a default", pos)
                return null
            }
            return nonNull(n)
        }
        if (n is VarType) {
            error("Can't work out the type here, so '.$name' can't be checked. Add a type annotation", pos)
            return null
        }
        return n
    }

    private fun property(o: Type, name: String, pos: Pos): Type? {
        val n = norm(o) as? SimpleType ?: return null
        return when (n.name) {
            "String" -> when (name) { "length" -> Types.INT; "indices" -> Types.RANGE; else -> null }
            "List", "MutableList" -> when (name) { "size" -> Types.INT; "indices" -> Types.RANGE; else -> null }
            "Map", "MutableMap" -> when (name) {
                "size" -> Types.INT
                "keys" -> Types.list(n.args[0])
                "values" -> Types.list(n.args[1])
                else -> null
            }
            "Char" -> if (name == "code") Types.INT else null
            else -> when (val info = scope.lookupType(n.name)) {
                is DataInfo -> info.fields.firstOrNull { it.first == name }?.let {
                    substitute(it.second, info.typeParams.zip(n.args).toMap())
                }
                is EnumInfo -> if (info.variants.any { v -> v.fields?.any { it.first == name } == true }) {
                    error("A ${info.name} might be any variant, so its fields can't be read directly. Use match: match x { Circle(r) -> ... }", pos)
                    ErrorType
                } else null
                else -> null
            }
        }
    }

    private fun getType(expr: Get): Type {
        // Shape.Circle, Color.entries
        if (expr.obj is Variable) {
            val sym = scope.lookup(expr.obj.name)
            if (sym is EnumTypeSym) return enumMember(sym.info, expr.name, expr.pos)
        }
        val o = receiverType(checkExpr(expr.obj), expr.name, expr.safe, expr.pos) ?: return ErrorType
        val result = property(o, expr.name, expr.pos) ?: run {
            if (methods.containsKey(expr.name) || (expr.name == "copy" && isData(o))) {
                error("'${expr.name}' is a method, so it needs parentheses: .${expr.name}()", expr.pos)
            } else {
                error("${show(o)} has no member '${expr.name}'", expr.pos)
            }
            return ErrorType
        }
        return if (expr.safe) nullable(result) else result
    }

    private fun isData(t: Type) = (norm(t) as? SimpleType)?.let { scope.lookupType(it.name) is DataInfo } == true

    private fun enumMember(info: EnumInfo, name: String, pos: Pos): Type {
        if (name == "entries") return Types.list(SimpleType(info.name, info.typeParams.map { Types.NOTHING }))
        val v = info.variants.firstOrNull { it.name == name } ?: run {
            error("${info.name} has no variant '$name'", pos)
            return ErrorType
        }
        if (v.fields == null) return variantValueType(v)
        return instantiateAsValue(variantSig(v))
    }

    private fun variantSig(v: VariantInfo): Sig {
        val sym = scope.lookup(v.name)
        if (sym is ConstructorSym && sym.variant === v) return sym.sig
        return Sig(
            v.name, v.enum.typeParams.map { TypeParam(it, null, Pos(0, 0)) }, null,
            v.fields!!.map { SigParam(it.first, it.second, false) }, v.enum.type(), SigKind.CONSTRUCTOR,
        )
    }

    private fun resolveIsTarget(target: NamedType) {
        val sym = scope.lookup(target.name)
        val isVariant = '.' in target.name || sym is UnitVariantSym || sym is AmbiguousSym ||
            (sym is ConstructorSym && sym.variant != null)
        when {
            isVariant -> variantFor(target.name, target.pos)
            scope.isTypeParam(target.name) -> error("Can't check 'is ${target.name}' for a generic type parameter", target.pos)
            else -> resolveType(target)
        }
    }

    /** The type to narrow to after `x is T`, or null if `is` names a variant. */
    private fun isTargetType(target: NamedType): Type? {
        if ('.' in target.name) return null
        val sym = scope.lookup(target.name)
        if (sym is UnitVariantSym || (sym is ConstructorSym && sym.variant != null)) return null
        if (scope.isTypeParam(target.name)) return null
        val saved = errors
        errors = mutableListOf()
        val t = resolveType(target)
        errors = saved
        return if (norm(t) is ErrorType) null else t
    }

    private fun variantFor(path: String, pos: Pos): VariantInfo? {
        val parts = path.split(".")
        if (parts.size == 2) {
            val sym = scope.lookup(parts[0])
            if (sym !is EnumTypeSym) {
                error("'${parts[0]}' is not an enum", pos)
                return null
            }
            return sym.info.variants.firstOrNull { it.name == parts[1] } ?: run {
                error("${parts[0]} has no variant '${parts[1]}'", pos)
                null
            }
        }
        return when (val sym = scope.lookup(path)) {
            is UnitVariantSym -> sym.variant
            is ConstructorSym -> sym.variant
            is AmbiguousSym -> { ambiguous(sym, pos); null }
            else -> null
        }
    }

    // ---- Calls ---------------------------------------------------------------

    private fun callType(call: Call, expected: Type?): Type {
        val callee = call.callee
        if (callee is Variable) {
            when (val sym = scope.lookup(callee.name)) {
                null -> {
                    error("Unknown function '${callee.name}'", callee.pos)
                    checkArgsLoosely(call)
                    return ErrorType
                }
                is FnSym -> return callSig(sigOf(sym), null, call)
                is ConstructorSym -> return callSig(sym.sig, null, call)
                is BuiltinSym -> return callOverloads(sym.sigs, callee.name, null, call)
                is AmbiguousSym -> {
                    checkArgsLoosely(call)
                    return ambiguous(sym, callee.pos)
                }
                is UnitVariantSym -> {
                    error("'${callee.name}' has no fields, so it isn't called with ( )", call.pos)
                    return variantValueType(sym.variant)
                }
                is EnumTypeSym -> {
                    error("'${callee.name}' is an enum type and can't be called. Use one of its variants", call.pos)
                    return ErrorType
                }
                is VarSym -> {} // a variable holding a function: handled below
            }
        }
        if (callee is Get) {
            if (callee.obj is Variable) {
                val sym = scope.lookup(callee.obj.name)
                if (sym is EnumTypeSym) {
                    val v = sym.info.variants.firstOrNull { it.name == callee.name } ?: run {
                        error("${sym.info.name} has no variant '${callee.name}'", callee.pos)
                        checkArgsLoosely(call)
                        return ErrorType
                    }
                    if (v.fields == null) {
                        error("'${v.name}' has no fields, so it isn't called with ( )", call.pos)
                        return variantValueType(v)
                    }
                    return callSig(variantSig(v), null, call)
                }
            }
            return methodCall(callee, call)
        }
        val t = norm(checkExpr(callee))
        return when (t) {
            is FnType -> callFunctionValue(t, call, describe(callee))
            is ErrorType -> { checkArgsLoosely(call); ErrorType }
            else -> {
                error("A ${show(t)} is not a function", call.pos)
                checkArgsLoosely(call)
                ErrorType
            }
        }
    }

    private fun describe(e: Expr) = when (e) {
        is Variable -> e.name
        is Get -> e.name
        else -> "this function"
    }

    private fun checkArgsLoosely(call: Call) {
        call.args.forEach { if (it !is Lambda) checkExpr(it) }
        call.named.forEach { checkExpr(it.second) }
    }

    private fun methodCall(callee: Get, call: Call): Type {
        val objType = checkExpr(callee.obj)
        val o = receiverType(objType, callee.name, callee.safe, callee.pos) ?: run {
            checkArgsLoosely(call)
            return ErrorType
        }

        // A field that holds a function: config.handler(x)
        property(o, callee.name, callee.pos)?.let { p ->
            val fn = norm(p)
            val result = if (fn is FnType) callFunctionValue(fn, call, callee.name) else {
                if (fn !is ErrorType) error("'${callee.name}' is a ${show(fn)}, not a function", call.pos)
                ErrorType
            }
            return if (callee.safe) nullable(result) else result
        }

        val result = if (callee.name == "copy" && isData(o)) {
            val n = norm(o) as SimpleType
            val info = scope.lookupType(n.name) as DataInfo
            val map = info.typeParams.zip(n.args).toMap()
            val sig = Sig("copy", emptyList(), null, info.fields.map { SigParam(it.first, substitute(it.second, map), true) }, n, SigKind.CONSTRUCTOR)
            callSig(sig, null, call)
        } else {
            val candidates = methods[callee.name]
            if (candidates == null) {
                error("${show(o)} has no member '${callee.name}'", callee.pos)
                checkArgsLoosely(call)
                ErrorType
            } else {
                callOverloads(candidates, callee.name, o, call)
            }
        }
        return if (callee.safe) nullable(result) else result
    }

    /** Calls a value of function type, like a lambda in a variable. Only positional arguments. */
    private fun callFunctionValue(fn: FnType, call: Call, name: String): Type {
        if (call.named.isNotEmpty()) error("Named arguments only work when calling a fn or data type by name", call.pos)
        if (call.args.size != fn.params.size) {
            val noun = if (fn.params.size == 1) "argument" else "arguments"
            error("'$name' takes ${fn.params.size} $noun, but got ${call.args.size}", call.pos)
            checkArgsLoosely(call)
            return fn.ret
        }
        val order = call.args.indices.sortedBy { if (call.args[it] is Lambda) 1 else 0 }
        for (i in order) {
            val arg = call.args[i]
            val t = checkExpr(arg, fn.params[i])
            if (!u.assignable(t, fn.params[i])) error("Argument ${i + 1} of '$name' must be ${show(fn.params[i])}, but got ${showValue(t)}", arg.pos)
        }
        return fn.ret
    }

    /** Arguments matched to parameters: index of parameter → argument expressions (several for vararg). */
    private class Binding(val args: Map<Int, List<Expr>>, val error: String?)

    private fun bindArgs(sig: Sig, call: Call, positional: List<Expr>): Binding {
        val result = mutableMapOf<Int, MutableList<Expr>>()
        val params = sig.params
        var p = 0
        for (arg in positional) {
            if (p >= params.size) {
                val noun = if (params.size == 1) "argument" else "arguments"
                return Binding(result, "'${sig.name}' takes ${params.size} $noun, but got ${positional.size}")
            }
            result.getOrPut(p) { mutableListOf() } += arg
            if (!params[p].vararg) p++
        }
        for ((name, arg) in call.named) {
            val i = params.indexOfFirst { it.name == name }
            if (i < 0) return Binding(result, "'${sig.name}' has no parameter named '$name'")
            if (result.containsKey(i)) return Binding(result, "'$name' is given twice")
            result[i] = mutableListOf(arg)
        }
        for ((i, param) in params.withIndex()) {
            if (!result.containsKey(i) && !param.hasDefault && !param.vararg) {
                return Binding(result, "'${sig.name}' is missing the argument '${param.name}'")
            }
        }
        return Binding(result, null)
    }

    private fun callOverloads(sigs: List<Sig>, name: String, receiver: Type?, call: Call): Type {
        // As a plain call, a method's receiver is the first argument: filter(list) { ... }
        fun receiverOf(sig: Sig): Pair<Type?, List<Expr>>? = when {
            receiver != null -> if (sig.receiver != null) receiver to call.args else null
            sig.receiver != null -> if (call.args.isEmpty()) null else null to call.args
            else -> null to call.args
        }

        val fitting = sigs.filter { sig ->
            val r = receiverOf(sig) ?: return@filter false
            if (receiver != null && !receiverFits(receiver, sig.receiver!!, sig)) return@filter false
            val positional = if (receiver == null && sig.receiver != null) r.second.drop(1) else r.second
            bindArgs(sig, call, positional).error == null
        }

        // For a plain call of a method, work out the receiver's type once.
        val plainReceiverType: Type? = if (receiver == null && sigs.any { it.receiver != null } && call.args.isNotEmpty()) {
            checkExpr(call.args[0])
        } else null

        fun run(sig: Sig): Type {
            val recv = receiver ?: if (sig.receiver != null) plainReceiverType else null
            return callSig(sig, recv, call, receiverChecked = sig.receiver != null && receiver == null)
        }

        if (fitting.size == 1) return run(fitting[0])
        for (sig in fitting) {
            var result: Type = ErrorType
            if (attempt { result = run(sig) }) return result
        }

        // Nothing fits. If the receiver itself is wrong, say so.
        if (receiver != null && sigs.none { sig -> sig.receiver?.let { receiverFits(receiver, it, sig) } == true }) {
            val r = norm(receiver) as? SimpleType
            val hasMutableVersion = sigs.any { sig -> (norm(sig.receiver ?: Types.UNIT) as? SimpleType)?.name?.startsWith("Mutable") == true }
            if (hasMutableVersion && r != null && (r.name == "List" || r.name == "Map")) {
                val make = if (r.name == "List") "mutableListOf() or call .toMutableList()" else "mutableMapOf() or call .toMutableMap()"
                error("Can't $name: this ${r.name} is read-only. Create it with $make", call.pos)
            } else {
                error("${show(receiver)} has no member '$name'", call.pos)
            }
            checkArgsLoosely(call)
            return ErrorType
        }

        // Otherwise report the errors of the first version that takes this many arguments (or of the first version).
        val candidates = if (receiver != null) sigs.filter { sig -> sig.receiver?.let { receiverFits(receiver, it, sig) } == true } else sigs
        val best = fitting.firstOrNull() ?: candidates.first()
        if (best !in fitting) {
            val positional = if (receiver == null && best.receiver != null) call.args.drop(1) else call.args
            error(bindArgs(best, call, positional).error ?: "No version of '$name' accepts these arguments", call.pos)
            checkArgsLoosely(call)
            return ErrorType
        }
        return run(best)
    }

    private fun receiverFits(actual: Type, declared: Type, sig: Sig): Boolean {
        val map = sig.typeParams.associate { it.name to (u.fresh() as Type) }
        val m = u.mark()
        val ok = u.assignable(actual, substitute(declared, map))
        u.undo(m)
        return ok
    }

    /** Checks a call against a signature and returns the result type. */
    private fun callSig(sig: Sig, receiver: Type?, call: Call, receiverChecked: Boolean = false): Type {
        val map = sig.typeParams.associate { it.name to (u.fresh() as Type) }.toMutableMap()

        if (call.typeArgs.isNotEmpty()) {
            if (call.typeArgs.size != sig.typeParams.size) {
                error("'${sig.name}' takes ${sig.typeParams.size} type argument(s), but got ${call.typeArgs.size}", call.pos)
            } else {
                sig.typeParams.zip(call.typeArgs).forEach { (tp, ref) -> u.assignable(map.getValue(tp.name), resolveType(ref)) }
            }
        }

        var positional = call.args
        if (sig.receiver != null) {
            val declared = substitute(sig.receiver, map)
            val actual = receiver ?: ErrorType
            if (receiverChecked) positional = positional.drop(1)
            if (!u.assignable(actual, declared)) {
                error("'${sig.name}' can't be used on a ${show(actual)}", call.pos)
                return ErrorType
            }
        }

        val binding = bindArgs(sig, call, positional)
        if (binding.error != null) {
            error(binding.error, call.pos)
            checkArgsLoosely(call)
            return substitute(sig.ret, map)
        }

        // Plain arguments first, so lambdas know their parameter types: fold(0) { acc, x -> ... }
        val entries = binding.args.entries.flatMap { (i, args) -> args.map { i to it } }
        val ordered = entries.sortedBy { if (it.second is Lambda) 1 else 0 }
        for ((i, arg) in ordered) {
            val param = sig.params[i]
            val expected = substitute(param.type, map)
            val t = checkExpr(arg, expected)
            if (!u.assignable(t, expected)) {
                val message = when (sig.kind) {
                    SigKind.CONSTRUCTOR -> "Field '${param.name}' of '${sig.name}' must be ${show(expected)}, but got ${showValue(t)}"
                    else -> "Argument '${param.name}' of '${sig.name}' must be ${show(expected)}, but got ${showValue(t)}"
                }
                error(message, arg.pos)
            }
        }

        // Bounds like <N: Number>
        for (tp in sig.typeParams) {
            val bound = tp.bound ?: continue
            val actual = norm(map.getValue(tp.name))
            if (actual is VarType || actual is ErrorType) continue
            if (!u.assignable(actual, SimpleType(bound))) {
                val what = if (bound == "Number") "Int or Float" else "Int, Float, String, Char or Bool"
                error("'${sig.name}' needs $what here, but got ${show(actual)}", call.pos)
            }
        }

        // Type parameters only used in the result, like the E of Ok(5): Result<Int, E>, become Nothing
        val ret = substitute(sig.ret, map)
        if (sig.kind == SigKind.CONSTRUCTOR) {
            for (tp in sig.typeParams) {
                val v = norm(map.getValue(tp.name))
                if (v is VarType && sig.params.none { mentions(it.type, tp.name) }) u.assignable(v, Types.NOTHING)
            }
        }
        return ret
    }

    private fun mentions(t: Type, name: String): Boolean = when (val n = norm(t)) {
        is ParamType -> n.name == name
        is SimpleType -> n.args.any { mentions(it, name) }
        is FnType -> n.params.any { mentions(it, name) } || mentions(n.ret, name)
        is NullableType -> mentions(n.inner, name)
        else -> false
    }

    // ---- Lambdas -------------------------------------------------------------

    private fun lambdaType(lam: Lambda, expected: Type?): Type {
        val exp = expected?.let { nonNull(it) } as? FnType
        val lambdaScope = Scope(scope)
        val created = mutableListOf<Pair<String, VarType>>() // parameter types we had to guess
        val paramTypes = mutableListOf<Type>()
        var itSym: VarSym? = null

        if (lam.params == null) {
            when {
                exp != null && exp.params.size == 1 -> {
                    itSym = VarSym(exp.params[0], mutable = false, declaredType = false)
                    lambdaScope.symbols["it"] = itSym
                    paramTypes += exp.params[0]
                }
                exp != null && exp.params.isEmpty() -> {}
                exp != null -> error("This lambda gets ${exp.params.size} values. Name them: { a, b -> ... }", lam.pos)
                else -> {
                    val v = u.fresh()
                    itSym = VarSym(v, mutable = false, declaredType = false)
                    lambdaScope.symbols["it"] = itSym
                    created += "it" to v
                }
            }
        } else {
            if (exp != null && exp.params.size != lam.params.size) {
                error("This lambda should take ${exp.params.size} parameter${if (exp.params.size == 1) "" else "s"}, but has ${lam.params.size}", lam.pos)
            }
            for ((i, p) in lam.params.withIndex()) {
                val fromExpected = exp?.params?.getOrNull(i)
                val type: Type = when {
                    p.type != null -> {
                        val declared = resolveType(p.type)
                        if (fromExpected != null && !u.assignable(fromExpected, declared)) {
                            error("Parameter '${p.name}' gets ${show(fromExpected)} here, not ${show(declared)}", p.pos)
                        }
                        declared
                    }
                    fromExpected != null -> fromExpected
                    else -> u.fresh().also { created += p.name to it }
                }
                lambdaScope.symbols[p.name] = VarSym(type, mutable = false, declaredType = p.type != null)
                paramTypes += type
            }
        }

        val retExpected = exp?.ret
        val returnsValue = retExpected == null || norm(retExpected) != Types.UNIT
        val bodyType = checkBlock(lam.body, if (returnsValue) retExpected else null, used = returnsValue, newScope = lambdaScope)
        if (retExpected != null && returnsValue && !u.assignable(bodyType, retExpected)) {
            error("This lambda must return ${show(retExpected)}, but returns ${showValue(bodyType)}", lam.pos)
        }

        // A lambda without `->` and no expected type takes `it` only if its body uses it.
        if (lam.params == null && exp == null) {
            if (itSym?.used == true) paramTypes += created.first().second else created.clear()
        }
        for ((name, v) in created) {
            if (norm(v) is VarType) {
                error("Can't work out the type of '$name'. Write it like: { $name: Int -> ... }", lam.pos)
                v.bound = ErrorType
            }
        }
        return FnType(paramTypes, if (retExpected != null) retExpected else bodyType)
    }

    // ---- match ---------------------------------------------------------------

    private fun matchType(expr: MatchExpr, expected: Type?, used: Boolean): Type {
        val subject = expr.subject?.let { checkExpr(it) }
        val armTypes = mutableListOf<Type>()
        var nullHandled = false
        val coverage = Coverage()

        for (arm in expr.arms) {
            val armScope = Scope(scope)
            if (subject != null) {
                val patternType = if (nullHandled) nonNull(subject) else subject
                inScope(armScope) { checkPattern(arm.pattern!!, patternType) }
                if (arm.guard == null) coverage.add(arm.pattern!!, this)
                if (arm.guard == null && arm.pattern is LiteralPattern && arm.pattern.value == ZynNull) nullHandled = true
            } else if (arm.condition != null) {
                requireBool(inScope(armScope) { checkExpr(arm.condition, Types.BOOL) }, "A 'match' condition", arm.condition.pos)
            } else if (arm.guard == null) {
                coverage.catchAll = true
            }
            val bodyScope = if (arm.condition != null) {
                inScope(armScope) { narrowedScope(facts(arm.condition).whenTrue) }
            } else armScope
            arm.guard?.let { g -> requireBool(inScope(armScope) { checkExpr(g, Types.BOOL) }, "The guard after 'if'", g.pos) }
            armTypes += checkBlock(arm.body, if (used) expected else null, used, bodyScope)
        }

        if (subject == null) {
            if (!coverage.catchAll) error("A 'match' without a subject needs a '_ ->' branch for when nothing else is true", expr.pos)
        } else {
            val missing = coverage.missing(subject, this)
            if (missing != null) error(missing, expr.pos)
        }

        if (armTypes.all { norm(it) == Types.NOTHING }) return Types.NOTHING
        if (!used) return Types.UNIT
        return join(armTypes) ?: run {
            error("The branches of 'match' have different types: ${armTypes.filter { norm(it) != Types.NOTHING }.map { show(it) }.distinct().joinToString(" and ")}", expr.pos)
            ErrorType
        }
    }

    /** Tracks which cases a match has handled, to find missing ones. */
    private class Coverage {
        var catchAll = false
        var nullCovered = false
        val variants = mutableSetOf<String>()
        val bools = mutableSetOf<Boolean>()

        fun add(p: Pattern, checker: Checker) {
            when {
                checker.irrefutable(p) -> catchAll = true
                p is LiteralPattern && p.value == ZynNull -> nullCovered = true
                p is LiteralPattern && p.value is Boolean -> bools += p.value
                else -> checker.coveredVariant(p)?.let { variants += it }
            }
        }

        /** An error message if a case is missing, or null if everything is covered. */
        fun missing(subject: Type, checker: Checker): String? {
            if (catchAll) return null
            val missing = mutableListOf<String>()
            if (isNullable(subject) && !nullCovered) missing += "null"
            val s = nonNull(subject)
            when {
                s is ErrorType || s is VarType -> return null
                s == Types.BOOL -> listOf(true, false).filter { it !in bools }.forEach { missing += it.toString() }
                s is SimpleType && checker.enumInfo(s.name) != null ->
                    checker.enumInfo(s.name)!!.variants.filter { it.name !in variants }.forEach { missing += it.name }
                s is SimpleType && checker.isDataName(s.name) -> if (s.name !in variants) missing += s.name
                else -> return "'match' doesn't cover every ${show(s)}${if (missing.isEmpty()) "" else " or null"}. Add a '_ ->' branch"
            }
            if (missing.isEmpty()) return null
            return "'match' doesn't cover every case. Missing: ${missing.joinToString(", ")}. Add ${if (missing.size == 1) "it" else "them"} or a '_ ->' branch"
        }
    }

    fun enumInfo(name: String) = scope.lookupType(name) as? EnumInfo
    fun isDataName(name: String) = scope.lookupType(name) is DataInfo

    /** True if the pattern matches every value: `_`, a binding name, or a data/variant pattern made of those. */
    fun irrefutable(p: Pattern): Boolean = when (p) {
        is WildcardPattern -> true
        is NamePattern -> !p.name[0].isUpperCase()
        is ConstructorPattern -> {
            val sym = if (p.path.size == 1) scope.lookup(p.path[0]) else null
            sym is ConstructorSym && sym.data != null && (p.args == null || p.args.all(::irrefutable))
        }
        else -> false
    }

    /** The variant (or data type) name a pattern fully covers, if any. */
    fun coveredVariant(p: Pattern): String? = when (p) {
        is NamePattern -> (scope.lookup(p.name) as? UnitVariantSym)?.variant?.name
            ?: (scope.lookup(p.name) as? ConstructorSym)?.let { it.variant?.name ?: it.data?.name }
        is ConstructorPattern -> {
            val name = p.path.last()
            if (p.args == null || p.args.all(::irrefutable)) name else null
        }
        else -> null
    }

    /** Checks a pattern against the subject's type and defines the names it binds in the current scope. */
    private fun checkPattern(p: Pattern, subject: Type) {
        when (p) {
            is WildcardPattern -> {}
            is LiteralPattern -> checkLiteralPattern(p.value, subject, p.pos)
            is RangePattern -> {
                checkLiteralPattern(p.start, subject, p.pos)
                checkLiteralPattern(p.end, subject, p.pos)
            }
            is NamePattern -> {
                if (!p.name[0].isUpperCase()) {
                    if (scope.symbols.containsKey(p.name)) error("'${p.name}' is bound twice in this pattern", p.pos)
                    scope.symbols[p.name] = VarSym(subject, mutable = false, declaredType = false)
                    return
                }
                when (val sym = scope.lookup(p.name)) {
                    null -> error("Unknown variant or type '${p.name}' in pattern", p.pos)
                    is AmbiguousSym -> ambiguous(sym, p.pos)
                    is UnitVariantSym -> checkVariantSubject(sym.variant.enum.name, p.name, subject, p.pos)
                    is ConstructorSym -> {
                        val owner = sym.variant?.enum?.name ?: sym.data!!.name
                        checkVariantSubject(owner, p.name, subject, p.pos)
                    }
                    is VarSym -> if (!u.assignable(sym.type, nonNull(subject)) && !u.assignable(nonNull(subject), sym.type)) {
                        error("'${p.name}' is ${show(sym.type)}, so it can't match a ${show(subject)}", p.pos)
                    }
                    else -> error("'${p.name}' can't be used in a pattern", p.pos)
                }
            }
            is ConstructorPattern -> checkConstructorPattern(p, subject)
        }
    }

    private fun checkLiteralPattern(value: Any, subject: Type, pos: Pos) {
        if (value == ZynNull) {
            if (!isNullable(subject) && norm(subject) !is ErrorType) error("This value can't be null, so 'null' never matches", pos)
            return
        }
        val t = when (value) {
            is Long -> Types.INT
            is Double -> Types.FLOAT
            is String -> Types.STRING
            is Char -> Types.CHAR
            is Boolean -> Types.BOOL
            else -> ErrorType
        }
        val s = nonNull(subject)
        if (s is ErrorType) return
        if (!(isNumber(t) && isNumber(s)) && !u.assignable(t, s)) {
            error("The pattern ${stringify(value)} is ${show(t)}, so it can't match a ${show(s)}", pos)
        }
    }

    private fun checkVariantSubject(owner: String, name: String, subject: Type, pos: Pos) {
        val s = nonNull(subject)
        if (s is ErrorType || s is VarType) return
        if (s !is SimpleType || s.name != owner) {
            error("'$name' is a $owner, but the value being matched is a ${show(subject)}", pos)
        }
    }

    private fun checkConstructorPattern(p: ConstructorPattern, subject: Type) {
        val shown = p.path.joinToString(".")
        val target: Sym? = when (p.path.size) {
            1 -> scope.lookup(p.path[0])
            2 -> {
                val enumSym = scope.lookup(p.path[0]) as? EnumTypeSym
                if (enumSym == null) {
                    error("'${p.path[0]}' is not an enum", p.pos)
                    return
                }
                val v = enumSym.info.variants.firstOrNull { it.name == p.path[1] } ?: run {
                    error("${enumSym.info.name} has no variant '${p.path[1]}'", p.pos)
                    return
                }
                if (v.fields == null) UnitVariantSym(v) else ConstructorSym(variantSig(v), null, v)
            }
            else -> null
        }
        when (target) {
            null -> error("Unknown variant or type '$shown' in pattern", p.pos)
            is AmbiguousSym -> ambiguous(target, p.pos)
            is UnitVariantSym -> {
                if (!p.args.isNullOrEmpty()) error("'$shown' has no fields to match", p.pos)
                checkVariantSubject(target.variant.enum.name, shown, subject, p.pos)
            }
            is ConstructorSym -> {
                val owner = target.variant?.enum?.name ?: target.data!!.name
                checkVariantSubject(owner, shown, subject, p.pos)
                val map = target.sig.typeParams.associate { it.name to (u.fresh() as Type) }
                u.assignable(substitute(target.sig.ret, map), nonNull(subject))
                val args = p.args ?: return
                val fields = target.sig.params
                if (args.size != fields.size) {
                    error("'$shown' has ${fields.size} field${if (fields.size == 1) "" else "s"}, but the pattern lists ${args.size}", p.pos)
                    return
                }
                for ((sub, field) in args.zip(fields)) checkPattern(sub, substitute(field.type, map))
            }
            else -> error("'$shown' is not a data type or enum variant", p.pos)
        }
    }
}
