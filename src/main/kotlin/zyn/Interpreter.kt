package zyn

import zyn.TokenType.*

/** Something Zyn code can call: a built-in like `println`, a `fn`, or a lambda. */
interface ZynCallable {
    val name: String
    val arity: IntRange
    fun call(interpreter: Interpreter, args: List<Any>, pos: Pos): Any

    /** Parameter names, for named arguments and defaults. Null if the callable doesn't support them. */
    val paramNames: List<String>? get() = null

    /** The default for a parameter that wasn't passed, or null if it has none. */
    fun defaultArg(index: Int, interpreter: Interpreter): Any? = null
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
    override val paramNames = if (usesIt) null else params.map { it.name }
    override fun defaultArg(index: Int, interpreter: Interpreter) =
        params[index].default?.let { interpreter.evaluateIn(closure, it) }
    override fun call(interpreter: Interpreter, args: List<Any>, pos: Pos) = interpreter.callFunction(this, args, pos)
    override fun toString() = if (name == "<lambda>") "<lambda>" else "<fn $name>"
}

/** Creates records: `User("Ada", 36)` or `Circle(2.0)`. The data type's name refers to this. */
class ZynConstructor(val shape: RecordShape, private val closure: Environment) : ZynCallable {
    override val name = shape.name
    override val arity = shape.fields.size..shape.fields.size
    override val paramNames = shape.fieldNames
    override fun defaultArg(index: Int, interpreter: Interpreter) =
        shape.fields[index].default?.let { interpreter.evaluateIn(closure, it) }
    override fun call(interpreter: Interpreter, args: List<Any>, pos: Pos) = interpreter.construct(shape, args, pos)
    override fun toString() = "<constructor ${shape.name}>"
}

/** A class or interface. Calling a class creates an object. */
class ZynClass(
    override val name: String,
    val decl: ClassDecl,
    val superclass: ZynClass?,
    val interfaces: List<ZynClass>,
    val env: Environment,
) : ZynCallable {
    private val ownMethods = decl.members.filterIsInstance<FnDecl>().associateBy { it.name }
    private val ctorParams = decl.params.map { it.param }

    override val arity = ctorParams.size..ctorParams.size
    override val paramNames = ctorParams.map { it.name }
    override fun defaultArg(index: Int, interpreter: Interpreter) =
        ctorParams[index].default?.let { interpreter.evaluateIn(env, it) }
    override fun call(interpreter: Interpreter, args: List<Any>, pos: Pos) = interpreter.instantiate(this, args, pos)

    /** The method objects of this class use for [name]: own, then the superclass's, then interface defaults. */
    fun findMethod(name: String): Pair<FnDecl, ZynClass>? {
        ownMethods[name]?.takeIf { !it.isAbstract }?.let { return it to this }
        superclass?.findMethod(name)?.let { return it }
        for (i in interfaces) i.findMethod(name)?.let { return it }
        return null
    }

    fun isSubtypeOf(typeName: String): Boolean =
        name == typeName || superclass?.isSubtypeOf(typeName) == true || interfaces.any { it.isSubtypeOf(typeName) }

    override fun toString() = "<class $name>"
}

/**
 * All extension functions with one name in one scope, like `fn String.size()` and `fn List<T>.size()`.
 * Picks by receiver; if none fits, the same name in an outer scope is tried (e.g. the built-in `map`).
 */
class ExtensionGroup(override val name: String, val scope: Environment) : ZynCallable {
    val functions = mutableListOf<Pair<FnDecl, Environment>>()
    override val arity = 1..Int.MAX_VALUE
    override fun call(interpreter: Interpreter, args: List<Any>, pos: Pos): Any =
        interpreter.callExtension(this, args, pos)
}

/** `user.copy(age = 37)`: fields that aren't passed keep their current values. */
class CopyFunction(private val record: ZynRecord) : ZynCallable {
    override val name = "copy"
    override val arity = record.values.size..record.values.size
    override val paramNames = record.shape.fieldNames
    override fun defaultArg(index: Int, interpreter: Interpreter) = record.values[index]
    override fun call(interpreter: Interpreter, args: List<Any>, pos: Pos) = interpreter.construct(record.shape, args, pos)
}

/** A variable. [type] is the declared type, if one was written. */
class Binding(var value: Any, val mutable: Boolean, val type: TypeRef?)

// Thrown to unwind out of a loop body or function. Stack traces are disabled because they're not errors.
private object BreakSignal : RuntimeException(null, null, false, false) { private fun readResolve(): Any = BreakSignal }
private object ContinueSignal : RuntimeException(null, null, false, false) { private fun readResolve(): Any = ContinueSignal }
private class ReturnSignal(val value: Any) : RuntimeException(null, null, false, false)

/**
 * A scope holding variables. Each block and each function call gets its own.
 * Inside a method or extension function, [thisValue] is set, and [members] finds its
 * properties and methods, so a bare `energy` means `this.energy`.
 */
class Environment(
    private val parent: Environment? = null,
    val thisValue: Any? = null,
    val ownerClass: ZynClass? = null, // the class whose method is running, for `super`
    private val members: ((String) -> Binding?)? = null,
) {
    private val values = mutableMapOf<String, Binding>()

    fun define(name: String, value: Any, mutable: Boolean, pos: Pos, type: TypeRef? = null) {
        if (name in values) throw runtimeError("'$name' is already defined", pos)
        values[name] = Binding(value, mutable, type)
    }

    fun lookup(name: String): Binding? = values[name] ?: members?.invoke(name) ?: parent?.lookup(name)

    /** The nearest scope that has a `this`. */
    fun findThis(): Environment? = if (thisValue != null) this else parent?.findThis()

    fun lookupHere(name: String): Binding? = values[name]

    /** Looks [name] up as declared: not as a member of `this` (which extension functions mustn't find instead). */
    fun lookupDeclared(name: String): Binding? = values[name] ?: parent?.lookupDeclared(name)

    /** Looks [name] up starting from the enclosing scope. */
    fun lookupOuter(name: String): Binding? = parent?.lookup(name)

    val enclosing: Environment? get() = parent

    fun replace(name: String, value: Any) {
        values[name] = Binding(value, mutable = false, type = null)
    }
}

/** Runs a program by walking the AST. See Values.kt for how Zyn values are represented. */
/** The result of one test block. [error] is the formatted failure, or null if it passed. */
class TestResult(val name: String, val error: ZynError?)

class Interpreter(
    private val output: (String) -> Unit = { print(it) },
    private val loader: ModuleLoader = ModuleLoader(null),
) {
    /** Modules that were already run, by file. Each runs once, however often it's imported. */
    private val moduleEnvs = mutableMapOf<String, Environment>()

    /** The command-line arguments, for args() and fn main(args: List<String>). */
    var programArgs: List<String> = emptyList()

    /** In test mode, loose top-level code (like a script's println calls) is skipped. */
    private var testMode = false
    /** Built-ins live in their own scope, so programs can reuse their names. */
    private val builtins = Environment()
    private val prelude = Environment(builtins)
    private val globals = Environment(prelude)
    private var env = globals
    private var callDepth = 0
    private val stdlib = Stdlib(this)

    /** Names of data types and enums declared by the program. */
    private val userTypes = mutableSetOf<String>()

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
    fun run(program: List<Stmt>, preludeProgram: List<Stmt> = emptyList()) {
        env = prelude
        executeStatements(preludeProgram)
        env = globals

        val main = program.filterIsInstance<FnDecl>().firstOrNull { it.name == "main" }
        if (main != null) {
            val loose = program.firstOrNull {
                it !is FnDecl && it !is LetStmt && it !is DataDecl && it !is EnumDecl && it !is ClassDecl &&
                    it !is ImportStmt && it !is TestDecl
            }
            if (loose != null) {
                throw runtimeError(
                    "This file has fn main(), so the top level can only declare things (fn, let, var, data, enum, class, interface). Move this code into main()",
                    loose.pos,
                )
            }
            if (main.params.size > 1) throw runtimeError("main() takes no parameters, or one: fn main(args: List<String>)", main.pos)
        }
        executeStatements(program)
        if (main != null) {
            val args = if (main.params.size == 1) listOf(readOnlyList(programArgs)) else emptyList()
            callValue(globals.lookup("main")!!.value as ZynCallable, args, main.pos)
        }
    }

    // ---- Statements ------------------------------------------------------

    /**
     * Runs statements in the current scope and returns the last expression's value.
     * Types and functions are defined first, so they can be used before the line that declares them.
     */
    private fun executeStatements(statements: List<Stmt>): Any {
        for (stmt in statements) if (stmt is ImportStmt) import(stmt)
        val types = statements.filter { it is DataDecl || it is EnumDecl || it is ClassDecl }
        for (stmt in types) registerTypeName(stmt)
        for (stmt in types) defineType(stmt)
        defineClasses(statements.filterIsInstance<ClassDecl>())
        for (stmt in statements) if (stmt is FnDecl) defineFunction(stmt)
        var last: Any = Unit
        for (stmt in statements) {
            last = when (stmt) {
                is FnDecl, is DataDecl, is EnumDecl, is ClassDecl, is ImportStmt, is TestDecl -> Unit
                is ExprStmt -> if (testMode && env === globals) Unit else evaluate(stmt.expr)
                is LetStmt -> { execute(stmt); Unit }
                else -> if (testMode && env === globals) Unit else { execute(stmt); Unit }
            }
        }
        return last
    }

    // ---- REPL sessions -----------------------------------------------------

    fun startSession(preludeProgram: List<Stmt>) {
        env = prelude
        executeStatements(preludeProgram)
        env = globals
    }

    /** Runs one REPL entry in a new scope and returns its last value. If it fails, the entry is forgotten. */
    fun runEntry(statements: List<Stmt>): Any {
        val previous = env
        env = Environment(previous)
        try {
            return executeStatements(statements)
        } catch (e: Throwable) {
            env = previous
            throw e
        }
    }

    /** Runs the program's declarations (not main, not loose code), then each test. */
    fun runTests(program: List<Stmt>, preludeProgram: List<Stmt>): List<TestResult> {
        env = prelude
        executeStatements(preludeProgram)
        env = globals
        testMode = true
        executeStatements(program)
        return program.filterIsInstance<TestDecl>().map { test ->
            env = globals
            try {
                executeBlock(test.body, Environment(globals))
                TestResult(test.name, null)
            } catch (e: ZynError) {
                TestResult(test.name, e)
            } catch (e: ProgramExit) {
                TestResult(test.name, ZynError("Runtime error", "exit(${e.code}) was called in a test", e.pos))
            } catch (e: StackOverflowError) {
                TestResult(test.name, ZynError("Runtime error", "Stack overflow. Is there a recursion without an end?", test.pos))
            }
        }
    }

    // ---- Modules ---------------------------------------------------------

    private fun import(stmt: ImportStmt) {
        val module = loader.load(stmt.path, stmt.pos)
        val moduleEnv = moduleEnvs[module.file] ?: run {
            val e = Environment(prelude)
            moduleEnvs[module.file] = e
            val saved = env
            val savedMode = testMode
            env = e
            testMode = false
            try {
                executeStatements(module.program)
            } finally {
                env = saved
                testMode = savedMode
            }
            e
        }
        val names = stmt.names
        if (names == null) {
            env.define(stmt.path.last(), ZynModule(module.name, moduleEnv), mutable = false, stmt.pos)
            return
        }
        for ((name, pos) in names) {
            val value = moduleEnv.lookupHere(name)?.value
                ?: throw runtimeError("'${module.name}' has nothing named '$name'", pos)
            env.define(name, value, mutable = false, pos)
            // Importing an enum brings its variants too
            if (value is ZynEnumType) {
                for (variant in value.variants.keys) {
                    val v = moduleEnv.lookupHere(variant)?.value ?: continue
                    val existing = env.lookupHere(variant)?.value
                    when {
                        existing == null -> env.define(variant, v, mutable = false, pos)
                        existing is AmbiguousName -> env.replace(variant, AmbiguousName(variant, existing.owners + value.name))
                        else -> env.replace(variant, AmbiguousName(variant, listOfNotNull(variantOwner(existing), value.name)))
                    }
                }
            }
        }
    }

    // ---- Data types and enums --------------------------------------------

    private fun registerTypeName(stmt: Stmt) {
        val (name, pos) = when (stmt) {
            is DataDecl -> stmt.name to stmt.pos
            is EnumDecl -> stmt.name to stmt.pos
            is ClassDecl -> stmt.name to stmt.pos
            else -> return
        }
        if (name in knownTypes) throw runtimeError("'$name' is a built-in type name", pos)
        userTypes.add(name) // the type checker already rejected duplicates; a program may redefine a prelude type
    }

    private fun defineType(stmt: Stmt) {
        when (stmt) {
            is DataDecl -> {
                stmt.fields.forEach { it.type?.let(::validateType) }
                val shape = RecordShape(stmt.name, stmt.name, stmt.fields, isVariant = false)
                env.define(stmt.name, ZynConstructor(shape, env), mutable = false, stmt.pos)
            }
            is EnumDecl -> {
                val variants = LinkedHashMap<String, Any>()
                for (v in stmt.variants) {
                    v.fields?.forEach { it.type?.let(::validateType) }
                    val shape = RecordShape(stmt.name, v.name, v.fields ?: emptyList(), isVariant = true)
                    variants[v.name] = if (v.fields == null) ZynRecord(shape, emptyList()) else ZynConstructor(shape, env)
                }
                env.define(stmt.name, ZynEnumType(stmt.name, variants), mutable = false, stmt.pos)
                for ((name, value) in variants) defineVariant(name, value, stmt)
            }
            else -> {}
        }
    }

    /**
     * Variants can be used without the enum name: `Circle(2.0)`. If two enums share a variant
     * name, the plain name becomes ambiguous and must be written as `Shape.Empty`.
     */
    private fun defineVariant(name: String, value: Any, decl: EnumDecl) {
        val existing = env.lookupHere(name)?.value
        when {
            existing == null -> env.define(name, value, mutable = false, decl.pos)
            existing is AmbiguousName -> env.replace(name, AmbiguousName(name, existing.owners + decl.name))
            variantOwner(existing) != null -> env.replace(name, AmbiguousName(name, listOf(variantOwner(existing)!!, decl.name)))
            else -> throw runtimeError("The variant '$name' clashes with something else named '$name'", decl.pos)
        }
    }

    private fun variantOwner(value: Any): String? = when {
        value is ZynRecord && value.shape.isVariant -> value.shape.typeName
        value is ZynConstructor && value.shape.isVariant -> value.shape.typeName
        else -> null
    }

    private fun ambiguous(a: AmbiguousName, pos: Pos): Nothing {
        val options = a.owners.joinToString(" or ") { "$it.${a.name}" }
        throw runtimeError("'${a.name}' is a variant of ${a.owners.joinToString(" and ")}. Write $options", pos)
    }

    fun construct(shape: RecordShape, args: List<Any>, pos: Pos): ZynRecord {
        shape.fields.zip(args).forEach { (field, value) ->
            field.type?.let { type -> checkType(type, value, pos) { "Field '${field.name}' of '${shape.name}' must be $it" } }
        }
        return ZynRecord(shape, args)
    }

    /** Evaluates an expression in another scope (used for default arguments). */
    fun evaluateIn(scope: Environment, expr: Expr): Any {
        val previous = env
        env = scope
        try {
            return evaluate(expr)
        } finally {
            env = previous
        }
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
            is DataDecl, is EnumDecl, is ClassDecl, is ImportStmt, is TestDecl -> {} // handled by executeStatements
            is InitBlock -> {} // only runs when an object is created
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
        if (decl.receiver != null) {
            // Extension functions with the same name share one group, picked by receiver
            val group = env.lookupHere(decl.name)?.value as? ExtensionGroup
                ?: ExtensionGroup(decl.name, env).also { env.define(decl.name, it, mutable = false, decl.pos) }
            group.functions += decl to env
            return
        }
        val fn = ZynFunction(decl.name, decl.params, false, decl.returnType, decl.body, decl.expressionBody, env)
        env.define(decl.name, fn, mutable = false, decl.pos)
    }

    // ---- Classes ---------------------------------------------------------

    /** Defines classes, superclasses first (a class may be declared before its superclass). */
    private fun defineClasses(decls: List<ClassDecl>) {
        val remaining = decls.toMutableList()
        while (remaining.isNotEmpty()) {
            val ready = remaining.firstOrNull { d ->
                d.supers.all { s -> remaining.none { it.name == s.type.name } }
            } ?: throw runtimeError("These classes inherit from each other in a circle", remaining.first().pos)
            remaining.remove(ready)
            val supers = ready.supers.map { s ->
                env.lookup(s.type.name)?.value as? ZynClass ?: throw runtimeError("Unknown class '${s.type.name}'", s.pos)
            }
            val superclass = supers.firstOrNull { !it.decl.isInterface }
            val klass = ZynClass(ready.name, ready, superclass, supers.filter { it.decl.isInterface }, env)
            env.define(ready.name, klass, mutable = false, ready.pos)
        }
    }

    /** A scope whose `this` is [receiver]. */
    private fun thisScope(receiver: Any, parent: Environment, owner: ZynClass?): Environment =
        Environment(parent, receiver, owner) { name -> memberBinding(receiver, name, parent) }

    /** What a bare name means inside a method or extension function: a property or method of `this`. */
    private fun memberBinding(receiver: Any, name: String, scope: Environment): Binding? {
        if (receiver is ZynObject) {
            receiver.fields[name]?.let { return it }
            receiver.klass.findMethod(name)?.let { (decl, owner) -> return Binding(bindMethod(receiver, decl, owner), false, null) }
        }
        val value = property(receiver, name)
            ?: findExtension(name, receiver, scope)
            ?: stdlib.bind(receiver, name)
            ?: return null
        return Binding(value, mutable = false, type = null)
    }

    private fun bindMethod(obj: Any, decl: FnDecl, owner: ZynClass): ZynFunction =
        ZynFunction(decl.name, decl.params, false, decl.returnType, decl.body, decl.expressionBody, thisScope(obj, owner.env, owner))

    fun instantiate(klass: ZynClass, args: List<Any>, pos: Pos): ZynObject {
        if (klass.decl.isInterface) throw runtimeError("'${klass.name}' is an interface, so it can't be created", pos)
        val obj = ZynObject(klass, ::showObject)
        initialize(klass, obj, args, pos)
        return obj
    }

    /** Runs a class's constructor on [obj]: the superclass's first, then properties and init blocks in order. */
    private fun initialize(klass: ZynClass, obj: ZynObject, args: List<Any>, pos: Pos) {
        val ctorScope = thisScope(obj, klass.env, klass)
        for ((cp, arg) in klass.decl.params.zip(args)) {
            cp.param.type?.let { type -> checkType(type, arg, pos) { "Argument '${cp.param.name}' of '${klass.name}' must be $it" } }
            ctorScope.define(cp.param.name, arg, mutable = false, cp.param.pos)
        }

        val superRef = klass.decl.supers.firstOrNull { it.args != null }
        val superclass = klass.superclass
        if (superRef != null && superclass != null) {
            val positional = superRef.args!!.map { evaluateIn(ctorScope, it) }
            val named = superRef.named.map { (n, e) -> n to evaluateIn(ctorScope, e) }
            initialize(superclass, obj, resolveArgs(superclass, superclass.paramNames, positional, named, superRef.pos), superRef.pos)
        }

        for ((cp, arg) in klass.decl.params.zip(args)) {
            if (cp.property) obj.fields[cp.param.name] = Binding(arg, cp.mutable, cp.param.type)
        }
        for (member in klass.decl.members) {
            when (member) {
                is LetStmt -> obj.fields[member.name] = Binding(evaluateIn(ctorScope, member.value), member.mutable, member.type)
                is InitBlock -> executeBlock(member.body, Environment(ctorScope))
                else -> {}
            }
        }
    }

    /** How objects print: their toString() method if they have one, otherwise `Dog(name=Rex, energy=10)`. */
    private fun showObject(obj: ZynObject): String {
        val custom = obj.klass.findMethod("toString")
        if (custom != null && custom.first.params.isEmpty()) {
            return stringify(callValue(bindMethod(obj, custom.first, custom.second), emptyList(), custom.first.pos))
        }
        return obj.fields.entries.joinToString(", ", "${obj.klass.name}(", ")") { "${it.key}=${stringify(it.value.value)}" }
    }

    // ---- Extension functions ---------------------------------------------

    /** Finds the extension function [name] for [receiver], already bound to it. Looks through outer scopes too. */
    private fun findExtension(name: String, receiver: Any, scope: Environment = env): ZynFunction? {
        var group = scope.lookupDeclared(name)?.value as? ExtensionGroup
        while (group != null) {
            val found = group.functions.firstOrNull { matchesType(it.first.receiver!!, receiver) }
            if (found != null) {
                val (decl, defScope) = found
                return ZynFunction(decl.name, decl.params, false, decl.returnType, decl.body, decl.expressionBody, thisScope(receiver, defScope, null))
            }
            group = group.scope.enclosing?.lookupDeclared(name)?.value as? ExtensionGroup
        }
        return null
    }

    /** A plain call like `shout("hey")`: the first argument is the receiver. Falls back to outer names, like the built-in `map`. */
    fun callExtension(group: ExtensionGroup, args: List<Any>, pos: Pos): Any {
        findExtension(group.name, args[0], group.scope)?.let { return callValue(it, args.drop(1), pos) }
        val outer = group.scope.lookupOuter(group.name)?.value as? ZynCallable
            ?: throw runtimeError("'${group.name}' can't be used on a ${typeName(args[0])}", pos)
        return callValue(outer, args, pos)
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
            is Get -> assignProperty(target, stmt)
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

        // Variables keep their type (the type checker catches this before the program runs). Without a written
        // type, null may come and go: `var line = readLine()` is a String? that holds a String for now
        if (binding.type != null) {
            checkType(binding.type, newValue, stmt.value.pos) { "'${target.name}' has type $it, so it can't hold this value" }
        } else if (newValue != ZynNull && binding.value != ZynNull && kindName(newValue) != kindName(binding.value)) {
            throw runtimeError(
                "'${target.name}' is ${typeName(binding.value)}, so it can't hold ${typeName(newValue)}",
                stmt.value.pos,
            )
        }
        binding.value = newValue
    }

    private fun assignProperty(target: Get, stmt: AssignStmt) {
        when (val obj = evaluate(target.obj)) {
            is ZynObject -> {
                val binding = obj.fields[target.name]
                    ?: throw runtimeError("${obj.klass.name} has no property '${target.name}'", target.pos)
                if (!binding.mutable) {
                    throw runtimeError("Cannot change '${target.name}' because it was declared with 'let'", target.pos)
                }
                val newValue = combine(stmt, { binding.value }, evaluate(stmt.value))
                binding.type?.let { type -> checkType(type, newValue, stmt.value.pos) { "'${target.name}' has type $it, so it can't hold this value" } }
                binding.value = newValue
            }
            is ZynRecord -> throw runtimeError("Fields of data types can't be changed. Use copy(${target.name} = ...)", target.pos)
            else -> throw runtimeError("Cannot set '${target.name}' on a ${typeName(obj)}", target.pos)
        }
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

    /** Puts positional and named arguments in parameter order, filling in defaults. */
    fun resolveArgs(
        callee: ZynCallable,
        names: List<String>,
        positional: List<Any>,
        named: List<Pair<String, Any>>,
        pos: Pos,
    ): List<Any> {
        if (positional.size > names.size) {
            val noun = if (names.size == 1) "argument" else "arguments"
            throw runtimeError("'${callee.name}' takes ${names.size} $noun, but got ${positional.size}", pos)
        }
        val slots = arrayOfNulls<Any>(names.size)
        positional.forEachIndexed { i, value -> slots[i] = value }
        for ((name, value) in named) {
            val i = names.indexOf(name)
            if (i < 0) throw runtimeError("'${callee.name}' has no parameter named '$name'", pos)
            if (slots[i] != null) throw runtimeError("'$name' is given twice", pos)
            slots[i] = value
        }
        return slots.mapIndexed { i, value ->
            value ?: callee.defaultArg(i, this)
                ?: throw runtimeError("'${callee.name}' is missing the argument '${names[i]}'", pos)
        }
    }

    private fun isUnit(type: TypeRef) = type is NamedType && type.name == "Unit" && !type.nullable

    /** Calls any function value with already evaluated arguments. Used by the standard library too. */
    fun callValue(callee: ZynCallable, positional: List<Any>, pos: Pos, named: List<Pair<String, Any>> = emptyList()): Any {
        val names = callee.paramNames
        val args = when {
            names != null -> resolveArgs(callee, names, positional, named, pos)
            named.isNotEmpty() -> throw runtimeError("'${callee.name}' doesn't take named arguments", pos)
            else -> positional
        }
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
                // Other names (like the T of a generic function) were checked by the type checker.
                val expected = typeParamCounts[type.name]
                if (expected != null && type.args.isNotEmpty() && type.args.size != expected) {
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
            // A type parameter can stand for a nullable type: Ok(null) is fine for a Result<String?, E>
            value == ZynNull -> type.nullable || !(type.name == "Any" || type.name == "List" || type.name == "Map" ||
                type.name in userTypes || type.name in knownTypes)
            type.name == "Any" -> true
            type.name == "List" -> value is ZynList
            type.name == "Map" -> value is ZynMap
            type.name in userTypes -> (value is ZynRecord && value.shape.typeName == type.name) ||
                (value is ZynObject && value.klass.isSubtypeOf(type.name))
            type.name in knownTypes -> typeName(value) == type.name
            else -> true // a generic type parameter: the type checker made sure it fits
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
        is Variable -> when (val value = env.lookup(expr.name)?.value) {
            null -> throw runtimeError("Unknown variable '${expr.name}'", expr.pos)
            is AmbiguousName -> ambiguous(value, expr.pos)
            else -> value
        }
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
        is MatchExpr -> match(expr)
        is IsExpr -> isCheck(evaluate(expr.value), expr.target, expr.pos)
        is TryExpr -> {
            val result = evaluate(expr.value)
            if (result !is ZynRecord || result.shape.typeName != "Result") {
                throw runtimeError("'try' needs a Result, but got ${typeName(result)}", expr.pos)
            }
            if (result.shape.name == "Err") throw ReturnSignal(result) // pass the error on to the caller
            result.values[0]
        }
        is ThisExpr -> env.findThis()?.thisValue ?: throw runtimeError("'this' can only be used inside a class or extension function", expr.pos)
        is SuperExpr -> {
            val scope = env.findThis()
            val superclass = scope?.ownerClass?.superclass ?: throw runtimeError("'super' needs a superclass", expr.pos)
            SuperValue(scope.thisValue!!, superclass)
        }
    }

    /** `value is String`, `result is Err`, `shape is Shape.Circle` */
    private fun isCheck(value: Any, target: NamedType, pos: Pos): Boolean {
        if (value == ZynNull) return target.nullable
        val parts = target.name.split(".")
        val named = env.lookup(parts[0])?.value
        val variant: Any? = when {
            parts.size == 2 -> getMember(named ?: throw runtimeError("Unknown enum '${parts[0]}'", pos), parts[1], pos)
            named is ZynConstructor && named.shape.isVariant -> named
            named is ZynRecord && named.shape.isVariant -> named
            named is AmbiguousName -> ambiguous(named, pos)
            else -> null
        }
        return when (variant) {
            is ZynConstructor -> value is ZynRecord && value.shape === variant.shape
            is ZynRecord -> value == variant
            else -> matchesType(target.copy(nullable = false), value)
        }
    }

    // ---- match -----------------------------------------------------------

    private fun match(expr: MatchExpr): Any {
        val subject = expr.subject?.let { evaluate(it) } ?: Unit
        for (arm in expr.arms) {
            val scope = Environment(env)
            val matched = if (arm.pattern != null) {
                matchPattern(arm.pattern, subject, scope)
            } else {
                requireBool(evaluate(arm.condition!!), "match", arm.condition.pos)
            }
            if (!matched) continue
            if (arm.guard != null && !requireBool(evaluateIn(scope, arm.guard), "if", arm.guard.pos)) continue
            return executeBlock(arm.body, scope)
        }
        throw runtimeError(
            if (expr.subject != null) "No branch of 'match' matched ${stringify(subject)}. Add a '_ ->' branch"
            else "No branch of 'match' was true. Add a '_ ->' branch",
            expr.pos,
        )
    }

    /** Checks if [value] fits [pattern], defining any names the pattern binds in [scope]. */
    private fun matchPattern(pattern: Pattern, value: Any, scope: Environment): Boolean = when (pattern) {
        is WildcardPattern -> true
        is LiteralPattern -> valuesEqual(value, pattern.value)
        is RangePattern -> {
            val comparable = (value is Number && pattern.start is Number) || (value is Char && pattern.start is Char)
            comparable &&
                compareValues(value, pattern.start, pattern.pos) >= 0 &&
                compareValues(value, pattern.end, pattern.pos).let { if (pattern.inclusive) it <= 0 else it < 0 }
        }
        // Lowercase names bind the value. Uppercase names refer to variants, types or constants.
        is NamePattern -> if (!pattern.name[0].isUpperCase()) bind(pattern, value, scope) else {
            when (val known = env.lookup(pattern.name)?.value) {
                null -> throw runtimeError("Unknown variant or type '${pattern.name}' in pattern", pattern.pos)
                is AmbiguousName -> ambiguous(known, pattern.pos)
                is ZynConstructor -> value is ZynRecord && value.shape === known.shape
                else -> valuesEqual(value, known) // a fieldless variant like Red, or a constant like PI
            }
        }
        is ConstructorPattern -> matchConstructor(pattern, value, scope)
    }

    private fun bind(pattern: NamePattern, value: Any, scope: Environment): Boolean {
        scope.define(pattern.name, value, mutable = false, pattern.pos)
        return true
    }

    private fun matchConstructor(pattern: ConstructorPattern, value: Any, scope: Environment): Boolean {
        var target: Any = env.lookup(pattern.path[0])?.value
            ?: throw runtimeError("Unknown variant or type '${pattern.path[0]}' in pattern", pattern.pos)
        for (name in pattern.path.drop(1)) target = getMember(target, name, pattern.pos)
        val shownName = pattern.path.joinToString(".")

        return when (target) {
            is AmbiguousName -> ambiguous(target, pattern.pos)
            is ZynRecord -> {
                if (!pattern.args.isNullOrEmpty()) throw runtimeError("'$shownName' has no fields to match", pattern.pos)
                value == target
            }
            is ZynConstructor -> {
                if (value !is ZynRecord || value.shape !== target.shape) return false
                val args = pattern.args ?: return true
                val fields = target.shape.fields.size
                if (args.size != fields) {
                    throw runtimeError(
                        "'$shownName' has $fields field${if (fields == 1) "" else "s"}, but the pattern lists ${args.size}",
                        pattern.pos,
                    )
                }
                args.zip(value.values).all { (sub, fieldValue) -> matchPattern(sub, fieldValue, scope) }
            }
            else -> throw runtimeError("'$shownName' is not a data type or enum variant", pattern.pos)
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
        is ZynRecord -> obj.field(name) ?: if (name == "copy") CopyFunction(obj) else null
        is ZynEnumType -> when (name) {
            "entries" -> readOnlyList(obj.variants.values.filter { it is ZynRecord })
            else -> obj.variants[name]
        }
        else -> null
    }

    private fun getMember(obj: Any, name: String, pos: Pos): Any {
        if (obj == ZynNull) {
            throw runtimeError("Cannot use '.$name' on null. Use '?.$name' to get null instead, or '??' for a default", pos)
        }
        if (obj is SuperValue) {
            val (decl, owner) = obj.klass.findMethod(name) ?: throw runtimeError("${obj.klass.name} has no method '$name'", pos)
            return bindMethod(obj.obj, decl, owner)
        }
        if (obj is ZynModule) {
            return obj.env.lookupHere(name)?.value ?: throw runtimeError("'${obj.name}' has nothing named '$name'", pos)
        }
        if (obj is ZynObject) {
            obj.fields[name]?.let { return it.value }
            obj.klass.findMethod(name)?.let { (decl, owner) -> return bindMethod(obj, decl, owner) }
        }
        return property(obj, name)
            ?: findExtension(name, obj)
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

    fun valuesEqual(a: Any, b: Any): Boolean =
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
                // An enum's fields can't be read with a dot, so a call on a variant goes to an extension function
                // even when the variant has a field with that name (as the type checker decided)
                (if (obj is ZynRecord && obj.shape.isVariant) findExtension(c.name, obj) else null)
                    ?: getMember(obj, c.name, c.pos)
            }
            else -> evaluate(c)
        }
        if (callee is AmbiguousName) ambiguous(callee, expr.callee.pos)
        if (callee !is ZynCallable) throw runtimeError("A ${typeName(callee)} is not a function", expr.pos)
        val args = expr.args.map { evaluate(it) }
        val named = expr.named.map { (name, value) -> name to evaluate(value) }
        return callValue(callee, args, expr.pos, named)
    }
}
