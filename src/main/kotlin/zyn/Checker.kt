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

/** A class or interface. */
class ClassInfo(val name: String, val typeParams: List<String>, val decl: ClassDecl, val declScope: Scope) {
    var superclass: SimpleType? = null
    var interfaces: List<SimpleType> = emptyList()
    val properties = LinkedHashMap<String, PropInfo>()
    val methods = LinkedHashMap<String, MethodInfo>()
    var ctorSig: Sig? = null
    val isInterface get() = decl.isInterface
    fun type() = SimpleType(name, typeParams.map { ParamType(it) })

    /** The scope methods run in: `this` is an object of this class. */
    val classScope = Scope(declScope).also {
        it.typeParams += typeParams
        it.thisType = type()
        it.classInfo = this
    }
}

/** A property. Its type comes from the annotation, or is inferred from [init] when first needed. */
class PropInfo(val name: String, val mutable: Boolean, val init: Expr?, var type: Type?) {
    var inferring = false
}

class MethodInfo(val sym: FnSym, val owner: ClassInfo) {
    val decl get() = sym.decl
}

// ---- Names in scope ------------------------------------------------------

sealed class Sym

/**
 * A variable or parameter. [origin] is the original variable when this one is a narrowed copy (after
 * `if x != null`). [warnAs] says which warning applies if it's never used (null: no warning).
 */
class VarSym(
    val type: Type,
    val mutable: Boolean,
    val declaredType: Boolean,
    val origin: VarSym? = null,
    val warnAs: UnusedKind? = null,
    val name: String = "",
    val pos: Pos? = null,
) : Sym() {
    var used = false
        set(value) { field = value; origin?.used = value }
    var assigned = false
        set(value) { field = value; origin?.assigned = value }
}

enum class UnusedKind { VARIABLE, LOOP, PATTERN }

class FnSym(val decl: FnDecl, val declScope: Scope) : Sym() {
    var sig: Sig? = null
    var inferring = false
    var bodyChecked = false
}

class ConstructorSym(val sig: Sig, val data: DataInfo?, val variant: VariantInfo?, val klass: ClassInfo? = null) : Sym()
class InterfaceSym(val info: ClassInfo) : Sym()

/** Extension functions sharing a name, like `fn String.shout()` and `fn Int.shout()`. */
class ExtensionSym(val functions: MutableList<FnSym>) : Sym()
class UnitVariantSym(val variant: VariantInfo) : Sym()
class EnumTypeSym(val info: EnumInfo) : Sym()
class AmbiguousSym(val name: String, val owners: List<String>) : Sym()
class BuiltinSym(val sigs: List<Sig>) : Sym()

/** `import geometry`: the module itself, used as geometry.distance(...). */
class ModuleSym(val name: String, val scope: Scope) : Sym()

/** `jimport java.util.UUID`: a Java class, used to create objects (UUID(...)) and for static members (UUID.randomUUID()). */
class JavaClassSym(val c: Class<*>) : Sym()

enum class JavaCallKind { STATIC, INSTANCE, CONSTRUCTOR, SUPER }

/** A call to Java, for the compiler: the method or constructor, and the Java class it's called on. */
class JavaCall(val target: java.lang.reflect.Executable, val kind: JavaCallKind, val owner: Class<*>)

/** An annotation, checked: its class and element values (Long, Double, Boolean, Char, String, JavaEnumConstant, or lists of them). */
class ResolvedAnnotation(val c: Class<*>, val values: List<Pair<String, Any>>, val element: java.lang.reflect.Method?)

class JavaEnumConstant(val c: Class<*>, val name: String)

class Scope(val parent: Scope?) {
    val symbols = mutableMapOf<String, Sym>()
    val types = mutableMapOf<String, Any>() // DataInfo or EnumInfo
    val typeParams = mutableSetOf<String>()
    val pendingFunctions = mutableListOf<FnSym>()
    val pendingClasses = mutableListOf<ClassInfo>()
    val pendingTests = mutableListOf<TestDecl>()

    /** The top level of a file. Variables there aren't warned about, since other files may import them. */
    var fileLevel = false

    /** Inside a method or extension function: the type of `this`, whose members can be used by name. */
    var thisType: Type? = null
    var classInfo: ClassInfo? = null

    fun lookup(name: String): Sym? = symbols[name] ?: parent?.lookup(name)
    fun lookupType(name: String): Any? = types[name] ?: parent?.lookupType(name)
    /**
     * The Zyn type (data, enum or class) a checked type's name means. Unlike [lookupType], a Java class imported
     * under the same name doesn't hide it: checked Java types have their full name, like java.lang.StringBuilder.
     */
    fun lookupZynType(name: String): Any? = types[name]?.takeIf { it is DataInfo || it is EnumInfo || it is ClassInfo } ?: parent?.lookupZynType(name)
    fun isTypeParam(name: String): Boolean = name in typeParams || parent?.isTypeParam(name) == true
}

/** A narrowed type for a name, from a check like `x != null`. */
private data class Fact(val name: String, val type: Type, val original: VarSym? = null)

private class Facts(val whenTrue: List<Fact>, val whenFalse: List<Fact>)

/** The function being checked. [inferring]: its return type is being worked out from its body. */
private class FnContext(val name: String, val returnType: Type, val isLambda: Boolean = false, val inferring: Boolean = false)

/** What a name refers to: a symbol, or a member of `this`. */
private sealed class Resolved
private class SymRef(val sym: Sym) : Resolved()
private class MemberRef(val thisType: Type, val name: String) : Resolved()

class Checker(private val loader: ModuleLoader = ModuleLoader(null)) {
    private val u = Unifier()
    private var errors = mutableListOf<ZynError>()

    /** Things that are probably mistakes but don't stop the program, like unused variables. */
    val warnings = mutableListOf<ZynError>()
    private val builtins = Scope(null)
    private var scope = Scope(builtins)
    private val fnStack = ArrayDeque<FnContext>()
    private val methods = mutableMapOf<String, MutableList<Sig>>()

    /** If-expressions whose then-branch never finishes (return, break, ...), for narrowing after them. */
    private val divergingThen = HashSet<IfExpr>()

    /** Checks a program. Returns the errors found, sorted by position. */
    private var preludeScope = Scope(builtins)
    private val moduleScopes = mutableMapOf<String, Scope>()

    // ---- For editors (the language server) ----

    /** Where each name used is declared: Variable, Get or Call → the declaration's position. */
    val definitions = java.util.IdentityHashMap<Any, Pos>()
    /** The type of each fn, lambda and constructor parameter. */
    val paramTypes = java.util.IdentityHashMap<Param, Type>()

    /** Where each enum variant is declared. */
    private val variantDecls = java.util.IdentityHashMap<VariantInfo, Pos>()

    /** Where a data type, enum or class is declared. */
    private fun typeDeclPos(info: Any?): Pos? = when (info) {
        is ClassInfo -> info.decl.pos
        null -> null
        else -> declInfos.entries.firstOrNull { it.value === info }?.key?.pos
    }

    /** Where a symbol is declared, if it's in Zyn code. */
    private fun declPos(sym: Sym?): Pos? = when (sym) {
        is VarSym -> generateSequence(sym) { it.origin }.last().pos
        is FnSym -> sym.decl.pos
        is ConstructorSym -> sym.klass?.decl?.pos ?: sym.variant?.let { variantDecls[it] } ?: typeDeclPos(sym.data)
        is InterfaceSym -> sym.info.decl.pos
        is EnumTypeSym -> typeDeclPos(sym.info)
        is UnitVariantSym -> variantDecls[sym.variant]
        is ExtensionSym -> sym.functions.singleOrNull()?.decl?.pos
        else -> null
    }

    /** Where property or method [name] of class type [t] is declared. */
    private fun memberPos(t: Type, name: String): Pos? {
        val n = norm(nonNull(t)) as? SimpleType ?: return null
        findMethod(n, name)?.let { return it.first.decl.pos }
        // A data type's field
        zynType(n.name)?.takeIf { it is DataInfo }?.let { info ->
            (declInfos.entries.firstOrNull { it.value === info }?.key as? DataDecl)?.fields?.firstOrNull { it.name == name }?.let { return it.pos }
        }
        var info = classInfoOf(n)
        while (info != null) {
            info.decl.params.firstOrNull { it.property && it.param.name == name }?.let { return it.param.pos }
            info.decl.members.firstOrNull { it is LetStmt && it.name == name }?.let { return it.pos }
            info = info.superclass?.let { classInfoOf(it) }
        }
        return null
    }

    /** The members of a type (properties, methods, extension functions, Java members), for completion. */
    fun membersOf(t: Type): Set<String> = memberNames(t)

    /** The type of property [name] of [t], or null if it isn't a property. */
    fun propertyOf(t: Type, name: String): Type? = quietProperty(t, name)

    /**
     * For completion: when a variable whose name [probe] accepts is checked (the marker at the cursor), what's
     * visible there is kept in [probedScope] (name → symbol, the nearest first) and [probedThis] (the type of
     * `this`, whose members are visible too).
     */
    var probe: ((String) -> Boolean)? = null

    /** For editors' quick fixes: a match's missing cases as patterns ("Circle", "null"), by the match's position. */
    val missingCases = HashMap<Pos, List<String>>()
    /** For editors' quick fixes: the methods a class must still implement, as declarations, by the class's position. */
    val missingMembers = HashMap<Pos, MutableList<String>>()
    var probedScope: Map<String, Sym>? = null
    var probedThis: Type? = null

    /** The names [builtins] defines (println, List, ...), which auto-import must never hide. */
    fun builtinNames(): Set<String> = builtins.symbols.keys + builtinTypes + genericBuiltins.keys

    /** The built-in functions called without a receiver (println, sqrt, listOf, ...), for completion. */
    fun builtinFunctions(): List<Sig> = builtins.symbols.values.filterIsInstance<BuiltinSym>().flatMap { it.sigs }.filter { it.receiver == null }

    /**
     * A member offered by completion: a property with its [type], or a method with its signatures ([sigs] for
     * Zyn and built-in ones, [java] for Java's).
     */
    class MemberInfo(val name: String, val type: Type?, val sigs: List<Sig> = emptyList(), val java: List<java.lang.reflect.Method> = emptyList()) {
        val isProperty get() = type != null
    }

    /** Everything that can follow `value.` for a value of type [t]: properties (Java getters as well) and methods. */
    fun memberDetails(t: Type): List<MemberInfo> {
        val n = norm(nonNull(t)) as? SimpleType ?: return emptyList()
        val names = LinkedHashSet(memberNames(n))
        // Java getters read like properties: getServer() is also `server`, isOp() is `isOp`
        if (JavaInterop.isJava(n) || javaSupers(n).isNotEmpty()) {
            for (js in javaSupers(n)) {
                val c = loader.java.find(js.name) ?: continue
                for (m in JavaInterop.reflect(c) { c.methods.toList() }) {
                    if (m.parameterCount != 0 || java.lang.reflect.Modifier.isStatic(m.modifiers) || m.returnType == Void.TYPE) continue
                    val prop = when {
                        m.name.length > 3 && m.name.startsWith("get") && m.name[3].isUpperCase() -> m.name.substring(3).replaceFirstChar { it.lowercaseChar() }
                        m.name.length > 2 && m.name.startsWith("is") && m.name[2].isUpperCase() && m.returnType == Boolean::class.javaPrimitiveType -> m.name
                        else -> null
                    }
                    if (prop != null && prop != "class") names += prop
                }
            }
        }
        val noise = setOf("wait", "notify", "notifyAll", "getClass")
        return names.filter { it !in noise && !it.contains('$') }.map { name ->
            val property = quietProperty(n, name)
            if (property != null) return@map MemberInfo(name, property)
            val sigs = mutableListOf<Sig>()
            findMethod(n, name)?.first?.let { sigs += sigOf(it.sym) }
            methods[name]?.filter { receiverFits(n, it.receiver!!, it) }?.let { sigs += it }
            var s: Scope? = scope
            while (s != null) {
                (s.symbols[name] as? ExtensionSym)?.functions?.map { sigOf(it) }?.filter { sig -> sig.receiver?.let { receiverFits(n, it, sig) } == true }?.let { sigs += it }
                s = s.parent
            }
            (zynType(n.name) as? DataInfo)?.let { d ->
                if (name == "copy") sigs += Sig("copy", emptyList(), null, d.fields.map { SigParam(it.first, it.second, true) }, n, SigKind.METHOD)
            }
            MemberInfo(name, null, sigs, javaMethods(n, name))
        }
    }

    /** Where the type of a value of type [t] is declared (for "go to type definition"), if it's a Zyn type. */
    fun typeDeclaration(t: Type): Pos? {
        val n = norm(nonNull(t)) as? SimpleType ?: return null
        return typeDeclPos(zynType(n.name))
    }

    /**
     * The patterns a `match` on a [t] needs, one per case: an enum's variants (with their fields named, like
     * `Circle(radius)`), or true and false. Null for types whose values can't all be listed.
     */
    fun matchCases(t: Type): List<String>? {
        val n = norm(t) as? SimpleType ?: return null
        if (n.name == "Bool") return listOf("true", "false")
        val info = zynType(n.name) as? EnumInfo ?: return null
        return info.variants.map { v -> if (v.fields == null) v.name else "${v.name}(${v.fields.joinToString(", ") { it.first }})" }
    }

    /**
     * What can follow `Name.` when Name is an enum (its variants), a module (its declarations) or a Java class
     * (its static members). Null when [name] is none of these.
     */
    fun staticMembers(name: String): List<MemberInfo>? = when (val sym = scope.lookup(name)) {
        is EnumTypeSym -> sym.info.variants.map { v ->
            if (v.fields == null) MemberInfo(v.name, v.enum.type()) else MemberInfo(v.name, null, listOf(variantSig(v)))
        } + MemberInfo("entries", Types.list(sym.info.type()))
        is ModuleSym -> sym.scope.symbols.mapNotNull { (n, s) ->
            when (s) {
                is VarSym -> MemberInfo(n, s.type)
                is FnSym -> MemberInfo(n, null, listOf(sigOf(s)))
                is ConstructorSym -> MemberInfo(n, null, listOf(s.sig))
                is ExtensionSym, is BuiltinSym -> null
                else -> null
            }
        }
        is JavaClassSym -> {
            val c = sym.c
            val fields = JavaInterop.reflect(c) { c.fields.filter { java.lang.reflect.Modifier.isStatic(it.modifiers) } }
                .map { MemberInfo(it.name, JavaInterop.type(it.genericType, emptyMap())) }
            val ms = JavaInterop.reflect(c) { c.methods.filter { java.lang.reflect.Modifier.isStatic(it.modifiers) } }
            fields + ms.groupBy { it.name }.map { (n, list) -> MemberInfo(n, null, java = list) }
        }
        else -> null
    }

    // ---- For the compilers: Java ----

    /** True if the program uses Java classes (then it needs the JVM). */
    var usesJava = false
    val javaCalls = java.util.IdentityHashMap<Call, JavaCall>()
    /** Java fields read or set: Get, Variable (a field of `this`) or AssignStmt → the field. */
    val javaFields = java.util.IdentityHashMap<Any, java.lang.reflect.Field>()
    /** Java getters read like properties: event.player → getPlayer(), player.isOp → isOp(). Get or Variable → the getter. */
    val javaGetters = java.util.IdentityHashMap<Any, java.lang.reflect.Method>()
    /** Java setters set like properties: date.time = 0 → setTime(0). AssignStmt → the setter, and for `+=` the getter. */
    val javaSetters = java.util.IdentityHashMap<AssignStmt, Pair<java.lang.reflect.Method, java.lang.reflect.Method?>>()
    /** Lambdas and function values passed where Java wants an interface like Runnable → that interface. */
    val samConversions = java.util.IdentityHashMap<Expr, Class<*>>()
    /** Zyn classes extending Java classes → the superclass constructor they call. */
    val javaSuperCtors = java.util.IdentityHashMap<ClassInfo, JavaCall>()
    /** Methods overriding Java methods → the Java method (its JVM signature must be kept). */
    val javaOverrides = java.util.IdentityHashMap<MethodInfo, java.lang.reflect.Method>()
    /** Annotations of FnDecl, ClassDecl and LetStmt declarations. */
    val annotationsOf = java.util.IdentityHashMap<Any, List<ResolvedAnnotation>>()

    // ---- For the compilers: which file things come from ----

    /** The file being checked: "" for the main file, PRELUDE_FILE, or a module's file like "utils/text.zyn". */
    private var currentFile = ""

    /** Top-level fns and let/vars (FnDecl / LetStmt) → the file they're in. */
    val topFile = java.util.IdentityHashMap<Any, String>()

    /** Variables, module members (geometry.origin) and assignments that mean a top-level let/var or fn → its LetStmt or FnDecl. */
    val topRefs = java.util.IdentityHashMap<Any, Any>()
    private val varDecls = java.util.IdentityHashMap<VarSym, LetStmt>()

    /** Every data type, enum and class in the program, from any file. Type names are unique across files. */
    private val allTypes = mutableMapOf<String, Any>()

    private val typeFiles = mutableMapOf<String, String>()

    /** Each data and enum declaration → its DataInfo / EnumInfo (names can repeat: a program can have its own Result). */
    val declInfos = java.util.IdentityHashMap<Stmt, Any>()

    /** Type names declared in more than one file (the compilers can't tell those apart yet). */
    val duplicateTypes = mutableSetOf<String>()

    /** Imported files in the order they first run (the order the interpreter runs them in). */
    val moduleOrder = mutableListOf<Module>()

    /** Each file's imports: "" (the main file) or a module's file → the files it imports, in order. */
    val importsOf = mutableMapOf<String, MutableList<String>>()

    private fun isTopLevel() = scope.fileLevel || scope === preludeScope

    private fun recordRef(node: Any, sym: Sym?) {
        when (sym) {
            is VarSym -> varDecls[generateSequence(sym) { it.origin }.last()]?.let { topRefs[node] = it }
            is FnSym -> if (topFile.containsKey(sym.decl)) topRefs[node] = sym.decl
            else -> {}
        }
    }
    private val modulesBeingChecked = mutableListOf<String>()

    // ---- REPL sessions: each entry is checked in a new scope on top of the previous ones ----

    fun startSession(prelude: List<Stmt>) {
        u.supertypes = { t -> supertypesOf(t) + builtinJavaSupers(t) }
        loadBuiltins()
        preludeScope = Scope(builtins)
        scope = preludeScope
        checkStatements(prelude, expected = null, used = false)
        scope = Scope(preludeScope).also { it.fileLevel = true }
    }

    /**
     * Checks one REPL entry. Returns its errors (the entry is then forgotten) and the type of its
     * last expression, so the REPL can show the value.
     */
    fun checkEntry(statements: List<Stmt>): Pair<List<ZynError>, Type?> {
        errors = mutableListOf()
        warnings.clear()
        val previous = scope
        val entry = Scope(previous).also { it.fileLevel = true }
        scope = entry
        val last = statements.lastOrNull()
        val showValue = last is ExprStmt && last.expr !is IfExpr && last.expr !is MatchExpr
        val type = checkStatements(statements, expected = null, used = showValue)
        if (errors.isNotEmpty()) {
            scope = previous
            return errors.sortedWith(compareBy({ it.pos?.line ?: 0 }, { it.pos?.col ?: 0 })) to null
        }
        return emptyList<ZynError>() to (if (showValue) type else null)
    }

    /** Forgets the last entry, e.g. because it failed while running. */
    fun forgetEntry() {
        scope = scope.parent ?: scope
    }

    fun check(program: List<Stmt>, prelude: List<Stmt> = emptyList()): List<ZynError> {
        u.supertypes = { t -> supertypesOf(t) + builtinJavaSupers(t) }
        loadBuiltins()
        // The prelude (Result, toInt, ...) gets its own scope between the built-ins and the program
        preludeScope = Scope(builtins)
        scope = preludeScope
        currentFile = PRELUDE_FILE
        checkStatements(prelude, expected = null, used = false)
        currentFile = ""
        scope = Scope(preludeScope).also { it.fileLevel = true }
        checkStatements(program, expected = null, used = false)
        checkMain(program)
        return errors
            .distinctBy { Triple(it.pos, it.message, it.kind) }
            .sortedWith(compareBy({ it.pos?.line ?: 0 }, { it.pos?.col ?: 0 }))
    }

    /** fn main() or fn main(args: List<String>): the command-line arguments are the only thing main can take. */
    private fun checkMain(program: List<Stmt>) {
        val main = program.filterIsInstance<FnDecl>().firstOrNull { it.name == "main" && it.receiver == null } ?: return
        val sig = fnSigs[main] ?: return
        val ok = when (sig.params.size) {
            0 -> true
            1 -> u.same(sig.params[0].type, Types.list(Types.STRING)) && !main.params[0].vararg
            else -> false
        }
        if (!ok) error("main() takes no parameters, or the command-line arguments: fn main(args: List<String>)", main.pos)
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
                builtinSigSet += sig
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
            else -> when (val info = scope.lookupType(name).also { info -> typeDeclPos(info)?.let { definitions[ref] = it } }) {
                is DataInfo -> if (info.typeParams.isEmpty()) noArgs(name, args, ref) else
                    expectArgs(info.typeParams.size, "$name<${info.typeParams.joinToString(", ") { "Int" }}>")
                is EnumInfo -> if (info.typeParams.isEmpty()) noArgs(name, args, ref) else
                    expectArgs(info.typeParams.size, "$name<${info.typeParams.joinToString(", ") { "Int" }}>")
                is ClassInfo -> if (info.typeParams.isEmpty()) noArgs(name, args, ref) else
                    expectArgs(info.typeParams.size, "$name<${info.typeParams.joinToString(", ") { "Int" }}>")
                is Class<*> -> javaTypeNamed(info, args, ref)
                else -> {
                    error("Unknown type '$name'${didYouMean(name, typeNames())}", ref.pos)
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
                        scope = Scope(scope).also { it.fileLevel = scope.fileLevel }
                        for (f in facts) scope.symbols[f.name] = narrowed(f)
                    }
                }
            }
            // Function and class bodies are checked last, so they can use everything declared around them.
            for (fn in base.pendingFunctions) checkFunctionBody(fn)
            for (info in base.pendingClasses) checkClass(info)
            for (test in base.pendingTests) checkBlock(test.body, null, used = false)

            var s: Scope? = scope
            while (s != null) {
                warnUnused(s)
                if (s === base) break
                s = s.parent
            }
        } finally {
            scope = base
        }
        return when {
            diverges -> Types.NOTHING
            used && statements.lastOrNull() is ExprStmt -> result
            else -> Types.UNIT
        }
    }

    private fun warn(message: String, pos: Pos) {
        warnings += ZynError("Warning", message, pos)
    }

    /** Warns about variables in [s] that are never used, or never changed. */
    private fun warnUnused(s: Scope) {
        if (s.fileLevel) return
        for (sym in s.symbols.values) {
            if (sym !is VarSym || sym.warnAs == null || sym.origin != null || sym.name.startsWith("_")) continue
            val pos = sym.pos ?: continue
            when {
                !sym.used -> when (sym.warnAs) {
                    UnusedKind.VARIABLE -> warn("'${sym.name}' is never used", pos)
                    UnusedKind.LOOP -> warn("The loop variable '${sym.name}' is never used. Name it _ if you don't need it", pos)
                    UnusedKind.PATTERN -> warn("'${sym.name}' is never used. Use _ in the pattern if you don't need it", pos)
                }
                sym.mutable && !sym.assigned && sym.warnAs == UnusedKind.VARIABLE ->
                    warn("'${sym.name}' never changes, so it can be 'let' instead of 'var'", pos)
            }
        }
    }

    private fun narrowed(f: Fact): VarSym {
        val original = f.original
        return VarSym(f.type, mutable = false, declaredType = false, origin = original)
    }

    private fun checkBlock(block: Block, expected: Type?, used: Boolean, newScope: Scope = Scope(scope)): Type =
        inScope(newScope) { checkStatements(block.statements, expected, used) }

    /** Defines the types and functions declared in a block, so they can be used before their line. */
    private fun hoist(statements: List<Stmt>) {
        for (stmt in statements) if (stmt is ImportStmt) importModule(stmt)
        scope.pendingTests += statements.filterIsInstance<TestDecl>()

        val dataDecls = statements.filterIsInstance<DataDecl>()
        val enumDecls = statements.filterIsInstance<EnumDecl>()
        val infos = mutableListOf<Pair<Stmt, Any>>()

        for (d in dataDecls) registerType(d.name, d.pos, DataInfo(d.name, d.typeParams.map { it.name }))?.let { infos += d to it; declInfos[d] = it }
        for (e in enumDecls) registerType(e.name, e.pos, EnumInfo(e.name, e.typeParams.map { it.name }))?.let { infos += e to it; declInfos[e] = it }
        val classes = statements.filterIsInstance<ClassDecl>().mapNotNull { c ->
            (registerType(c.name, c.pos, ClassInfo(c.name, c.typeParams.map { it.name }, c, scope)) as ClassInfo?)?.also { declInfos[c] = it }
        }

        for (stmt in statements.filterIsInstance<FnDecl>()) {
            val existing = scope.symbols[stmt.name]
            val sym = FnSym(stmt, scope)
            if (isTopLevel()) topFile[stmt] = currentFile
            if (stmt.receiver != null) {
                when (existing) {
                    null -> scope.symbols[stmt.name] = ExtensionSym(mutableListOf(sym))
                    is ExtensionSym -> existing.functions += sym
                    else -> { error("'${stmt.name}' is already defined", stmt.pos); continue }
                }
            } else {
                if (existing != null) {
                    error("'${stmt.name}' is already defined", stmt.pos)
                    continue
                }
                scope.symbols[stmt.name] = sym
            }
            scope.pendingFunctions += sym
        }

        for ((decl, info) in infos) {
            when (decl) {
                is DataDecl -> defineData(decl, info as DataInfo)
                is EnumDecl -> defineEnum(decl, info as EnumInfo)
                else -> {}
            }
        }
        for (info in classes) defineClass(info)
        checkInheritanceCycles(classes)
        for (stmt in statements) {
            when (stmt) {
                is FnDecl -> checkAnnotations(stmt, stmt.annotations, java.lang.annotation.ElementType.METHOD)
                is LetStmt -> checkAnnotations(stmt, stmt.annotations, java.lang.annotation.ElementType.FIELD)
                else -> {}
            }
        }
    }

    /** Every name that can be used here: variables, functions, types, and members of `this`. */
    private fun visibleNames(): Set<String> {
        val names = mutableSetOf<String>()
        var s: Scope? = scope
        while (s != null) {
            names += s.symbols.keys
            s.thisType?.let { names += memberNames(it) }
            s = s.parent
        }
        return names
    }

    private fun typeNames(): Set<String> {
        val names = mutableSetOf<String>()
        names += builtinTypes
        names += genericBuiltins.keys
        var s: Scope? = scope
        while (s != null) {
            names += s.types.keys
            names += s.typeParams
            s = s.parent
        }
        return names
    }

    /** The properties and methods a value of type [t] has. */
    private fun memberNames(t: Type): Set<String> {
        val n = norm(nonNull(t)) as? SimpleType ?: return emptySet()
        val names = mutableSetOf<String>()
        val info = classInfoOf(n)
        if (info != null) {
            names += info.properties.keys
            names += info.methods.keys
            supertypesOf(n).forEach { names += memberNames(it) }
            return names
        }
        if (JavaInterop.isJava(n)) loader.java.find(n.name)?.let { names += JavaInterop.memberNames(it) }
        names += when (n.name) {
            "String" -> listOf("length", "indices")
            "List", "MutableList" -> listOf("size", "indices")
            "Map", "MutableMap" -> listOf("size", "keys", "values")
            "Char" -> listOf("code")
            else -> emptyList()
        }
        (zynType(n.name) as? DataInfo)?.let { d -> names += d.fields.map { it.first }; names += "copy" }
        for ((name, sigs) in methods) if (sigs.any { receiverFits(n, it.receiver!!, it) }) names += name
        var s: Scope? = scope
        while (s != null) {
            for ((name, sym) in s.symbols) {
                if (sym is ExtensionSym && sym.functions.any { f -> sigOf(f).receiver?.let { receiverFits(n, it, sigOf(f)) } == true }) names += name
            }
            s = s.parent
        }
        return names
    }

    // ---- Modules -------------------------------------------------------------

    /** Checks an imported file (once) and brings the names asked for into the current scope. */
    private fun importModule(stmt: ImportStmt) {
        if (stmt.java) return importJava(stmt)
        if (!loader.exists(stmt.path)) {
            val classes = stmt.names?.map { stmt.path + it.first } ?: listOf(stmt.path)
            if (classes.any { loader.java.find(it.joinToString(".")) != null }) {
                val what = if (stmt.names == null) "a Java class" else "a Java package"
                error("'${stmt.path.joinToString(".")}' is $what: use jimport ${importText(stmt)}", stmt.pos)
                return importJava(stmt)
            }
        }
        val module = try {
            loader.load(stmt.path, stmt.pos)
        } catch (e: ZynError) {
            errors += e
            return
        }
        val moduleScope = moduleScopes[module.file] ?: run {
            if (module.file in modulesBeingChecked) {
                val cycle = (modulesBeingChecked.dropWhile { it != module.file } + module.file).joinToString(" -> ")
                error("These files import each other in a circle: $cycle", stmt.pos)
                return
            }
            modulesBeingChecked += module.file
            val s = Scope(preludeScope).also { it.fileLevel = true }
            val savedFns = fnStack.toList()
            fnStack.clear()
            val savedFile = currentFile
            currentFile = module.file
            inScope(s) { checkStatements(module.program, null, used = false) }
            currentFile = savedFile
            fnStack.addAll(savedFns)
            modulesBeingChecked.removeLast()
            moduleScopes[module.file] = s
            moduleOrder += module
            s
        }
        importsOf.getOrPut(currentFile) { mutableListOf() }.let { if (module.file !in it) it += module.file }

        val names = stmt.names
        if (names == null) {
            defineSymbol(scope, stmt.path.last(), ModuleSym(module.name, moduleScope), stmt.pos)
            return
        }
        for ((name, pos) in names) {
            val type = moduleScope.types[name]
            val sym = moduleScope.symbols[name]
            if (type == null && sym == null) {
                error("'${module.name}' has nothing named '$name'${didYouMean(name, moduleScope.symbols.keys + moduleScope.types.keys)}", pos)
                continue
            }
            if (type != null) {
                if (scope.types.containsKey(name)) error("The type '$name' is already defined", pos) else scope.types[name] = type
            }
            if (sym != null) defineSymbol(scope, name, sym, pos)
            // Importing an enum brings its variants too, so they can be used without the enum's name
            if (type is EnumInfo) {
                for (v in type.variants) {
                    val vSym = moduleScope.symbols[v.name] ?: continue
                    when (val existing = scope.symbols[v.name]) {
                        null -> scope.symbols[v.name] = vSym
                        is AmbiguousSym -> scope.symbols[v.name] = AmbiguousSym(v.name, existing.owners + type.name)
                        else -> scope.symbols[v.name] = AmbiguousSym(v.name, listOfNotNull(variantOwnerName(existing), type.name))
                    }
                }
            }
        }
    }

    private fun variantOwnerName(sym: Sym): String? = when (sym) {
        is UnitVariantSym -> sym.variant.enum.name
        is ConstructorSym -> sym.variant?.enum?.name
        else -> null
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
        // A program may declare its own Result: it hides the prelude's
        when (typeFiles[name]) {
            null, PRELUDE_FILE -> { allTypes[name] = info; typeFiles[name] = currentFile }
            else -> duplicateTypes += name
        }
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
            info.variants = decl.variants.map { v -> VariantInfo(info, v.name, v.fields?.let(::fieldsOf)).also { variantDecls[it] = v.pos } }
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
            is FnDecl, is DataDecl, is EnumDecl, is ClassDecl, is ImportStmt, is TestDecl -> {} // handled by hoist
            is InitBlock -> {} // checked with its class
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
        letTypes[stmt] = type
        val varSym = VarSym(type, stmt.mutable, declared != null, warnAs = UnusedKind.VARIABLE, name = stmt.name, pos = stmt.pos)
        scope.symbols[stmt.name] = varSym
        if (isTopLevel()) {
            varDecls[varSym] = stmt
            topFile[stmt] = currentFile
        }
    }

    private fun showValue(t: Type) = if (norm(t) == Types.NULL) "null" else show(t)

    private fun checkAssign(stmt: AssignStmt) {
        when (val target = stmt.target) {
            is Get -> {
                val objType = if (target.obj is SuperExpr) ErrorType else checkExpr(target.obj)
                assignProperty(objType, target.name, stmt, target.pos)
            }
            is Variable -> {
                val resolved = resolve(target.name)
                if (resolved is MemberRef) {
                    implicitThis[stmt] = resolved.thisType
                    memberPos(resolved.thisType, target.name)?.let { definitions[target] = it }
                    quietProperty(resolved.thisType, target.name)?.let { exprTypes[target] = it }
                    assignProperty(resolved.thisType, target.name, stmt, target.pos)
                    return
                }
                when (val sym = (resolved as SymRef?)?.sym) {
                    null -> {
                        error("Unknown variable '${target.name}'${didYouMean(target.name, visibleNames())}", target.pos)
                        checkExpr(stmt.value)
                    }
                    is VarSym -> {
                        recordRef(stmt, sym)
                        declPos(sym)?.let { definitions[target] = it }
                        exprTypes[target] = sym.type
                        sym.assigned = true
                        if (stmt.op.type != EQ) sym.used = true // x += 1 reads x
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

    private fun assignProperty(objType: Type, name: String, stmt: AssignStmt, pos: Pos) {
        val o = norm(objType)
        if (o is ErrorType) { checkExpr(stmt.value); return }
        if (o is NullableType) {
            error("Cannot set '.$name' on a ${show(o)}, which might be null. Check it with 'if x != null' first", pos)
            checkExpr(stmt.value)
            return
        }
        if (isData(o)) {
            error("Fields of data types can't be changed. Use copy($name = ...) to make a changed copy", pos)
            checkExpr(stmt.value)
            return
        }
        val found = (o as? SimpleType)?.let { findProperty(it, name) }
        if (found == null && o is SimpleType) {
            javaFieldOf(o, name)?.let { f ->
                javaFields[stmt] = f
                if (java.lang.reflect.Modifier.isFinal(f.modifiers)) error("'$name' is final in Java, so it can't be changed", pos)
                val type = javaFieldType(o, name)!!
                val newType = assignedType(stmt, type)
                if (!u.assignable(newType, type)) error("'$name' has type ${show(type)}, so it can't hold ${showValue(newType)}", stmt.value.pos)
                return
            }
        }
        if (found == null && o is SimpleType) {
            javaSetterOf(o, name)?.let { m ->
                val getter = javaGetterOf(o, name)
                if (stmt.op.type != EQ && getter == null) {
                    error("'$name' can be set (with ${m.name}), but not read, so '${stmt.op.text}' can't be used on it", pos)
                    checkExpr(stmt.value)
                    return
                }
                javaSetters[stmt] = m to getter
                usesJava = true
                val type = JavaInterop.paramType(m, 0, varsFor(o, m.declaringClass), vararg = false)
                val newType = assignedType(stmt, if (getter != null) javaFieldType(o, name) ?: type else type)
                if (!u.assignable(newType, type)) error("'$name' takes ${show(type)}, so it can't be set to ${showValue(newType)}", stmt.value.pos)
                return
            }
        }
        if (found == null) {
            error("${show(o)} has no property '$name'", pos)
            checkExpr(stmt.value)
            return
        }
        val (prop, type) = found
        if (!prop.mutable) error("Cannot change '$name' because it was declared with 'let'. Use 'var' if it needs to change", pos)
        val newType = assignedType(stmt, type)
        if (!u.assignable(newType, type)) error("'$name' has type ${show(type)}, so it can't hold ${showValue(newType)}", stmt.value.pos)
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
        forTypes[stmt] = types
        val loopScope = Scope(scope)
        stmt.names.zip(types).forEach { (n, type) ->
            loopScope.symbols[n] = VarSym(type, mutable = false, declaredType = false, warnAs = UnusedKind.LOOP, name = n, pos = stmt.pos)
        }
        checkBlock(stmt.body, null, used = false, newScope = loopScope)
        warnUnused(loopScope)
    }

    // ---- Functions -----------------------------------------------------------

    private fun sigOf(sym: FnSym): Sig {
        sym.sig?.let { return it }
        val decl = sym.decl
        return inScope(sym.declScope) {
            withTypeParams(decl.typeParams.map { it.name }) {
                val params = decl.params.map { SigParam(it.name, resolveType(it.type!!), it.default != null) }
                val receiver = decl.receiver?.let { resolveType(it) }
                val kind = if (receiver != null) SigKind.METHOD else SigKind.FUNCTION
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
                        val partial = Sig(decl.name, decl.typeParams, receiver, params, ErrorType, kind)
                        sym.sig = partial
                        val t = checkFunctionBodyWith(sym, partial, inferred = true)
                        sym.inferring = false
                        sym.sig = null
                        t
                    }
                }
                val sig = Sig(decl.name, decl.typeParams, receiver, params, ret, kind)
                sym.sig = sig
                fnSigs[decl] = sig
                sig
            }
        }
    }

    private fun checkFunctionBody(sym: FnSym) {
        if (sym.decl.isAbstract) {
            sym.bodyChecked = true
            sigOf(sym)
            return
        }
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
        if (sig.receiver != null) bodyScope.thisType = sig.receiver // an extension function
        return inScope(bodyScope) {
            for ((p, sp) in decl.params.zip(sig.params)) {
                p.default?.let { d ->
                    val t = checkExpr(d, sp.type)
                    if (!u.assignable(t, sp.type)) error("The default for '${p.name}' must be ${show(sp.type)}, but got ${show(t)}", d.pos)
                }
                scope.symbols[p.name] = VarSym(sp.type, mutable = false, declaredType = true, name = p.name, pos = p.pos)
                paramTypes[p] = sp.type
            }
            fnStack.addLast(FnContext(decl.name, if (inferred) ErrorType else sig.ret, inferring = inferred))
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
    // ---- What the compiler needs to know -------------------------------------
    // Keyed by identity: two equal-looking expressions in different places are different entries.

    /** The type of every expression. */
    val exprTypes = java.util.IdentityHashMap<Expr, Type>()

    /** The type of every `let`/`var`. */
    val letTypes = java.util.IdentityHashMap<LetStmt, Type>()

    /** The signature of every fn. */
    val fnSigs = java.util.IdentityHashMap<FnDecl, Sig>()

    /** For each call, the signature it uses (which overload, for built-ins). */
    val callSigs = java.util.IdentityHashMap<Call, Sig>()

    /** What a constructor call makes: a DataInfo or VariantInfo. */
    val constructorTargets = java.util.IdentityHashMap<Call, Any>()

    /** Expressions that name a variant without fields, like `Red` or `Color.Red`. */
    val variantRefs = java.util.IdentityHashMap<Expr, VariantInfo>()

    /** The type of the value each pattern is matched against. */
    val patternTypes = java.util.IdentityHashMap<Pattern, Type>()

    /** The types of each for loop's variables (for editors' inlay hints). */
    val forTypes = java.util.IdentityHashMap<ForStmt, List<Type>>()

    /** What a pattern or `is` names: a VariantInfo, DataInfo, or (for `is`) a Type. Constants (PI) map to their Type. */
    val patternTargets = java.util.IdentityHashMap<Any, Any>()

    /**
     * Names that mean a member of `this`: a Variable (read), a Call (method call) or an AssignStmt.
     * The value is the type of `this`.
     */
    val implicitThis = java.util.IdentityHashMap<Any, Type>()
    /** Calls of a function that a property holds (config.handler(x), or handler(x) in a method): its type. */
    val functionProperties = java.util.IdentityHashMap<Call, FnType>()

    /** Class method calls: the method found (the compiler dispatches on it). */
    val methodTargets = java.util.IdentityHashMap<Call, MethodInfo>()

    /** The built-in signatures, so the compiler knows which calls go to the runtime library. */
    val builtinSigSet: MutableSet<Sig> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())

    private fun checkExpr(expr: Expr, expected: Type? = null, used: Boolean = true): Type {
        var t = checkExprInner(expr, expected, used)
        // A Java object result may be null where null is fine (let x: T? = map.get(k)), or isn't used at all
        if (!used || (expected != null && isNullable(expected))) {
            val m = (if (expr is Call) javaCalls[expr]?.target as? java.lang.reflect.Method else null) ?: javaGetters[expr]
            if (m != null && !m.returnType.isPrimitive) t = nullable(t)
        }
        exprTypes[expr] = t
        return t
    }

    private fun checkExprInner(expr: Expr, expected: Type?, used: Boolean): Type = when (expr) {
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
        is TryExpr -> tryType(expr)
        is ThisExpr -> thisType() ?: run {
            error("'this' can only be used inside a class or extension function", expr.pos)
            ErrorType
        }
        is SuperExpr -> {
            error("'super' must be followed by a method call, like super.speak()", expr.pos)
            ErrorType
        }
    }

    /** `try r`: r must be a Result, and the function must return a Result whose error type fits. */
    private fun tryType(expr: TryExpr): Type {
        val t = norm(checkExpr(expr.value))
        if (t is ErrorType) return ErrorType
        if (t !is SimpleType || t.name != "Result" || t.args.size != 2) {
            error("'try' needs a Result, but got ${show(t)}", expr.pos)
            return ErrorType
        }
        val ctx = fnStack.lastOrNull()
        when {
            ctx == null -> error("'try' can only be used inside a fn that returns a Result", expr.pos)
            ctx.isLambda -> error("'try' can't be used in a lambda. Use match, or getOrElse()", expr.pos)
            ctx.inferring -> error("'${ctx.name}' uses 'try', so it needs a return type, like: fn ${ctx.name}(...): Result<Int, String>", expr.pos)
            else -> {
                val ret = norm(ctx.returnType)
                if (ret is ErrorType) return t.args[0]
                if (ret !is SimpleType || ret.name != "Result" || ret.args.size != 2) {
                    error("'try' passes errors on to the caller, so '${ctx.name}' must return a Result, like Result<${show(ret)}, ${show(t.args[1])}>", expr.pos)
                } else if (!u.assignable(t.args[1], ret.args[1])) {
                    error("This error is a ${show(t.args[1])}, but '${ctx.name}' returns errors of type ${show(ret.args[1])}", expr.pos)
                }
            }
        }
        return t.args[0]
    }

    private fun thisType(): Type? {
        var s: Scope? = scope
        while (s != null) {
            s.thisType?.let { return it }
            s = s.parent
        }
        return null
    }

    private fun currentClass(): ClassInfo? {
        var s: Scope? = scope
        while (s != null) {
            s.classInfo?.let { return it }
            s = s.parent
        }
        return null
    }

    /** Finds what a name means: local names first, then members of `this`, then outer names. */
    private fun resolve(name: String): Resolved? {
        var s: Scope? = scope
        while (s != null) {
            s.symbols[name]?.let { return SymRef(it) }
            s.thisType?.let { t -> if (hasMember(t, name)) return MemberRef(t, name) }
            s = s.parent
        }
        return null
    }

    // ---- Classes -------------------------------------------------------------

    private fun classInfoOf(t: Type): ClassInfo? = (norm(t) as? SimpleType)?.let { zynType(it.name) as? ClassInfo }

    private fun argsMap(info: ClassInfo, t: SimpleType): Map<String, Type> = info.typeParams.zip(t.args).toMap()

    /** The superclass and interfaces of a class type, with its type arguments filled in. */
    fun supertypesOf(t: SimpleType): List<SimpleType> {
        if (JavaInterop.isJava(t)) return loader.java.find(t.name)?.let { JavaInterop.supertypes(it, t) } ?: emptyList()
        val info = classInfoOf(t) ?: return emptyList()
        val map = argsMap(info, t)
        return (listOfNotNull(info.superclass) + info.interfaces).map { substitute(it, map) as SimpleType }
    }

    /** A property of a class type (including inherited ones), with its type. */
    private fun findProperty(t: SimpleType, name: String): Pair<PropInfo, Type>? {
        val info = classInfoOf(t) ?: return null
        info.properties[name]?.let { p -> return p to substitute(propertyType(info, p), argsMap(info, t)) }
        val superclass = info.superclass ?: return null
        return findProperty(substitute(superclass, argsMap(info, t)) as SimpleType, name)
    }

    /** A method of a class type: its own, its superclass's, or an interface's. Includes the type arguments. */
    private fun findMethod(t: SimpleType, name: String): Pair<MethodInfo, Map<String, Type>>? {
        val info = classInfoOf(t) ?: return null
        val map = argsMap(info, t)
        info.methods[name]?.let { return it to map }
        for (s in supertypesOf(t)) findMethod(s, name)?.let { return it }
        return null
    }

    private fun methodSig(m: MethodInfo, map: Map<String, Type>): Sig {
        val sig = sigOf(m.sym)
        return Sig(sig.name, sig.typeParams, null, sig.params.map { SigParam(it.name, substitute(it.type, map), it.hasDefault) },
            substitute(sig.ret, map), SigKind.METHOD)
    }

    private fun propertyType(info: ClassInfo, p: PropInfo): Type {
        p.type?.let { return it }
        if (p.inferring) {
            error("Can't work out the type of '${p.name}' because it depends on itself. Add a type: let ${p.name}: Int = ...", info.decl.pos)
            return ErrorType
        }
        p.inferring = true
        val t = inScope(constructorScope(info)) { checkExpr(p.init!!) }
        p.inferring = false
        p.type = if (norm(t) == Types.NULL) {
            error("Can't tell the type of '${p.name}' from null alone. Add a type: var ${p.name}: String? = null", p.init!!.pos)
            ErrorType
        } else t
        return p.type!!
    }

    /** Where property initializers, init blocks and the superclass call run: constructor parameters are visible. */
    private fun constructorScope(info: ClassInfo): Scope {
        val s = Scope(info.classScope)
        val sig = info.ctorSig ?: return s
        for ((p, cp) in sig.params.zip(info.decl.params)) {
            s.symbols[p.name] = VarSym(p.type, mutable = false, declaredType = true, name = p.name, pos = cp.param.pos)
            paramTypes[cp.param] = p.type
        }
        return s
    }

    /** True if `this.name` exists, so a bare `name` can mean it. Reports no errors. */
    private fun hasMember(t: Type, name: String): Boolean {
        val n = norm(t) as? SimpleType ?: return false
        if (classInfoOf(n) != null) {
            return findProperty(n, name) != null || findMethod(n, name) != null ||
                javaFieldOf(n, name) != null || javaMethods(n, name).isNotEmpty() || javaGetterOf(n, name) != null ||
                extensionSigs(name).any { sig -> receiverFits(n, sig.receiver!!, sig) }
        }
        if (quietProperty(n, name) != null) return true
        if (name == "copy" && isData(n)) return true
        return extensionSigs(name).any { sig -> receiverFits(n, sig.receiver!!, sig) } ||
            methods[name]?.any { sig -> receiverFits(n, sig.receiver!!, sig) } == true
    }

    private fun quietProperty(t: Type, name: String): Type? {
        val saved = errors
        errors = mutableListOf()
        val p = property(t, name, Pos(0, 0))
        errors = saved
        return p
    }

    /** The type of `this.name` as a value (not a call), or null if it's a method. */
    private fun memberProperty(thisType: Type, name: String, pos: Pos): Type? = property(thisType, name, pos)

    /** User extension functions named [name], from the innermost scope outwards. */
    private fun extensionSigs(name: String): List<Sig> = callableSigs(name).filter { it.kind == SigKind.METHOD && it !in builtinSigs(name) }

    private fun builtinSigs(name: String): List<Sig> = (builtins.symbols[name] as? BuiltinSym)?.sigs ?: emptyList()

    /**
     * Everything callable named [name] that extension functions and built-ins provide, innermost first.
     * Stops at any other kind of name (a local variable or fn hides outer ones).
     */
    private fun callableSigs(name: String): List<Sig> {
        val result = mutableListOf<Sig>()
        var s: Scope? = scope
        while (s != null) {
            when (val sym = s.symbols[name]) {
                null -> {}
                is ExtensionSym -> result += sym.functions.map { sigOf(it) }
                is BuiltinSym -> result += sym.sigs
                else -> return result
            }
            s = s.parent
        }
        return result
    }

    private fun defineClass(info: ClassInfo) {
        val decl = info.decl
        val outer = scope
        withTypeParams(info.typeParams) {
            for (ref in decl.supers) {
                val t = norm(resolveType(ref.type)) as? SimpleType ?: continue
                if (JavaInterop.isJava(t)) {
                    javaSuper(info, t, ref)
                    continue
                }
                val target = zynType(t.name) as? ClassInfo
                when {
                    target == null -> error("Can't extend '${t.name}'. Only open classes and interfaces can be extended", ref.pos)
                    target.isInterface -> {
                        if (ref.args != null) error("'${t.name}' is an interface, so it has no constructor. Remove the ( )", ref.pos)
                        info.interfaces += t
                    }
                    decl.isInterface -> error("An interface can only extend other interfaces", ref.pos)
                    ref.args == null -> error("Call the superclass's constructor: ${t.name}(...)", ref.pos)
                    info.superclass != null -> error("A class can only extend one class", ref.pos)
                    else -> {
                        if (!target.decl.isOpen) error("'${t.name}' isn't open, so it can't be extended. Declare it as 'open class ${t.name}'", ref.pos)
                        info.superclass = t // even if not open, to avoid follow-up errors
                    }
                }
            }

            val params = decl.params.map { cp -> SigParam(cp.param.name, resolveType(cp.param.type!!), cp.param.default != null) }
            info.ctorSig = Sig(decl.name, decl.typeParams, null, params, info.type(), SigKind.CONSTRUCTOR)
            for ((cp, sp) in decl.params.zip(params)) {
                if (cp.property) info.properties[cp.param.name] = PropInfo(cp.param.name, cp.mutable, null, sp.type)
            }
            for (member in decl.members) {
                val name = when (member) { is LetStmt -> member.name; is FnDecl -> member.name; else -> continue }
                if (info.properties.containsKey(name) || info.methods.containsKey(name)) {
                    error("'$name' is already defined in ${decl.name}", member.pos)
                    continue
                }
                when (member) {
                    is LetStmt -> info.properties[name] = PropInfo(name, member.mutable, member.value, member.type?.let { resolveType(it) })
                    is FnDecl -> info.methods[name] = MethodInfo(FnSym(member, info.classScope), info)
                    else -> {}
                }
            }
        }
        if (decl.isInterface) defineSymbol(outer, decl.name, InterfaceSym(info), decl.pos)
        else defineSymbol(outer, decl.name, ConstructorSym(info.ctorSig!!, null, null, info), decl.pos)
        outer.pendingClasses += info
    }

    private fun checkInheritanceCycles(classes: List<ClassInfo>) {
        for (info in classes) {
            val seen = mutableSetOf(info.name)
            var frontier = listOfNotNull(info.superclass) + info.interfaces
            while (frontier.isNotEmpty()) {
                if (frontier.any { it.name == info.name }) {
                    error("'${info.name}' inherits from itself", info.decl.pos)
                    info.superclass = null
                    info.interfaces = emptyList()
                    break
                }
                frontier = frontier.filter { seen.add(it.name) }.flatMap { t ->
                    val i = classInfoOf(t) ?: return@flatMap emptyList()
                    listOfNotNull(i.superclass) + i.interfaces
                }
            }
        }
    }

    private fun checkClass(info: ClassInfo) {
        val decl = info.decl
        inScope(constructorScope(info)) {
            for ((cp, sp) in decl.params.zip(info.ctorSig!!.params)) {
                cp.param.default?.let { d ->
                    val t = checkExpr(d, sp.type)
                    if (!u.assignable(t, sp.type)) error("The default for '${cp.param.name}' must be ${show(sp.type)}, but got ${show(t)}", d.pos)
                }
            }
            // The superclass's constructor
            val superRef = decl.supers.firstOrNull { it.args != null }
            val superclass = info.superclass
            if (superRef != null && superclass != null && JavaInterop.isJava(superclass)) {
                javaSuperConstructor(info, superclass, superRef)
            } else if (superRef != null && superclass != null) {
                val superSym = scope.lookup(superclass.name) as? ConstructorSym
                if (superSym != null) {
                    val ret = callSig(superSym.sig, null, Call(Variable(superclass.name, superRef.pos), superRef.args!!, superRef.pos, superRef.named))
                    u.assignable(ret, superclass)
                }
            }
            for (member in decl.members) {
                when (member) {
                    is LetStmt -> {
                        val prop = info.properties[member.name] ?: continue
                        val declared = member.type?.let { prop.type }
                        if (declared != null) {
                            val t = checkExpr(member.value, declared)
                            if (!u.assignable(t, declared)) {
                                error("Expected a value of type ${show(declared)}, but got ${showValue(t)}", member.value.pos)
                            }
                        } else {
                            propertyType(info, prop)
                        }
                        // Properties can't hide the superclass's
                        if (superclass != null && findProperty(superclass, member.name) != null) {
                            error("'${member.name}' is already a property of ${superclass.name}", member.pos)
                        }
                    }
                    is InitBlock -> checkBlock(member.body, null, used = false)
                    else -> {}
                }
            }
        }
        for (m in info.methods.values) checkFunctionBody(m.sym)
        checkOverrides(info)
        checkAnnotations(decl, decl.annotations, java.lang.annotation.ElementType.TYPE)
        for (member in decl.members) {
            when (member) {
                is FnDecl -> checkAnnotations(member, member.annotations, java.lang.annotation.ElementType.METHOD)
                is LetStmt -> checkAnnotations(member, member.annotations, java.lang.annotation.ElementType.FIELD)
                else -> {}
            }
        }
    }

    private fun checkOverrides(info: ClassInfo) {
        val self = info.type()
        val supers = supertypesOf(self)
        for (m in info.methods.values) {
            val inherited = supers.firstNotNullOfOrNull { findMethod(it, m.decl.name) }
            if (inherited == null) {
                if (javaOverride(info, m)) continue
                if (m.decl.isOverride) error("'${m.decl.name}' doesn't override anything. Remove 'override'", m.decl.pos)
                continue
            }
            val (parent, map) = inherited
            val owner = parent.owner
            when {
                !m.decl.isOverride ->
                    error("'${m.decl.name}' is already in ${owner.name}. Mark it 'override' to replace it", m.decl.pos)
                !owner.isInterface && !parent.decl.isOpen && !parent.decl.isOverride ->
                    error("'${m.decl.name}' in ${owner.name} isn't open, so it can't be overridden. Declare it 'open fn ${m.decl.name}'", m.decl.pos)
                else -> {
                    val mine = sigOf(m.sym)
                    val theirs = methodSig(parent, map)
                    val same = mine.params.size == theirs.params.size &&
                        mine.params.zip(theirs.params).all { (a, b) -> u.same(a.type, b.type) } &&
                        u.assignable(mine.ret, theirs.ret)
                    if (!same) {
                        val shown = theirs.params.joinToString(", ", "(", ")") { "${it.name}: ${show(it.type)}" } + ": " + show(theirs.ret)
                        error("'${m.decl.name}' must match the version in ${owner.name}: fn ${m.decl.name}$shown", m.decl.pos)
                    }
                }
            }
        }

        // A class must implement every interface method that has no default body
        if (info.isInterface) return
        checkJavaAbstract(info)
        for (required in abstractMethods(self)) {
            val (m, _) = required
            val impl = findMethod(self, m.decl.name)
            if (impl == null || impl.first.decl.isAbstract) {
                error("${info.name} must implement '${m.decl.name}' from ${m.owner.name}", info.decl.pos)
                val sig = sigOf(m.sym)
                val map = required.second
                val params = sig.params.joinToString(", ") { "${it.name}: ${show(substitute(it.type, map))}" }
                missingMembers.getOrPut(info.decl.pos) { mutableListOf() } +=
                    "override fn ${m.decl.name}($params): ${show(substitute(sig.ret, map))} = panic(\"Not written yet\")"
            }
        }
    }

    /** Interface methods without a body, from all interfaces a type has. */
    private fun abstractMethods(t: SimpleType): List<Pair<MethodInfo, Map<String, Type>>> {
        val info = classInfoOf(t) ?: return emptyList()
        val own = if (info.isInterface) info.methods.values.filter { it.decl.isAbstract }.map { it to argsMap(info, t) } else emptyList()
        return own + supertypesOf(t).flatMap { abstractMethods(it) }
    }

    private fun variableType(expr: Variable): Type {
        // The parser's stand-in for a missing expression (in editors): already reported as a syntax error
        if (expr.name.isEmpty()) return ErrorType
        if (probe?.invoke(expr.name) == true) {
            val visible = LinkedHashMap<String, Sym>()
            var s: Scope? = scope
            while (s != null) {
                for ((n, sym) in s.symbols) visible.putIfAbsent(n, sym)
                if (probedThis == null) s.thisType?.let { probedThis = it }
                s = s.parent
            }
            probedScope = visible
            return ErrorType
        }
        val resolved = resolve(expr.name)
        if (resolved is MemberRef) {
            implicitThis[expr] = resolved.thisType
            memberPos(resolved.thisType, expr.name)?.let { definitions[expr] = it }
            recordJavaField(expr, resolved.thisType, expr.name)
            return memberProperty(resolved.thisType, expr.name, expr.pos) ?: run {
                error("'${expr.name}' is a method, so it needs parentheses: ${expr.name}()", expr.pos)
                ErrorType
            }
        }
        val sym = (resolved as SymRef?)?.sym
        recordRef(expr, sym)
        declPos(sym)?.let { definitions[expr] = it }
        return symbolType(sym, expr)
    }

    private fun symbolType(sym: Sym?, expr: Variable): Type = when (sym) {
        null -> {
            error("Unknown variable '${expr.name}'${didYouMean(expr.name, visibleNames())}", expr.pos)
            ErrorType
        }
        is InterfaceSym -> {
            error("'${expr.name}' is an interface, not a value", expr.pos)
            ErrorType
        }
        is ExtensionSym -> {
            error("'${expr.name}' is an extension function. Call it: x.${expr.name}() or x |> ${expr.name}", expr.pos)
            ErrorType
        }
        is ModuleSym -> {
            error("'${expr.name}' is a module. Use what's in it, like ${expr.name}.something", expr.pos)
            ErrorType
        }
        is JavaClassSym -> {
            error("'${expr.name}' is a Java class. Create one with ${expr.name}(...), or use its static members like ${expr.name}.something", expr.pos)
            ErrorType
        }
        is VarSym -> {
            sym.used = true
            sym.type
        }
        is FnSym -> instantiateAsValue(sigOf(sym))
        is ConstructorSym -> instantiateAsValue(sym.sig)
        is UnitVariantSym -> {
            variantRefs[expr] = sym.variant
            variantValueType(sym.variant)
        }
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
        // Ok(1) and Err("x") join to Result<Int, String>; [1] and [] to List<Int>
        if (na is SimpleType && nb is SimpleType && na.name == nb.name && na.args.size == nb.args.size &&
            na.args.isNotEmpty() && !na.name.startsWith("Mutable")
        ) {
            val args = na.args.zip(nb.args).map { (x, y) -> join2(x, y) }
            if (args.all { it != null }) return SimpleType(na.name, args.map { it!! })
        }
        // Dog and Cat join to Animal: the nearest supertype both fit
        if (na is SimpleType && nb is SimpleType) {
            var frontier = supertypesOf(na)
            while (frontier.isNotEmpty()) {
                frontier.firstOrNull { u.assignable(nb, it) }?.let { return it }
                frontier = frontier.flatMap { supertypesOf(it) }
            }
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
            return listOf(Fact(e.name, nonNull(sym.type), sym))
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
                else Facts(listOf(Fact(cond.value.name, target, sym)), emptyList())
            }
            else -> Facts(emptyList(), emptyList())
        }
    }

    private fun narrowedScope(facts: List<Fact>): Scope {
        val s = Scope(scope)
        for (f in facts) s.symbols[f.name] = narrowed(f)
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
        if (expected != null && u.assignable(thenType, expected) && u.assignable(elseType, expected)) return expected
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
        if (classInfoOf(n) != null) return findProperty(n, name)?.second ?: javaFieldType(n, name)
        if (JavaInterop.isJava(n)) return javaFieldType(n, name)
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
            else -> when (val info = zynType(n.name)) {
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
        if (expr.name.isEmpty()) {
            // `x.` with no name yet (the parser's stand-in, in editors): only the type of x matters, for completion
            val o = expr.obj
            val static = o is Variable && scope.lookup(o.name).let { it is EnumTypeSym || it is ModuleSym || it is JavaClassSym }
            if (!static) checkExpr(o)
            return ErrorType
        }
        // Shape.Circle, Color.entries, geometry.origin
        if (expr.obj is Variable) {
            val sym = scope.lookup(expr.obj.name)
            if (sym is EnumTypeSym) {
                sym.info.variants.firstOrNull { it.name == expr.name && it.fields == null }?.let { variantRefs[expr] = it }
                sym.info.variants.firstOrNull { it.name == expr.name }?.let { v -> variantDecls[v]?.let { definitions[expr] = it } }
                typeDeclPos(sym.info)?.let { definitions[expr.obj] = it }
                return enumMember(sym.info, expr.name, expr.pos)
            }
            if (sym is ModuleSym) {
                val member = sym.scope.symbols[expr.name] ?: run {
                    error("'${sym.name}' has nothing named '${expr.name}'${didYouMean(expr.name, sym.scope.symbols.keys)}", expr.pos)
                    return ErrorType
                }
                recordRef(expr, member)
                declPos(member)?.let { definitions[expr] = it }
                return symbolType(member, Variable(expr.name, expr.pos))
            }
            if (sym is JavaClassSym) return javaStaticField(sym.c, expr)
        }
        val o = receiverType(checkExpr(expr.obj), expr.name, expr.safe, expr.pos) ?: return ErrorType
        recordJavaField(expr, o, expr.name)
        memberPos(o, expr.name)?.let { definitions[expr] = it }
        val result = property(o, expr.name, expr.pos) ?: run {
            val isMethod = methods.containsKey(expr.name) || (expr.name == "copy" && isData(o)) ||
                (o is SimpleType && findMethod(o, expr.name) != null) || extensionSigs(expr.name).isNotEmpty() ||
                (o is SimpleType && javaMethods(o, expr.name).isNotEmpty())
            if (isMethod) {
                error("'${expr.name}' is a method, so it needs parentheses: .${expr.name}()", expr.pos)
            } else {
                error("${show(o)} has no member '${expr.name}'${didYouMean(expr.name, memberNames(o))}", expr.pos)
            }
            return ErrorType
        }
        return if (expr.safe) nullable(result) else result
    }

    private fun isData(t: Type) = (norm(t) as? SimpleType)?.let { zynType(it.name) is DataInfo } == true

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
            isVariant -> variantFor(target.name, target.pos)?.let { patternTargets[target] = it }
            scope.isTypeParam(target.name) -> error("Can't check 'is ${target.name}' for a generic type parameter", target.pos)
            else -> patternTargets[target] = resolveType(target)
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
        // geometry.distance(a, b): a function from a module
        if (callee is Get && callee.obj is Variable) {
            (scope.lookup(callee.obj.name) as? JavaClassSym)?.let { return javaStaticCall(it.c, callee, call) }
            val moduleSym = scope.lookup(callee.obj.name) as? ModuleSym
            if (moduleSym != null) {
                val member = moduleSym.scope.symbols[callee.name] ?: run {
                    error("'${moduleSym.name}' has nothing named '${callee.name}'${didYouMean(callee.name, moduleSym.scope.symbols.keys)}", callee.pos)
                    checkArgsLoosely(call)
                    return ErrorType
                }
                declPos(member)?.let { definitions[callee] = it }
                callSymbol(member, Variable(callee.name, callee.pos), call)?.let { return it }
                // A variable in the module that holds a function
                val t = norm((member as VarSym).type)
                if (t is FnType) return callFunctionValue(t, call, callee.name)
                error("'${callee.name}' is a ${show(t)}, not a function", call.pos)
                return ErrorType
            }
        }
        if (callee is Variable) {
            val resolved = resolve(callee.name)
            if (resolved is MemberRef) {
                // A method of `this`, called by name: speak()
                implicitThis[call] = resolved.thisType
                memberPos(resolved.thisType, callee.name)?.let { definitions[callee] = it }
                return methodCall(Get(ThisExpr(callee.pos), callee.name, callee.pos), call, implicitThis = resolved.thisType)
            }
            declPos((resolved as SymRef?)?.sym)?.let { definitions[callee] = it }
            callSymbol((resolved as SymRef?)?.sym, callee, call)?.let { return it }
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
                    constructorTargets[call] = v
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

    /** Calls a named thing (fn, constructor, built-in, ...). Returns null for a variable holding a function. */
    private fun callSymbol(sym: Sym?, callee: Variable, call: Call): Type? {
        when (sym) {
                null -> {
                    error("Unknown function '${callee.name}'${didYouMean(callee.name, visibleNames())}", callee.pos)
                    checkArgsLoosely(call)
                    return ErrorType
                }
                is InterfaceSym -> {
                    error("'${callee.name}' is an interface, so it can't be created. Create a class that implements it", call.pos)
                    checkArgsLoosely(call)
                    return ErrorType
                }
                is ExtensionSym -> return callOverloads(callableSigs(callee.name), callee.name, null, call)
                is FnSym -> return callSig(sigOf(sym), null, call)
                is ConstructorSym -> {
                    (sym.data ?: sym.variant ?: sym.klass)?.let { constructorTargets[call] = it }
                    return callSig(sym.sig, null, call)
                }
                is BuiltinSym -> return callOverloads(callableSigs(callee.name), callee.name, null, call)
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
                is ModuleSym -> {
                    error("'${callee.name}' is a module and can't be called", call.pos)
                    checkArgsLoosely(call)
                    return ErrorType
                }
                is VarSym -> return null // a variable holding a function: handled by the caller
                is JavaClassSym -> return javaConstructorCall(sym.c, call)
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

    private fun methodCall(callee: Get, call: Call, implicitThis: Type? = null): Type {
        if (callee.obj is SuperExpr) return superCall(callee, call)
        val objType = implicitThis ?: checkExpr(callee.obj)
        val o = receiverType(objType, callee.name, callee.safe, callee.pos) ?: run {
            checkArgsLoosely(call)
            return ErrorType
        }

        // A field that holds a function: config.handler(x). An enum's fields can't be read like that, so on an enum
        // `shape.area()` calls the extension function even if some variant has a field named `area`.
        val enumWithExtension = (norm(o) as? SimpleType)?.let { zynType(it.name) is EnumInfo } == true && extensionSigs(callee.name).isNotEmpty()
        // ex.shutdown() on a Java object with isShutdown() too: the call means the method, not the getter's value
        val javaMethodToo = (norm(o) as? SimpleType)?.let { t -> javaMethods(t, callee.name).isNotEmpty() } == true
        val methodNotProperty = javaMethodToo && quietProperty(o, callee.name)?.let { norm(it) !is FnType } == true
        if (!enumWithExtension && !methodNotProperty) property(o, callee.name, callee.pos)?.let { p ->
            val fn = norm(p)
            if (fn is FnType) functionProperties[call] = fn
            val result = if (fn is FnType) callFunctionValue(fn, call, callee.name) else {
                if (fn !is ErrorType) error("'${callee.name}' is a ${show(fn)}, not a function", call.pos)
                ErrorType
            }
            return if (callee.safe) nullable(result) else result
        }

        val classMethod = (o as? SimpleType)?.let { findMethod(it, callee.name) }
        val javaMethods = if (classMethod == null && o is SimpleType) javaMethods(o, callee.name) else emptyList()
        val result = if (classMethod != null) {
            methodTargets[call] = classMethod.first
            definitions[callee] = classMethod.first.decl.pos
            callSig(methodSig(classMethod.first, classMethod.second), null, call)
        } else if (javaMethods.isNotEmpty()) {
            val receiver = o as SimpleType
            javaCall(javaMethods, { e -> varsFor(receiver, e.declaringClass) }, call, JavaCallKind.INSTANCE,
                "${show(receiver)}.${callee.name}", javaMethods.first().declaringClass)
        } else if (callee.name == "copy" && isData(o)) {
            val n = norm(o) as SimpleType
            val info = zynType(n.name) as DataInfo
            val map = info.typeParams.zip(n.args).toMap()
            val sig = Sig("copy", emptyList(), null, info.fields.map { SigParam(it.first, substitute(it.second, map), true) }, n, SigKind.CONSTRUCTOR)
            callSig(sig, null, call)
        } else {
            // User extension functions come before built-ins
            val candidates = (extensionSigs(callee.name) + (methods[callee.name] ?: emptyList())).ifEmpty { null }
            if (candidates == null) {
                error("${show(o)} has no member '${callee.name}'${didYouMean(callee.name, memberNames(o))}", callee.pos)
                checkArgsLoosely(call)
                ErrorType
            } else {
                callOverloads(candidates, callee.name, o, call)
            }
        }
        return if (callee.safe) nullable(result) else result
    }

    private fun superCall(callee: Get, call: Call): Type {
        val info = currentClass()
        val superclass = info?.superclass
        if (superclass == null) {
            error(if (info == null) "'super' can only be used inside a class" else "${info.name} has no superclass", callee.obj.pos)
            checkArgsLoosely(call)
            return ErrorType
        }
        if (JavaInterop.isJava(superclass)) {
            val ms = javaMethods(superclass, callee.name).filter { !java.lang.reflect.Modifier.isAbstract(it.modifiers) }
            if (ms.isEmpty()) {
                error("${show(superclass)} has no method '${callee.name}' with a body", callee.pos)
                checkArgsLoosely(call)
                return ErrorType
            }
            return javaCall(ms, { e -> varsFor(superclass, e.declaringClass) }, call, JavaCallKind.SUPER,
                "super.${callee.name}", loader.java.find(superclass.name)!!)
        }
        val m = findMethod(superclass, callee.name) ?: run {
            error("${superclass.name} has no method '${callee.name}'", callee.pos)
            checkArgsLoosely(call)
            return ErrorType
        }
        if (m.first.decl.isAbstract) error("'${callee.name}' has no body in ${m.first.owner.name}, so super.${callee.name}() can't be called", callee.pos)
        methodTargets[call] = m.first
        return callSig(methodSig(m.first, m.second), null, call)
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
            if (i < 0) return Binding(result, "'${sig.name}' has no parameter named '$name'${didYouMean(name, params.map { it.name })}")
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
                error("${show(receiver)} has no member '$name'${didYouMean(name, memberNames(receiver))}", call.pos)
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
        callSigs[call] = sig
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
            // A lambda or function where Java wants an interface like Runnable or Comparator<T>
            val sam = samFor(expected)
            if (sam != null && arg is Lambda) {
                val t = checkExpr(arg, sam.second)
                if (u.assignable(t, sam.second)) samConversions[arg] = sam.first
                else error("Argument '${param.name}' of '${sig.name}' must be a ${show(sam.second)} (a ${show(expected)}), but got ${showValue(t)}", arg.pos)
                continue
            }
            val t = checkExpr(arg, expected)
            if (sam != null && norm(t) is FnType && u.assignable(t, sam.second)) {
                samConversions[arg] = sam.first
                continue
            }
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

    // ---- Java ------------------------------------------------------------------

    /** The text after `import` in [stmt]: `java.util.UUID` or `java.util.{UUID, Random}`. */
    private fun importText(stmt: ImportStmt): String =
        stmt.path.joinToString(".") + (stmt.names?.let { names -> ".{" + names.joinToString(", ") { it.first } + "}" } ?: "")

    /** `jimport java.util.UUID`, `jimport java.util.{UUID, Random}` or `jimport java.util.List as JList`. */
    private fun importJava(stmt: ImportStmt) {
        usesJava = true // even when the class isn't there: this file is for the JVM
        val names = stmt.names
        val wanted = if (names == null) listOf(stmt.path.joinToString(".") to stmt.pos)
            else names.map { (n, pos) -> (stmt.path + n).joinToString(".") to pos }
        for ((full, pos) in wanted) {
            val c = loader.java.find(full)
            if (c == null) {
                val zyn = if (names == null && loader.exists(stmt.path)) ". Zyn files are imported with import (import $full)" else ""
                errors += ZynError("Import error", loader.tooNewMessage(full) ?: "There's no Java class '$full'$zyn", pos)
                continue
            }
            val simple = full.substringAfterLast('.')
            val (name, namePos) = stmt.aliases[simple] ?: (simple to pos)
            if (isZynName(name)) {
                error("'$name' is Zyn's own: give the Java class another name with 'as' (jimport $full as J$simple)", namePos)
                continue
            }
            if (scope.types.containsKey(name)) {
                val hint = if (stmt.aliases[simple] == null) ": give it another name with 'as' (jimport $full as J$simple)" else ""
                error("The type '$name' is already defined$hint", namePos)
            } else {
                scope.types[name] = c
            }
            defineSymbol(scope, name, JavaClassSym(c), namePos)
        }
    }

    /** Whether [name] is one of Zyn's built-in types or names, which a Java class can't be imported as. */
    private fun isZynName(name: String) = name in builtinTypes || name in genericBuiltins || name == "Iterable" ||
        preludeScope.lookupType(name) != null || preludeScope.lookup(name) != null

    /** A Java class used as a type: ArrayList<String>, UUID */
    private fun javaTypeNamed(c: Class<*>, args: List<Type>, ref: NamedType): Type {
        val base = JavaInterop.classType(c)
        val n = c.typeParameters.size
        if (args.isNotEmpty() && args.size != n) {
            error("'${ref.name}' takes $n type argument${if (n == 1) "" else "s"}, but got ${args.size}", ref.pos)
            return ErrorType
        }
        if (base is SimpleType && base.name == c.name) return SimpleType(c.name, args.ifEmpty { List(n) { Types.ANY } })
        // A class Zyn has its own type for, like java.util.List → MutableList
        if (base is SimpleType && args.isNotEmpty() && base.args.size == args.size) return SimpleType(base.name, args)
        return base
    }

    /** Java types Zyn's own types fit into (String is a CharSequence, a List is a Collection, ...). */
    private fun builtinJavaSupers(t: SimpleType): List<SimpleType> = when (t.name) {
        "String" -> listOf(SimpleType("java.lang.CharSequence"), SimpleType("java.lang.Comparable", listOf(Types.STRING)))
        "Int", "Float" -> listOf(SimpleType("java.lang.Number"), SimpleType("java.lang.Comparable", listOf(t)))
        "List", "MutableList" -> listOf(SimpleType("java.util.Collection", t.args), SimpleType("java.lang.Iterable", t.args))
        else -> emptyList()
    }

    /** The Java types a type is (itself, or the Java classes and interfaces a Zyn class extends). */
    private fun javaSupers(t: SimpleType): List<SimpleType> {
        if (JavaInterop.isJava(t)) return listOf(t)
        if (classInfoOf(t) == null) return emptyList()
        return supertypesOf(t).flatMap { javaSupers(it) }.distinctBy { it.name }
    }

    /** [t] as its supertype [target] (ArrayList<String> as a List<String>), to know the type arguments. */
    private fun asSuper(t: SimpleType, target: Class<*>): SimpleType? {
        if (t.name == target.name) return t
        val seen = mutableSetOf<String>()
        var frontier = listOf(t)
        while (frontier.isNotEmpty()) {
            frontier.firstOrNull { it.name == target.name }?.let { return it }
            frontier = frontier.filter { seen.add(it.name) }.flatMap { supertypesOf(it) }
        }
        return null
    }

    private fun varsFor(receiver: SimpleType, declaring: Class<*>): Map<String, Type> =
        asSuper(receiver, declaring)?.let { JavaInterop.classVars(declaring, it) } ?: emptyMap()

    private fun javaMethods(t: SimpleType, name: String): List<java.lang.reflect.Method> {
        for (js in javaSupers(t)) {
            val c = loader.java.find(js.name) ?: continue
            val ms = JavaInterop.methods(c, name, static = false)
            if (ms.isNotEmpty()) return ms
        }
        return emptyList()
    }

    private fun javaFieldOf(t: SimpleType, name: String): java.lang.reflect.Field? {
        for (js in javaSupers(t)) {
            val c = loader.java.find(js.name) ?: continue
            JavaInterop.field(c, name, static = false)?.let { return it }
        }
        return null
    }

    private fun javaFieldType(t: SimpleType, name: String): Type? {
        val f = javaFieldOf(t, name) ?: return javaGetterOf(t, name)?.let { m ->
            val type = JavaInterop.type(m.genericReturnType, varsFor(t, m.declaringClass))
            if (JavaInterop.nullableResult(m)) nullable(type) else type
        }
        val type = JavaInterop.type(f.genericType, varsFor(t, f.declaringClass))
        return if (JavaInterop.nullableField(f)) nullable(type) else type
    }

    /** For `x.name`: Java's getName() (or isName() for a Bool), when there's no field called name. */
    private fun javaGetterOf(t: SimpleType, name: String): java.lang.reflect.Method? {
        if (name.isEmpty()) return null
        val cap = name.replaceFirstChar { it.uppercaseChar() }
        for (js in javaSupers(t)) {
            val c = loader.java.find(js.name) ?: continue
            JavaInterop.methods(c, "get$cap", static = false).firstOrNull { it.parameterCount == 0 && it.returnType != Void.TYPE }?.let { return it }
            JavaInterop.methods(c, "is$cap", static = false).firstOrNull { it.parameterCount == 0 && it.returnType == Boolean::class.javaPrimitiveType }?.let { return it }
        }
        // isOp → isOp(), as Kotlin does
        if (name.length > 2 && name.startsWith("is") && name[2].isUpperCase()) {
            for (js in javaSupers(t)) {
                val c = loader.java.find(js.name) ?: continue
                JavaInterop.methods(c, name, static = false).firstOrNull { it.parameterCount == 0 && it.returnType == Boolean::class.javaPrimitiveType }?.let { return it }
            }
        }
        return null
    }

    /** For `x.name = v`: Java's setName(v), when there's no field called name. With a getter, the setter that takes its type. */
    private fun javaSetterOf(t: SimpleType, name: String): java.lang.reflect.Method? {
        if (name.isEmpty()) return null
        val setter = "set" + name.replaceFirstChar { it.uppercaseChar() }
        val getter = javaGetterOf(t, name)
        for (js in javaSupers(t)) {
            val c = loader.java.find(js.name) ?: continue
            val ms = JavaInterop.methods(c, setter, static = false).filter { it.parameterCount == 1 }
            if (ms.isEmpty()) continue
            return ms.firstOrNull { getter != null && it.parameterTypes[0] == getter.returnType } ?: ms.first()
        }
        return null
    }

    /** Remembers that [node] reads a Java field (not a Zyn property). */
    private fun recordJavaField(node: Any, objType: Type, name: String) {
        val t = norm(objType) as? SimpleType ?: return
        if (classInfoOf(t) != null && findProperty(t, name) != null) return
        javaFieldOf(t, name)?.let { javaFields[node] = it; usesJava = true; return }
        javaGetterOf(t, name)?.let { javaGetters[node] = it; usesJava = true }
    }

    /** UUID.randomUUID() */
    private fun javaStaticCall(c: Class<*>, callee: Get, call: Call): Type {
        val ms = JavaInterop.methods(c, callee.name, static = true)
        if (ms.isEmpty()) {
            val statics = c.methods.filter { java.lang.reflect.Modifier.isStatic(it.modifiers) }.map { it.name }
            error("${JavaInterop.shortName(c.name)} has no static method '${callee.name}'${didYouMean(callee.name, statics)}", callee.pos)
            checkArgsLoosely(call)
            return ErrorType
        }
        return javaCall(ms, { emptyMap() }, call, JavaCallKind.STATIC, "${JavaInterop.shortName(c.name)}.${callee.name}", c)
    }

    /** Integer.MAX_VALUE, EventPriority.HIGH */
    private fun javaStaticField(c: Class<*>, expr: Get): Type {
        val f = JavaInterop.field(c, expr.name, static = true)
        if (f == null) {
            if (JavaInterop.methods(c, expr.name, static = true).isNotEmpty()) {
                error("'${expr.name}' is a method, so it needs parentheses: .${expr.name}()", expr.pos)
            } else {
                val statics = c.fields.filter { java.lang.reflect.Modifier.isStatic(it.modifiers) }.map { it.name }
                error("${JavaInterop.shortName(c.name)} has no static field '${expr.name}'${didYouMean(expr.name, statics)}", expr.pos)
            }
            return ErrorType
        }
        usesJava = true
        javaFields[expr] = f
        val type = JavaInterop.type(f.genericType, emptyMap())
        return if (JavaInterop.nullableField(f)) nullable(type) else type
    }

    /** Random(42), ArrayList<String>() */
    private fun javaConstructorCall(c: Class<*>, call: Call): Type {
        val name = JavaInterop.shortName(c.name)
        if (c.isInterface || java.lang.reflect.Modifier.isAbstract(c.modifiers)) {
            error("'$name' is ${if (c.isInterface) "an interface" else "abstract"} in Java, so it can't be created directly", call.pos)
            checkArgsLoosely(call)
            return ErrorType
        }
        val ctors = JavaInterop.constructors(c, forSubclass = false)
        if (ctors.isEmpty()) {
            error("'$name' has no public constructor", call.pos)
            checkArgsLoosely(call)
            return ErrorType
        }
        return javaCall(ctors, { emptyMap() }, call, JavaCallKind.CONSTRUCTOR, name, c)
    }

    /** A Zyn Sig for a Java method or constructor, so calls are checked like Zyn calls. */
    private fun javaSig(e: java.lang.reflect.Executable, vars: Map<String, Type>, name: String): Sig {
        val classVars = if (e is java.lang.reflect.Constructor<*>) e.declaringClass.typeParameters.map { it.name } else emptyList()
        val ownVars = e.typeParameters.map { it.name }
        val typeParams = (classVars + ownVars).distinct().map { TypeParam(it, null, Pos(0, 0)) }
        val all = vars + (classVars + ownVars).associateWith { ParamType(it) }
        val params = (0 until e.parameterCount).map { i ->
            val vararg = e.isVarArgs && i == e.parameterCount - 1
            SigParam(e.parameters[i].name, JavaInterop.paramType(e, i, all, vararg), false, vararg)
        }
        val ret = when (e) {
            is java.lang.reflect.Method -> JavaInterop.type(e.genericReturnType, all).let { if (JavaInterop.nullableResult(e)) nullable(it) else it }
            else -> {
                val c = e.declaringClass
                val base = JavaInterop.classType(c)
                if (base is SimpleType && base.name == c.name) SimpleType(c.name, classVars.map { ParamType(it) }) else base
            }
        }
        return Sig(name, typeParams, null, params, ret, if (e is java.lang.reflect.Method) SigKind.FUNCTION else SigKind.CONSTRUCTOR)
    }

    /** The type of an expression, without reporting errors or keeping inferences (to rank overloads). */
    private fun quietType(e: Expr): Type? {
        val saved = errors
        errors = mutableListOf()
        val m = u.mark()
        val t = try { checkExpr(e) } catch (ex: ZynError) { null }
        errors = saved
        u.undo(m)
        return t
    }

    /** Picks the Java overload that fits the arguments best (println(long) over println(int) for an Int), and checks the call. */
    private fun javaCall(
        candidates: List<java.lang.reflect.Executable>,
        varsOf: (java.lang.reflect.Executable) -> Map<String, Type>,
        call: Call,
        kind: JavaCallKind,
        what: String,
        owner: Class<*>,
    ): Type {
        usesJava = true
        if (call.named.isNotEmpty()) {
            error("Java's $what has no parameter names: pass the arguments in order", call.named.first().second.pos)
            checkArgsLoosely(call)
            return ErrorType
        }
        val n = call.args.size
        val fitting = candidates.filter { e -> if (e.isVarArgs) n >= e.parameterCount - 1 else n == e.parameterCount }
        if (fitting.isEmpty()) {
            val counts = candidates.map { it.parameterCount }.distinct().sorted().joinToString(" or ")
            error("$what takes $counts argument${if (counts == "1") "" else "s"}, but got $n", call.pos)
            checkArgsLoosely(call)
            return ErrorType
        }
        val argTypes = call.args.map { if (it is Lambda) null else quietType(it) }
        // A lambda fits interfaces whose method takes as many parameters: { ... } a Runnable, { task -> ... } a Consumer
        fun lambdaCost(pc: Class<*>, lam: Lambda): Int {
            val arity = JavaInterop.samMethod(pc)?.parameterCount ?: return 6
            val explicit = lam.params?.size
            return when {
                explicit != null -> if (explicit == arity) 0 else 6
                arity == 0 -> 0
                arity == 1 -> 1
                else -> 6
            }
        }
        fun cost(e: java.lang.reflect.Executable): Int = e.parameterTypes.withIndex().sumOf { (i, pc) ->
            val arg = call.args.getOrNull(i)
            when {
                e.isVarArgs && i == e.parameterCount - 1 -> 3
                arg is Lambda -> lambdaCost(pc, arg)
                else -> JavaInterop.cost(pc, argTypes.getOrNull(i), loader.java)
            }
        } + if (e.isVarArgs) 20 else 0
        val ranked = fitting.sortedBy(::cost)
        fun run(e: java.lang.reflect.Executable): Type {
            call.args.forEach { samConversions.remove(it) }
            val t = callSig(javaSig(e, varsOf(e), what), null, call)
            javaCalls[call] = JavaCall(e, kind, owner)
            return t
        }
        if (ranked.size == 1) return run(ranked[0])
        for (e in ranked) {
            var result: Type = ErrorType
            if (attempt { result = run(e) }) return result
        }
        return run(ranked[0]) // none fits: report the closest one's errors
    }

    /** For a Java interface with one abstract method (Runnable, Comparator<T>, ...): the interface and the function type it stands for. */
    private fun samFor(expected: Type): Pair<Class<*>, FnType>? {
        val t = nonNull(expected) as? SimpleType ?: return null
        if (!JavaInterop.isJava(t)) return null
        val c = loader.java.find(t.name) ?: return null
        val m = JavaInterop.samMethod(c) ?: return null
        val vars = varsFor(t, m.declaringClass)
        return c to FnType(m.genericParameterTypes.map { JavaInterop.type(it, vars) }, JavaInterop.type(m.genericReturnType, vars))
    }

    /** `class MyPlugin : JavaPlugin()` or `class Handler : Listener` */
    private fun javaSuper(info: ClassInfo, t: SimpleType, ref: SuperRef) {
        val c = loader.java.find(t.name) ?: return
        usesJava = true
        when {
            c.isInterface -> {
                if (ref.args != null) error("'${show(t)}' is an interface, so it has no constructor. Remove the ( )", ref.pos)
                info.interfaces += t
            }
            info.decl.isInterface -> error("An interface can only extend other interfaces", ref.pos)
            ref.args == null -> error("Call the superclass's constructor: ${show(t)}(...)", ref.pos)
            info.superclass != null -> error("A class can only extend one class", ref.pos)
            java.lang.reflect.Modifier.isFinal(c.modifiers) -> error("'${show(t)}' is final in Java, so it can't be extended", ref.pos)
            else -> info.superclass = t
        }
    }

    private fun javaSuperConstructor(info: ClassInfo, superclass: SimpleType, ref: SuperRef) {
        val c = loader.java.find(superclass.name) ?: return
        val ctors = JavaInterop.constructors(c, forSubclass = true)
        if (ctors.isEmpty()) {
            error("'${show(superclass)}' has no constructor a subclass can call", ref.pos)
            return
        }
        val call = Call(Variable(show(superclass), ref.pos), ref.args!!, ref.pos, ref.named)
        javaCall(ctors, { varsFor(superclass, it.declaringClass) }, call, JavaCallKind.SUPER, show(superclass), c)
        javaCalls[call]?.let { javaSuperCtors[info] = it }
    }

    /** The Java methods [m] could override: same name and number of parameters, in the Java classes and interfaces above. */
    private fun javaOverridable(info: ClassInfo, name: String, arity: Int): List<Pair<java.lang.reflect.Method, SimpleType>> {
        val result = mutableListOf<Pair<java.lang.reflect.Method, SimpleType>>()
        for (js in javaSupers(info.type())) {
            val c = loader.java.find(js.name) ?: continue
            for (jm in JavaInterop.methods(c, name, static = false)) {
                if (jm.parameterCount == arity && !java.lang.reflect.Modifier.isFinal(jm.modifiers)) result += jm to js
            }
        }
        return result
    }

    /** Checks a method that overrides a Java method. Returns false if it overrides nothing in Java. */
    private fun javaOverride(info: ClassInfo, m: MethodInfo): Boolean {
        val candidates = javaOverridable(info, m.decl.name, m.decl.params.size)
        if (candidates.isEmpty()) return false
        val mine = sigOf(m.sym)
        val match = candidates.firstOrNull { (jm, js) ->
            val vars = varsFor(info.type(), jm.declaringClass).ifEmpty { varsFor(js, jm.declaringClass) }
            jm.genericParameterTypes.withIndex().all { (i, pt) -> u.same(nonNull(mine.params[i].type), nonNull(JavaInterop.type(pt, vars))) }
        }
        if (match == null) {
            val (jm, _) = candidates.first()
            val shown = jm.genericParameterTypes.joinToString(", ", "(", ")") { show(JavaInterop.type(it, emptyMap())) }
            error("'${m.decl.name}' must take the same parameters as in ${JavaInterop.shortName(jm.declaringClass.name)}: $shown", m.decl.pos)
            return true
        }
        usesJava = true
        javaOverrides[m] = match.first
        if (!m.decl.isOverride) error("'${m.decl.name}' is already in ${JavaInterop.shortName(match.first.declaringClass.name)}. Mark it 'override' to replace it", m.decl.pos)
        val javaRet = JavaInterop.type(match.first.genericReturnType, varsFor(info.type(), match.first.declaringClass))
        if (!u.assignable(mine.ret, javaRet)) {
            error("'${m.decl.name}' must return ${show(javaRet)}, like in ${JavaInterop.shortName(match.first.declaringClass.name)}", m.decl.pos)
        }
        return true
    }

    /** A class must implement the abstract methods of the Java classes and interfaces it extends. */
    private fun checkJavaAbstract(info: ClassInfo) {
        val supers = javaSupers(info.type()).mapNotNull { loader.java.find(it.name) }
        if (supers.isEmpty()) return
        val implemented = info.methods.values.mapNotNull { javaOverrides[it] }.map { it.name to it.parameterTypes.toList() }.toMutableSet()
        // ...and what the Java superclass already implements
        val javaSuperclass = supers.firstOrNull { !it.isInterface }
        javaSuperclass?.methods?.filter { !java.lang.reflect.Modifier.isAbstract(it.modifiers) }?.forEach { implemented += it.name to it.parameterTypes.toList() }
        for (c in supers) {
            for (jm in c.methods) {
                if (!java.lang.reflect.Modifier.isAbstract(jm.modifiers) || jm.isSynthetic) continue
                if ((jm.name to jm.parameterTypes.toList()) in implemented) continue
                if (Any::class.java.methods.any { it.name == jm.name && it.parameterTypes.contentEquals(jm.parameterTypes) }) continue
                val params = jm.genericParameterTypes.joinToString(", ") { show(JavaInterop.type(it, emptyMap())) }
                error("${info.name} must implement '${jm.name}($params)' from ${JavaInterop.shortName(jm.declaringClass.name)}", info.decl.pos)
                val named = jm.parameters.mapIndexed { i, p ->
                    "${if (p.isNamePresent) p.name else "p${i + 1}"}: ${show(JavaInterop.type(jm.genericParameterTypes[i], emptyMap()))}"
                }.joinToString(", ")
                missingMembers.getOrPut(info.decl.pos) { mutableListOf() } +=
                    "override fn ${jm.name}($named): ${show(JavaInterop.type(jm.genericReturnType, emptyMap()))} = panic(\"Not written yet\")"
                implemented += jm.name to jm.parameterTypes.toList()
            }
        }
    }

    // ---- Annotations ----

    private fun checkAnnotations(decl: Any, annotations: List<Annotation>, target: java.lang.annotation.ElementType) {
        if (annotations.isEmpty()) return
        val resolved = mutableListOf<ResolvedAnnotation>()
        for (a in annotations) {
            val c = (scope.lookup(a.name) as? JavaClassSym)?.c ?: loader.java.find(a.name)
            if (c == null) {
                error("Unknown annotation '@${a.name}'. Import its Java class, like: jimport org.example.${a.name}", a.pos)
                continue
            }
            usesJava = true
            if (!c.isAnnotation) {
                error("'${a.name}' isn't an annotation", a.pos)
                continue
            }
            val allowed = c.getAnnotation(java.lang.annotation.Target::class.java)?.value
            if (allowed != null && target !in allowed) {
                val where = mapOf(java.lang.annotation.ElementType.TYPE to "classes", java.lang.annotation.ElementType.METHOD to "methods and functions",
                    java.lang.annotation.ElementType.FIELD to "properties")
                error("@${a.name} can't be used on ${where[target]}", a.pos)
                continue
            }
            val values = mutableListOf<Pair<String, Any>>()
            for ((name, expr) in a.args) {
                val element = c.declaredMethods.firstOrNull { it.name == name } ?: run {
                    error("@${a.name} has no element '$name'${didYouMean(name, c.declaredMethods.map { it.name })}", expr.pos)
                    null
                } ?: continue
                annotationValue(expr, element.returnType)?.let { values += name to it }
            }
            for (element in c.declaredMethods) {
                if (element.defaultValue == null && a.args.none { it.first == element.name }) {
                    error("@${a.name} needs a value for '${element.name}'", a.pos)
                }
            }
            resolved += ResolvedAnnotation(c, values, null)
        }
        annotationsOf[decl] = resolved
    }

    /** A constant for an annotation element of Java type [type]: a literal, an enum constant, or a list of them for arrays. */
    private fun annotationValue(e: Expr, type: Class<*>): Any? {
        fun fail(): Any? {
            error("An annotation value must be a constant (a number, string, true/false, or a Java enum constant)", e.pos)
            return null
        }
        if (type.isArray) {
            val items = if (e is ListLit) e.items else listOf(e)
            return items.map { annotationValue(it, type.componentType) ?: return null }
        }
        val negative = e is Unary && e.op.type == MINUS
        val lit = if (negative) (e as Unary).operand else e
        return when {
            type == String::class.java -> if (e is StringLit) e.value else fail()
            type == Boolean::class.javaPrimitiveType -> if (e is BoolLit) e.value else fail()
            type == Char::class.javaPrimitiveType -> if (e is CharLit) e.value else fail()
            type == Long::class.javaPrimitiveType || type == Int::class.javaPrimitiveType ||
                type == Short::class.javaPrimitiveType || type == Byte::class.javaPrimitiveType ->
                if (lit is IntLit) (if (negative) -lit.value else lit.value) else fail()
            type == Double::class.javaPrimitiveType || type == Float::class.javaPrimitiveType -> when (lit) {
                is FloatLit -> if (negative) -lit.value else lit.value
                is IntLit -> (if (negative) -lit.value else lit.value).toDouble()
                else -> fail()
            }
            type.isEnum -> {
                val name = when {
                    e is Get && e.obj is Variable && ((scope.lookup(e.obj.name) as? JavaClassSym)?.c == type) -> e.name
                    else -> return fail()
                }
                if (type.enumConstants.none { (it as Enum<*>).name == name }) {
                    error("${JavaInterop.shortName(type.name)} has no constant '$name'", e.pos)
                    null
                } else JavaEnumConstant(type, name)
            }
            else -> {
                error("Annotation values of type ${type.simpleName} aren't supported yet", e.pos)
                null
            }
        }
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
                lambdaScope.symbols[p.name] = VarSym(type, mutable = false, declaredType = p.type != null, name = p.name, pos = p.pos)
                this@Checker.paramTypes[p] = type
                paramTypes += type
            }
        }

        val retExpected = exp?.ret
        val returnsValue = retExpected == null || norm(retExpected) != Types.UNIT
        fnStack.addLast(FnContext("lambda", ErrorType, isLambda = true))
        val bodyType = try {
            checkBlock(lam.body, if (returnsValue) retExpected else null, used = returnsValue, newScope = lambdaScope)
        } finally {
            fnStack.removeLast()
        }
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
            warnUnused(armScope)
        }

        if (subject == null) {
            if (!coverage.catchAll) error("A 'match' without a subject needs a '_ ->' branch for when nothing else is true", expr.pos)
        } else {
            val missing = coverage.missing(subject, this)
            if (missing != null) {
                error(missing, expr.pos)
                // For the editor's "add the missing branches": each case as a pattern (a variant's name alone
                // matches all of its values, and leaves no unused names behind)
                Regex("""Missing: (.*?)\. Add""").find(missing)?.groupValues?.get(1)?.split(", ")?.let { missingCases[expr.pos] = it }
            }
        }

        if (armTypes.all { norm(it) == Types.NOTHING }) return Types.NOTHING
        if (!used) return Types.UNIT
        if (expected != null && armTypes.all { u.assignable(it, expected) }) return expected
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
                s is SimpleType && checker.javaClass(s.name)?.isEnum == true -> {
                    val c = checker.javaClass(s.name)!!
                    checker.javaEnumConstants(c).filter { it !in variants }.forEach { missing += JavaInterop.shortName(c.name) + "." + it }
                }
                s is SimpleType && checker.isDataName(s.name) -> if (s.name !in variants) missing += s.name
                else -> return "'match' doesn't cover every ${show(s)}${if (missing.isEmpty()) "" else " or null"}. Add a '_ ->' branch"
            }
            if (missing.isEmpty()) return null
            return "'match' doesn't cover every case. Missing: ${missing.joinToString(", ")}. Add ${if (missing.size == 1) "it" else "them"} or a '_ ->' branch"
        }
    }

    /** A data type, enum or class: one in scope, or else any in the program (type names are unique across files). */
    private fun zynType(name: String): Any? = scope.lookupZynType(name) ?: allTypes[name]

    fun enumInfo(name: String) = zynType(name) as? EnumInfo
    fun dataInfo(name: String) = zynType(name) as? DataInfo
    fun classInfo(name: String) = zynType(name) as? ClassInfo

    /** The class that declares property [name] of class type [t] (which may inherit it). */
    fun propertyOwner(t: SimpleType, name: String): ClassInfo? {
        val info = classInfoOf(t) ?: return null
        if (info.properties.containsKey(name)) return info
        return info.superclass?.let { propertyOwner(it, name) }
    }

    /** The class's version of method [name]: its own, or inherited (for super calls and dispatch). */
    fun findMethodInfo(t: SimpleType, name: String): MethodInfo? = findMethod(t, name)?.first

    /** A Java class by its full name, from the program's classpath. */
    fun javaClass(name: String): Class<*>? = loader.java.find(name)

    /** The signature of a method, with its declaring class's type parameters as they are. */
    fun methodSigOf(m: MethodInfo): Sig = sigOf(m.sym)
    fun isDataName(name: String) = zynType(name) is DataInfo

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
        patternTypes[p] = subject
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
                    scope.symbols[p.name] = VarSym(subject, mutable = false, declaredType = false, warnAs = UnusedKind.PATTERN, name = p.name, pos = p.pos)
                    return
                }
                when (val sym = scope.lookup(p.name)) {
                    null -> error("Unknown variant or type '${p.name}' in pattern${didYouMean(p.name, visibleNames().filter { it[0].isUpperCase() })}", p.pos)
                    is AmbiguousSym -> ambiguous(sym, p.pos)
                    is UnitVariantSym -> {
                        patternTargets[p] = sym.variant
                        declPos(sym)?.let { definitions[p] = it }
                        checkVariantSubject(sym.variant.enum.name, p.name, subject, p.pos)
                    }
                    is ConstructorSym -> {
                        (sym.data ?: sym.variant)?.let { patternTargets[p] = it }
                        declPos(sym)?.let { definitions[p] = it }
                        if (sym.klass != null) {
                            error("Classes can't be used as patterns. Use 'is': match { x is ${p.name} -> ... }", p.pos)
                            return
                        }
                        val owner = sym.variant?.enum?.name ?: sym.data!!.name
                        checkVariantSubject(owner, p.name, subject, p.pos)
                    }
                    is VarSym -> if (patternTargets.put(p, sym.type) == null && !u.assignable(sym.type, nonNull(subject)) && !u.assignable(nonNull(subject), sym.type)) {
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

    /** `DayOfWeek.MONDAY`: a constant of a Java enum. */
    private fun checkJavaEnumPattern(p: ConstructorPattern, c: Class<*>, subject: Type) {
        val shown = p.path.joinToString(".")
        val constants = javaEnumConstants(c)
        if (p.path[1] !in constants) {
            error("${JavaInterop.shortName(c.name)} has no constant '${p.path[1]}'${didYouMean(p.path[1], constants)}", p.pos)
            return
        }
        if (p.args != null) error("'$shown' has no fields to match", p.pos)
        usesJava = true
        patternTargets[p] = c.getField(p.path[1])
        val s = nonNull(subject)
        if (s !is ErrorType && s !is VarType && !(s is SimpleType && s.name == c.name)) {
            error("'$shown' is a ${JavaInterop.shortName(c.name)}, but the value being matched is a ${show(subject)}", p.pos)
        }
    }

    /** The names of a Java enum's constants, in order. */
    fun javaEnumConstants(c: Class<*>): List<String> = c.enumConstants.orEmpty().map { (it as Enum<*>).name }

    private fun checkConstructorPattern(p: ConstructorPattern, subject: Type) {
        val shown = p.path.joinToString(".")
        val target: Sym? = when (p.path.size) {
            1 -> scope.lookup(p.path[0])
            2 -> {
                val javaEnum = (scope.lookup(p.path[0]) as? JavaClassSym)?.c?.takeIf { it.isEnum }
                if (javaEnum != null) return checkJavaEnumPattern(p, javaEnum, subject)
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
            null -> error("Unknown variant or type '$shown' in pattern${didYouMean(shown, visibleNames().filter { it[0].isUpperCase() })}", p.pos)
            is AmbiguousSym -> ambiguous(target, p.pos)
            is UnitVariantSym -> {
                patternTargets[p] = target.variant
                variantDecls[target.variant]?.let { definitions[p] = it }
                if (!p.args.isNullOrEmpty()) error("'$shown' has no fields to match", p.pos)
                checkVariantSubject(target.variant.enum.name, shown, subject, p.pos)
            }
            is ConstructorSym -> {
                (target.data ?: target.variant)?.let { patternTargets[p] = it }
                declPos(target)?.let { definitions[p] = it }
                if (target.klass != null) {
                    error("Classes can't be used as patterns. Use 'is': match { x is $shown -> ... }", p.pos)
                    return
                }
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
