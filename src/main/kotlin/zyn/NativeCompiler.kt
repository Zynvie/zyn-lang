package zyn

import zyn.TokenType.*

/*
 * The native compiler: turns a type-checked Zyn file into C code, which Zig's C compiler turns into
 * an executable (see NativeBuild.kt). It works like Compiler.kt (the JVM one) and must behave the same.
 *
 *   top-level fn      → a C function (plus a small wrapper that counts nested calls)
 *   top-level let/var → a global variable
 *   top-level code    → zyn_run(), started by main() through the runtime (runtime/zyn.c)
 *
 * Expressions that need statements inside them use GNU statement expressions: ({ ...; value; }).
 * Zig's C compiler (clang) supports them.
 */

/** Where `continue` and `break` jump to in a loop. */
private class NativeLoop(val continueLabel: String, val breakLabel: String)

/**
 * A variable in the generated C: [c] reads or writes it, [storage] is the C type it's kept as
 * (ZynVal for cells), [cell] is its ZynVal* for a `var` that lambdas share, and [nested] is set for a
 * fn declared inside another.
 */
private data class NVar(val c: String, val type: Type, val storage: String, val cell: String? = null, val nested: FnDecl? = null)

/** Something the type checker allows but the native compiler can't handle: a gap in Zyn. */
@Suppress("UNUSED_PARAMETER")
private fun nativeNotYet(what: String, milestone: String, pos: Pos): Nothing =
    throw compileError("The native compiler can't handle $what yet. 'zyn run' can run it (please report this as a bug)", pos)

class NativeCompiler(private val checker: Checker, private val file: String) {
    private val out = StringBuilder()
    private val literals = mutableListOf<String>() // C names of cached string literals

    /** Top-level let/vars of every file → their C global, and each file's by name (for match patterns). */
    private val globals = java.util.IdentityHashMap<LetStmt, NVar>()
    /** The same globals in the order they're declared, so the C text is the same every time. */
    private val globalList = mutableListOf<NVar>()
    private val fileGlobals = mutableMapOf<String, MutableMap<String, LetStmt>>()

    /** The program's files: an error's line number says which one (see ZYN_FILE_LINES in zyn.h). */
    private val fileNumbers = mutableMapOf<String, Int>()
    private val fileNames = mutableListOf<String>()

    /** The file being compiled ("" for the main file, PRELUDE_FILE, or a module's file). */
    private var currentFile = ""

    /** A line number for the C code: lines of imported files carry the file's number. */
    private fun ln(pos: Pos): Int = (fileNumbers[pos.file] ?: 0) * 1_000_000 + pos.line

    /** C functions made for lambdas, nested fns and fns used as values. */
    private val lambdaPrototypes = StringBuilder()
    private val lambdaBodies = StringBuilder()
    private val fnRefs = mutableMapOf<String, String>()

    /** Data types and variants → the C name of their shape, and their declared fields (for defaults). */
    private val shapes = java.util.IdentityHashMap<Any, String>()
    private val recordParams = java.util.IdentityHashMap<Any, List<Param>>()
    private val shapeText = StringBuilder()

    private fun addShape(cName: String, info: Any, typeName: String, name: String, params: List<Param>, isVariant: Boolean) {
        shapes[info] = cName
        recordParams[info] = params
        val fields = if (params.isEmpty()) "NULL" else {
            shapeText.appendLine("static const char* const ${cName}_fields[] = {${params.joinToString(", ") { cString(it.name) }}};")
            "${cName}_fields"
        }
        shapeText.appendLine("static const ZynShape $cName = {${cString(typeName)}, ${cString(name)}, ${params.size}, $fields, $isVariant};")
    }

    private fun shape(info: Any, pos: Pos): String =
        shapes[info] ?: throw compileError("This type was never declared", pos)
    /** The main file's fns by name (for main()), and every top-level fn's C name. */
    private val functions = mutableMapOf<String, FnDecl>()
    private val fnNames = java.util.IdentityHashMap<FnDecl, String>()
    private var counter = 0

    /** Classes and interfaces, and the C text made for them. */
    private val classDecls = mutableListOf<ClassDecl>()
    private val classPrototypes = StringBuilder()
    private val classTables = StringBuilder()
    private val classBodies = StringBuilder()

    /** Each method name in the program gets a vtable slot. */
    private val slots = LinkedHashMap<String, Int>()

    /** Extension functions: their C names (overloads for different receivers get different names). */
    private val extensionNames = java.util.IdentityHashMap<FnDecl, String>()
    private val sigToDecl by lazy { java.util.IdentityHashMap<Sig, FnDecl>().also { m -> checker.fnSigs.forEach { (d, sig) -> m[sig] = d } } }

    /** The C name of a top-level fn or extension function. */
    private fun cName(fn: FnDecl) = fnNames[fn] ?: extensionNames[fn] ?: throw compileError("'${fn.name}' was never declared", fn.pos)

    /** The prefix for a file's C names: none for the main file, m1_, m2_, ... for the others. */
    private fun prefix(fileKey: String) = if (fileKey == "") "" else "m${fileNumbers.getValue(fileKey)}_"

    private fun fresh(prefix: String) = "${prefix}_${counter++}"

    /**
     * Compiles a program's files (the prelude, the imported files in the order they first run, then the
     * main file) to the text of one C file. With [testMode], main() runs the main file's tests instead.
     */
    fun compile(files: List<ProgramFile>, testMode: Boolean = false): String {
        val main = files.single { it.key == "" }
        fileNumbers[file] = 0
        fileNames += file
        for (f in files) if (f.key != "") {
            fileNumbers[f.name] = fileNames.size
            fileNames += f.name
        }
        for (f in files) declare(f)

        for (c in classDecls) for (name in (checker.declInfos.getValue(c) as ClassInfo).methods.keys) slots.getOrPut(name) { slots.size }
        val body = StringBuilder()
        for (f in files) {
            currentFile = f.key
            for (fn in f.statements.filterIsInstance<FnDecl>()) body.append(function(fn))
        }
        currentFile = ""
        compileClasses()
        for (f in files) {
            currentFile = f.key
            body.append(runFunction(f))
        }
        currentFile = ""
        if (testMode) body.append(testFunctions(main))

        out.appendLine("// Generated by Zyn $ZYN_VERSION from $file. Don't edit; change the .zyn file instead.")
        out.appendLine("#include \"zyn.h\"")
        out.appendLine()
        for (lit in literals) out.appendLine("static ZynString* $lit;")
        out.append(shapeText)
        for (v in globalList) out.appendLine("static ${v.storage} ${v.c};")
        for (f in files) for (fn in f.statements.filterIsInstance<FnDecl>()) out.appendLine(prototype(fn) + ";")
        for (f in files) if (f.key != "") out.appendLine("static void zyn_init_${fileNumbers.getValue(f.name)}(void);")
        out.append(classPrototypes)
        out.append(classTables)
        out.append(lambdaPrototypes)
        out.appendLine()
        out.append(lambdaBodies)
        out.append(classBodies)
        out.append(body)
        out.appendLine("static const char* const zyn_file_names[] = {${fileNames.joinToString(", ") { cString(it) }}};")
        out.appendLine()
        out.appendLine("int main(int argc, char** argv) {")
        out.appendLine("    zyn_set_args(argc, argv);")
        out.appendLine("    zyn_file = ${cString(file)};")
        out.appendLine("    zyn_files = zyn_file_names;")
        out.appendLine("    zyn_nfiles = ${fileNames.size};")
        // Globals that may point into the heap, for the garbage collector
        for (lit in literals) out.appendLine("    zyn_gc_root(&$lit, sizeof $lit);")
        for (v in globalList) if (v.storage == "ZynVal" || v.storage == "ZynString*") out.appendLine("    zyn_gc_root(&${v.c}, sizeof ${v.c});")
        if (testMode) {
            val n = main.statements.count { it is TestDecl }
            out.appendLine("    return zyn_start_tests(zyn_test_init, $n, ${if (n == 0) "NULL" else "zyn_test_names"}, ${if (n == 0) "NULL" else "zyn_tests"}, ${cString(file)});")
        } else {
            out.appendLine("    return zyn_start(zyn_run);")
        }
        out.appendLine("}")
        return out.toString()
    }

    /** Registers a file's declarations: C names for its fns and globals, shapes for its types. */
    private fun declare(f: ProgramFile) {
        currentFile = f.key
        val pre = prefix(f.key)
        val lets = fileGlobals.getOrPut(f.key) { mutableMapOf() }
        for (stmt in f.statements) {
            when (stmt) {
                is FnDecl -> {
                    if (stmt.receiver != null) extensionNames[stmt] = "zx_${stmt.name}_${extensionNames.size}"
                    else fnNames[stmt] = "zf_$pre${stmt.name}"
                    if (stmt.receiver == null && f.key == "") functions[stmt.name] = stmt
                }
                is LetStmt -> {
                    val type = checker.letTypes.getValue(stmt)
                    globals[stmt] = NVar("zg_$pre${stmt.name}", type, cType(type, stmt.pos)).also { globalList += it }
                    lets[stmt.name] = stmt
                }
                is DataDecl -> addShape("zshape_$pre${stmt.name}", checker.declInfos.getValue(stmt), stmt.name, stmt.name, stmt.fields, false)
                is EnumDecl -> {
                    val info = checker.declInfos.getValue(stmt) as EnumInfo
                    for ((v, decl) in info.variants.zip(stmt.variants)) {
                        addShape("zshape_$pre${stmt.name}_${v.name}", v, stmt.name, v.name, decl.fields ?: emptyList(), true)
                    }
                }
                is ClassDecl -> classDecls += stmt
                else -> {}
            }
        }
        currentFile = ""
    }

    // ---- Types -------------------------------------------------------------

    /** The C type for storing a value of type [t]. */
    private fun cType(t: Type, pos: Pos): String = when (val n = norm(t)) {
        Types.INT -> "int64_t"
        Types.FLOAT -> "double"
        Types.BOOL -> "bool"
        Types.CHAR -> "uint32_t"
        Types.STRING -> "ZynString*"
        Types.UNIT -> "ZynUnit"
        // Collections, ranges, nullable values and generic values are ZynVals
        else -> when {
            n is NullableType || n is VarType || n is ParamType || n == Types.ANY || n is FnType -> "ZynVal"
            n is SimpleType && n.name in setOf("List", "MutableList", "Map", "MutableMap", "Range", "Iterable") -> "ZynVal"
            n is SimpleType && (checker.dataInfo(n.name) != null || checker.enumInfo(n.name) != null || checker.classInfo(n.name) != null) -> "ZynVal"
            else -> nativeNotYet("values of type ${show(n)}", milestoneFor(n), pos)
        }
    }

    /** Converts [code] of C type [from] to the C type [to], boxing into or unboxing out of ZynVal. */
    private fun adapt(code: String, from: String, to: String): String = when {
        from == to -> code
        to == "void" -> "(void)($code)"
        to == "ZynVal" -> when (from) {
            "int64_t" -> "zyn_v_int($code)"
            "double" -> "zyn_v_float($code)"
            "bool" -> "zyn_v_bool($code)"
            "uint32_t" -> "zyn_v_char($code)"
            "ZynString*" -> "zyn_v_str($code)"
            "ZynUnit" -> "({ (void)($code); zyn_v_unit(); })"
            else -> "({ (void)($code); zyn_v_unit(); })" // void: a Unit value
        }
        from == "ZynVal" -> when (to) {
            "int64_t" -> "zyn_as_int($code)"
            "double" -> "zyn_as_float($code)"
            "bool" -> "zyn_as_bool($code)"
            "uint32_t" -> "zyn_as_char($code)"
            "ZynString*" -> "zyn_as_str($code)"
            else -> "((ZynUnit)0)"
        }
        from == "int64_t" && to == "double" -> "((double)($code))"
        from == "void" && to == "ZynUnit" -> "({ (void)($code); (ZynUnit)0; })"
        else -> code
    }

    private fun functionTypeOf(fn: FnDecl): FnType {
        val sig = checker.fnSigs.getValue(fn)
        return FnType(sig.params.map { it.type }, sig.ret)
    }

    /** The C type for a function's result: Unit and Nothing return nothing. */
    private fun cReturn(t: Type, pos: Pos): String = when (norm(t)) {
        Types.UNIT, Types.NOTHING -> "void"
        else -> cType(t, pos)
    }

    private fun milestoneFor(t: Type): String = when {
        t is SimpleType && (checker.isDataName(t.name) || checker.enumInfo(t.name) != null) -> "N4"
        else -> "N5"
    }

    private fun typeOf(e: Expr): Type = checker.exprTypes[e] ?: throw compileError("This expression was never type-checked", e.pos)
    private fun isNothing(e: Expr) = norm(typeOf(e)) == Types.NOTHING
    private fun isUnit(t: Type) = norm(t) == Types.UNIT || norm(t) == Types.NOTHING

    // ---- Functions -----------------------------------------------------------

    private fun prototype(fn: FnDecl, suffix: String = ""): String {
        val sig = checker.fnSigs.getValue(fn)
        val receiver = sig.receiver?.let { listOf("${cType(it, fn.pos)} ${if (suffix.isEmpty()) "pr" else "zl_this"}") } ?: emptyList()
        val params = receiver + sig.params.mapIndexed { i, p -> "${cType(p.type, fn.pos)} ${if (suffix.isEmpty()) "p$i" else "zl_${p.name}_$i"}" }
        return "static ${cReturn(sig.ret, fn.pos)} ${cName(fn)}$suffix(${params.joinToString(", ").ifEmpty { "void" }})"
    }

    /** Each fn becomes a body function and a wrapper that counts how deep calls go. */
    private fun function(fn: FnDecl): String {
        val sig = checker.fnSigs.getValue(fn)
        val ret = cReturn(sig.ret, fn.pos)
        val gen = Gen(fn.name, returnCType = ret, cellNames = FreeVars.capturedInside(fn.body.statements))
        sig.receiver?.let { gen.thisVar = NVar("zl_this", it, cType(it, fn.pos)) } // in an extension function, `this` is the receiver
        fn.params.forEachIndexed { i, p -> gen.declareNamed(p.name, "zl_${p.name}_$i", sig.params[i].type) }

        val sb = StringBuilder()
        sb.appendLine(prototype(fn, "_body") + " {")
        if (fn.expressionBody) {
            val expr = (fn.body.statements.single() as ExprStmt).expr
            val value = gen.expr(expr)
            if (ret == "void") sb.appendLine("    $value;") else sb.appendLine("    return ${gen.adaptPublic(value, gen.wantedPublic(expr), ret)};")
        } else {
            gen.statements(fn.body.statements, sb, "    ")
            if (ret != "void") sb.appendLine("    zyn_error(\"Runtime error\", \"'${fn.name}' reached its end without returning a value\", ${ln(fn.pos)});")
        }
        sb.appendLine("}")

        val args = (listOfNotNull(sig.receiver?.let { "pr" }) + sig.params.indices.map { "p$it" }).joinToString(", ")
        sb.appendLine(prototype(fn) + " {")
        sb.appendLine("    zyn_enter(${ln(fn.pos)});")
        if (ret == "void") {
            sb.appendLine("    ${cName(fn)}_body($args);")
            sb.appendLine("    zyn_depth--;")
        } else {
            sb.appendLine("    $ret result = ${cName(fn)}_body($args);")
            sb.appendLine("    zyn_depth--;")
            sb.appendLine("    return result;")
        }
        sb.appendLine("}")
        sb.appendLine()
        return sb.toString()
    }

    /** Calls the init function of each file [fileKey] imports, in order (each runs once). */
    private fun initImports(fileKey: String, sb: StringBuilder) {
        for (f in checker.importsOf[fileKey] ?: emptyList()) sb.appendLine("    zyn_init_${fileNumbers.getValue(f)}();")
    }

    /**
     * The main file's zyn_run(): its imports, its top-level code, then main() if there is one.
     * An imported file's zyn_init_N() runs its imports and its top-level code the first time it's called.
     */
    private fun runFunction(f: ProgramFile): String {
        val sb = StringBuilder()
        val isMain = f.key == ""
        if (isMain) {
            sb.appendLine("static void zyn_run(void) {")
        } else {
            sb.appendLine("static void zyn_init_${fileNumbers.getValue(f.name)}(void) {")
            sb.appendLine("    static bool started = false;")
            sb.appendLine("    if (started) return;")
            sb.appendLine("    started = true;")
        }
        if (isMain) mainProblem(f.statements)?.let { (message, pos) ->
            sb.appendLine("    zyn_error(\"Runtime error\", ${cString(message)}, ${ln(pos)});")
        }
        initImports(f.key, sb)
        val code = f.statements.filter { it !is FnDecl && it !is TestDecl && it !is ClassDecl && it !is ImportStmt }
        val gen = Gen("zyn_run", topLevel = true, cellNames = FreeVars.capturedInside(code))
        gen.statements(code, sb, "    ")
        if (isMain) functions["main"]?.let { main ->
            // fn main() or fn main(args: List<String>)
            sb.appendLine(if (main.params.size == 1) "    (void)zf_main(zs_fn_args__(0));" else "    (void)zf_main();")
        }
        sb.appendLine("}")
        sb.appendLine()
        return sb.toString()
    }

    /** For `zyn test`: zyn_test_init() runs the imports and the top-level let/vars, then each test is a function. */
    private fun testFunctions(main: ProgramFile): String {
        val sb = StringBuilder()
        sb.appendLine("static void zyn_test_init(void) {")
        initImports("", sb)
        val lets = main.statements.filterIsInstance<LetStmt>()
        Gen("zyn_test_init", topLevel = true, cellNames = FreeVars.capturedInside(lets)).statements(lets, sb, "    ")
        sb.appendLine("}")
        sb.appendLine()
        val tests = main.statements.filterIsInstance<TestDecl>()
        for ((i, t) in tests.withIndex()) {
            sb.appendLine("static void zyn_test_$i(void) {")
            Gen("test", cellNames = FreeVars.capturedInside(t.body.statements)).statements(t.body.statements, sb, "    ")
            sb.appendLine("}")
            sb.appendLine()
        }
        if (tests.isNotEmpty()) {
            sb.appendLine("static const char* const zyn_test_names[] = {${tests.joinToString(", ") { cString(it.name) }}};")
            sb.appendLine("static void (*const zyn_tests[])(void) = {${tests.indices.joinToString(", ") { "zyn_test_$it" }}};")
        }
        return sb.toString()
    }

    // ---- Classes -----------------------------------------------------------------

    private fun superInfo(info: ClassInfo) = info.superclass?.let { checker.classInfo(it.name) }

    /** All fields in the order they're set up, the superclass's first: the layout of an object. */
    private fun allFields(info: ClassInfo): List<Pair<ClassInfo, PropInfo>> =
        (superInfo(info)?.let(::allFields) ?: emptyList()) + info.properties.values.map { info to it }

    private fun fieldIndex(owner: ClassInfo, name: String) = allFields(owner).indexOfFirst { it.second.name == name }

    /** Every class and interface [info] extends, directly or not. */
    private fun ancestors(info: ClassInfo): Set<String> {
        val result = linkedSetOf<String>()
        for (s in listOfNotNull(info.superclass) + info.interfaces) {
            val si = checker.classInfo(s.name) ?: continue
            result += si.name
            result += ancestors(si)
        }
        return result
    }

    private fun methodFn(m: MethodInfo) = "zm_${m.owner.name}_${m.decl.name}"

    /** A class's toString() (not an interface's), if it or a superclass has one. */
    private fun toStringOf(info: ClassInfo): MethodInfo? =
        info.methods["toString"]?.takeIf { it.decl.params.isEmpty() && !it.decl.isAbstract } ?: superInfo(info)?.let(::toStringOf)

    private fun compileClasses() {
        val infos = classDecls.map { checker.classInfo(it.name)!! }
        for (info in infos) {
            if (!info.isInterface) {
                classPrototypes.appendLine("static const ZynClass zclass_${info.name};")
                classPrototypes.appendLine("static ZynVal zc_${info.name}(ZynVal* args);")
                classPrototypes.appendLine("static void zi_${info.name}(ZynVal self, ZynVal* args);")
            }
            for (m in info.methods.values) {
                if (!m.decl.isAbstract) classPrototypes.appendLine("static ZynVal ${methodFn(m)}(ZynVal self, ZynVal* args);")
            }
        }
        for (info in infos) {
            for (m in info.methods.values) if (!m.decl.isAbstract) method(info, m)
            if (info.isInterface) continue
            constructor(info)
            classTable(info)
        }
    }

    private fun classTable(info: ClassInfo) {
        val n = info.name
        val type = info.type()
        val vtable = slots.keys.map { name ->
            checker.findMethodInfo(type, name)?.takeIf { !it.decl.isAbstract }?.let(::methodFn) ?: "NULL"
        }
        val supers = ancestors(info)
        val fields = allFields(info).map { it.second.name }
        val t = classTables
        if (supers.isNotEmpty()) t.appendLine("static const char* const zclass_${n}_supers[] = {${supers.joinToString(", ") { cString(it) }}};")
        if (fields.isNotEmpty()) t.appendLine("static const char* const zclass_${n}_fields[] = {${fields.joinToString(", ") { cString(it) }}};")
        t.appendLine("static const ZynMethod zclass_${n}_vtable[] = {${vtable.ifEmpty { listOf("NULL") }.joinToString(", ")}};")
        t.appendLine("static const ZynClass zclass_$n = {${cString(n)}, ${supers.size}, ${if (supers.isEmpty()) "NULL" else "zclass_${n}_supers"}, " +
            "${fields.size}, ${if (fields.isEmpty()) "NULL" else "zclass_${n}_fields"}, zclass_${n}_vtable, ${toStringOf(info)?.let(::methodFn) ?: "NULL"}};")
    }

    /** A method: `this` and boxed arguments in, a boxed result out. */
    private fun method(info: ClassInfo, m: MethodInfo) {
        val decl = m.decl
        val sig = checker.methodSigOf(m)
        val isUnit = isUnit(sig.ret)
        val gen = Gen(decl.name, returnCType = "ZynVal", cellNames = FreeVars.capturedInside(decl.body.statements), boxedReturn = true, unitReturn = isUnit)
        gen.thisVar = NVar("self", info.type(), "ZynVal")
        val sb = classBodies
        sb.appendLine("static ZynVal ${methodFn(m)}(ZynVal self, ZynVal* args) {")
        sb.appendLine("    (void)self; (void)args;")
        for ((i, p) in decl.params.withIndex()) {
            val pc = cType(sig.params[i].type, decl.pos)
            sb.appendLine("    $pc zl_${p.name}_$i = ${adapt("args[$i]", "ZynVal", pc)};")
            gen.declareNamed(p.name, "zl_${p.name}_$i", sig.params[i].type)
        }
        if (decl.expressionBody) {
            val expr = (decl.body.statements.single() as ExprStmt).expr
            if (isUnit) {
                sb.appendLine("    (void)(${gen.expr(expr)});")
                sb.appendLine("    return zyn_v_unit();")
            } else {
                sb.appendLine("    return ${gen.boxedPublic(expr)};")
            }
        } else {
            gen.statements(decl.body.statements, sb, "    ")
            if (isUnit) sb.appendLine("    return zyn_v_unit();")
            else sb.appendLine("    zyn_error(\"Runtime error\", \"'${decl.name}' reached its end without returning a value\", ${ln(decl.pos)});")
        }
        sb.appendLine("}")
        sb.appendLine()
    }

    /**
     * zc_Name makes the object and runs zi_Name: the superclass's zi first, then the
     * properties and init blocks in order.
     */
    private fun constructor(info: ClassInfo) {
        val decl = info.decl
        val n = info.name
        val sig = info.ctorSig!!
        val code = decl.members.flatMap { m -> when (m) { is LetStmt -> listOf(ExprStmt(m.value, m.pos)); is InitBlock -> m.body.statements; else -> emptyList() } }
        val gen = Gen(n, cellNames = FreeVars.capturedInside(code))
        gen.thisVar = NVar("self", info.type(), "ZynVal")
        val sb = classBodies
        sb.appendLine("static void zi_$n(ZynVal self, ZynVal* args) {")
        sb.appendLine("    (void)args;")
        for ((i, cp) in decl.params.withIndex()) {
            val pc = cType(sig.params[i].type, decl.pos)
            sb.appendLine("    $pc zl_${cp.param.name}_$i = ${adapt("args[$i]", "ZynVal", pc)};")
            gen.declareNamed(cp.param.name, "zl_${cp.param.name}_$i", sig.params[i].type)
        }
        val superRef = decl.supers.firstOrNull { it.args != null }
        val sup = superInfo(info)
        if (superRef != null && sup != null) {
            val superArgs = gen.orderedArgs(sup.ctorSig!!.params.map { it.name }, superRef.args!!, superRef.named,
                sup.decl.params.map { it.param.default }, superRef.pos)
            sb.appendLine("    ${superArgs.first}zi_${sup.name}(self, ${superArgs.second});")
        }
        for ((i, cp) in decl.params.withIndex()) {
            if (cp.property) sb.appendLine("    zyn_oset(self, ${fieldIndex(info, cp.param.name)}, ${adapt("zl_${cp.param.name}_$i", cType(sig.params[i].type, decl.pos), "ZynVal")});")
        }
        for (member in decl.members) {
            when (member) {
                is LetStmt -> sb.appendLine("    zyn_oset(self, ${fieldIndex(info, member.name)}, ${gen.boxedPublic(member.value)});")
                is InitBlock -> gen.blockPublic(member.body, sb, "    ")
                else -> {}
            }
        }
        sb.appendLine("}")
        sb.appendLine()
        sb.appendLine("static ZynVal zc_$n(ZynVal* args) {")
        sb.appendLine("    ZynVal self = zyn_object(&zclass_$n);")
        sb.appendLine("    zi_$n(self, args);")
        sb.appendLine("    return self;")
        sb.appendLine("}")
        sb.appendLine()
    }

    // ---- C text helpers ------------------------------------------------------

    /** A C string literal for [s], as UTF-8, with everything unusual escaped. */
    private fun cString(s: String): String {
        val sb = StringBuilder("\"")
        for (b in s.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            when {
                c == '"'.code -> sb.append("\\\"")
                c == '\\'.code -> sb.append("\\\\")
                c == '?'.code -> sb.append("\\?") // avoids C trigraphs
                c in 0x20..0x7E -> sb.append(c.toChar())
                else -> sb.append("\\").append(Integer.toOctalString(c).padStart(3, '0'))
            }
        }
        return sb.append("\"").toString()
    }

    private fun literal(s: String): String {
        val name = "zs_${literals.size}"
        literals += name
        val bytes = s.toByteArray(Charsets.UTF_8).size
        return "zyn_lit(&$name, ${cString(s)}, $bytes)"
    }

    /** Writes the C code of one function body. */
    /** A fn used as a value: a small C function that unboxes the arguments and calls it. */
    private fun fnRef(fn: FnDecl): String = fnRefs.getOrPut(cName(fn)) {
        val sig = checker.fnSigs.getValue(fn)
        val name = "zfref_${cName(fn)}"
        val args = sig.params.mapIndexed { i, p -> adaptStatic("args[$i]", "ZynVal", cType(p.type, fn.pos)) }.joinToString(", ")
        val ret = cReturn(sig.ret, fn.pos)
        lambdaPrototypes.appendLine("static ZynVal $name(ZynFn* self, ZynVal* args);")
        lambdaBodies.appendLine("static ZynVal $name(ZynFn* self, ZynVal* args) {")
        lambdaBodies.appendLine("    (void)self; (void)args;")
        if (ret == "void") {
            lambdaBodies.appendLine("    ${cName(fn)}($args);")
            lambdaBodies.appendLine("    return zyn_v_unit();")
        } else {
            lambdaBodies.appendLine("    return ${adaptStatic("${cName(fn)}($args)", ret, "ZynVal")};")
        }
        lambdaBodies.appendLine("}")
        lambdaBodies.appendLine()
        name
    }

    private fun adaptStatic(code: String, from: String, to: String) = adapt(code, from, to)

    /**
     * Writes the C code of one function body: a fn, the top-level code, or a lambda.
     * [cellNames] are names inner lambdas use: `var`s with these names live in cells.
     * [boxedReturn]: a lambda's result is returned as a ZynVal ([unitReturn]: it's Unit).
     */
    private inner class Gen(
        val fnName: String,
        val topLevel: Boolean = false,
        val returnCType: String = "void",
        val cellNames: Set<String> = emptySet(),
        val boxedReturn: Boolean = false,
        val unitReturn: Boolean = false,
        val fileKey: String = currentFile,
    ) {
        private val scopes = ArrayDeque<MutableMap<String, NVar>>().apply { addLast(mutableMapOf()) }
        private val loops = ArrayDeque<NativeLoop>()

        /** `this`: the object in a method or constructor, the receiver in an extension function. */
        var thisVar: NVar? = null

        private fun thisCode(pos: Pos): Pair<String, String> {
            val v = thisVar ?: throw compileError("'this' isn't available here", pos)
            return v.c to v.storage
        }

        /** `this` with the C type of its Zyn type. */
        private fun thisValue(pos: Pos): String {
            val (code, storage) = thisCode(pos)
            return adapt(code, storage, cType(thisVar!!.type, pos))
        }

        fun blockPublic(b: Block, sb: StringBuilder, indent: String) = block(b, sb, indent)

        /**
         * Arguments for parameters [names]: they run in the order written, into temporaries, then go in
         * parameter order as ZynVals, with [defaults] for missing ones. Returns (setup code, C array).
         */
        fun orderedArgs(names: List<String>, positional: List<Expr>, named: List<Pair<String, Expr>>, defaults: List<Expr?>, pos: Pos): Pair<String, String> {
            val setup = StringBuilder()
            val temps = arrayOfNulls<String>(names.size)
            fun bind(i: Int, a: Expr) {
                temps[i] = fresh("a").also { setup.append("ZynVal $it = ${boxed(a)}; ") }
            }
            positional.forEachIndexed { i, a -> bind(i, a) }
            for ((n, a) in named) bind(names.indexOf(n), a)
            val values = names.indices.map { i -> temps[i] ?: boxed(defaults[i] ?: throw compileError("Missing argument '${names[i]}'", pos)) }
            return setup.toString() to (if (values.isEmpty()) "NULL" else "(ZynVal[]){${values.joinToString(", ")}}")
        }

        fun declareNamed(name: String, cName: String, type: Type) {
            scopes.last()[name] = NVar(cName, type, cType(type, Pos(0, 0)))
        }

        fun bind(name: String, v: NVar) {
            scopes.last()[name] = v
        }

        /** Every Zyn variable gets a unique C name, so `let x = x + 1` in a nested block works. */
        private fun declare(name: String, type: Type): String =
            fresh("zl_$name").also { scopes.last()[name] = NVar(it, type, cType(type, Pos(0, 0))) }

        private fun lookup(name: String): String? = lookupTyped(name)?.c

        private fun lookupTyped(name: String): NVar? {
            for (s in scopes.reversed()) s[name]?.let { return it }
            fileGlobals[fileKey]?.get(name)?.let { return globals.getValue(it) }
            return null
        }

        /** Local variables (not globals) that a lambda may capture. */
        private fun lookupLocal(name: String): NVar? {
            for (s in scopes.reversed()) s[name]?.let { return it }
            return null
        }

        private inline fun <T> scoped(block: () -> T): T {
            scopes.addLast(mutableMapOf())
            try { return block() } finally { scopes.removeLast() }
        }

        // ---- Statements ----

        fun statements(list: List<Stmt>, sb: StringBuilder, indent: String) {
            // Nested fns can be called before their line, and can call each other: make all their cells first
            val nested = list.filterIsInstance<FnDecl>()
            for (fn in nested) {
                val cell = fresh("zl_${fn.name}")
                sb.appendLine("${indent}ZynVal* $cell = zyn_cell(ZYN_NULLV);")
                bind(fn.name, NVar("(*$cell)", functionTypeOf(fn), "ZynVal", cell, fn))
            }
            for (fn in nested) {
                val v = lookupTyped(fn.name)!!
                sb.appendLine("$indent${v.c} = ${closure(fn.name, fn.params.map { it.name }, functionTypeOf(fn), fn.body, fn)};")
            }
            for (s in list) if (s !is FnDecl) statement(s, sb, indent)
        }

        private fun block(b: Block, sb: StringBuilder, indent: String) {
            sb.appendLine("$indent{")
            scoped { statements(b.statements, sb, "$indent    ") }
            sb.appendLine("$indent}")
        }

        fun statement(s: Stmt, sb: StringBuilder, indent: String) {
            when (s) {
                is ExprStmt -> sb.appendLine("$indent(void)(${expr(s.expr)});")
                is LetStmt -> {
                    val type = cType(checker.letTypes.getValue(s), s.pos)
                    val value = adapt(valueOf(s.value), valueCType(s.value), type)
                    if (topLevel && scopes.size == 1) {
                        sb.appendLine("$indent${globals.getValue(s).c} = $value;")
                    } else if (s.mutable && s.name in cellNames) {
                        // A var that a lambda captures lives in a cell, shared with the lambda
                        val cell = fresh("zl_${s.name}")
                        sb.appendLine("${indent}ZynVal* $cell = zyn_cell(${adapt(value, type, "ZynVal")});")
                        bind(s.name, NVar("(*$cell)", checker.letTypes.getValue(s), "ZynVal", cell))
                    } else {
                        // The value is computed before the name exists, so `let x = x + 1` uses the outer x
                        sb.appendLine("$indent$type ${declare(s.name, checker.letTypes.getValue(s))} = $value;")
                    }
                }
                is AssignStmt -> assign(s, sb, indent)
                is ReturnStmt -> {
                    if (boxedReturn) {
                        if (s.value != null && !unitReturn) {
                            sb.appendLine("${indent}return ${adapt(expr(s.value), wanted(s.value), "ZynVal")};")
                        } else {
                            s.value?.let { sb.appendLine("$indent(void)(${expr(it)});") }
                            sb.appendLine("${indent}return zyn_v_unit();")
                        }
                    } else if (s.value == null) {
                        sb.appendLine("${indent}return;")
                    } else if (isUnit(typeOf(s.value))) {
                        sb.appendLine("$indent(void)(${expr(s.value)});")
                        sb.appendLine("${indent}return;")
                    } else {
                        sb.appendLine("${indent}return ${adapt(expr(s.value), wanted(s.value), returnCType)};")
                    }
                }
                is WhileStmt -> {
                    val loop = NativeLoop(fresh("cont"), fresh("brk"))
                    sb.appendLine("${indent}while (1) {")
                    sb.appendLine("$indent    if (!(${expr(s.condition)})) break;")
                    loops.addLast(loop)
                    block(s.body, sb, "$indent    ")
                    loops.removeLast()
                    sb.appendLine("$indent    ${loop.continueLabel}: ;")
                    sb.appendLine("$indent}")
                    sb.appendLine("$indent${loop.breakLabel}: ;")
                }
                is ForStmt -> forLoop(s, sb, indent)
                is BreakStmt -> sb.appendLine("${indent}goto ${loops.last().breakLabel};")
                is ContinueStmt -> sb.appendLine("${indent}goto ${loops.last().continueLabel};")
                is FnDecl -> {} // handled by statements()
                is TestDecl, is DataDecl, is EnumDecl, is ClassDecl -> {} // types are set up as C shapes and classes
                else -> nativeNotYet("this statement", "a later milestone", s.pos)
            }
        }

        private fun valueCType(e: Expr): String = if (norm(typeOf(e)) == Types.UNIT) "ZynUnit" else cType(typeOf(e), e.pos)

        /** An expression whose value is stored: Unit values become (ZynUnit)0. */
        private fun valueOf(e: Expr): String =
            if (norm(typeOf(e)) == Types.UNIT) "({ (void)(${expr(e)}); (ZynUnit)0; })" else expr(e)

        private fun assignIndex(s: AssignStmt, target: Index, sb: StringBuilder, indent: String) {
            val objType = norm(typeOf(target.obj)) as SimpleType
            val isMap = objType.name == "Map" || objType.name == "MutableMap"
            val elemType = elementType(objType)
            val obj = fresh("c")
            val key = fresh("k")
            sb.appendLine("$indent{")
            sb.appendLine("$indent    ZynVal $obj = ${expr(target.obj)};")
            sb.appendLine("$indent    ${if (isMap) "ZynVal $key = ${boxed(target.index)}" else "int64_t $key = ${expr(target.index)}"};")
            val value = if (s.op.type == EQ) {
                boxed(s.value)
            } else {
                val current = if (isMap) "zyn_map_get_existing($obj, $key, ${ln(s.pos)})" else "zyn_list_get($obj, $key, ${ln(s.pos)})"
                val op = when (s.op.type) {
                    PLUS_EQ -> PLUS; MINUS_EQ -> MINUS; STAR_EQ -> STAR; SLASH_EQ -> SLASH
                    else -> PERCENT
                }
                val elemC = cType(elemType, s.pos)
                adapt(arithmetic(op, adapt(current, "ZynVal", elemC), elemType, expr(s.value), typeOf(s.value), elemType, s.pos), elemC, "ZynVal")
            }
            sb.appendLine(if (isMap) "$indent    zyn_map_put($obj, $key, $value);" else "$indent    zyn_list_set($obj, $key, $value, ${ln(s.pos)});")
            sb.appendLine("$indent}")
        }

        /** obj.prop = value, obj.prop += value, or a bare prop inside a method. */
        private fun assignProperty(s: AssignStmt, objType: Type, name: String, obj: String, sb: StringBuilder, indent: String) {
            val t = norm(nonNull(objType)) as SimpleType
            val owner = checker.propertyOwner(t, name) ?: throw compileError("No property '$name'", s.pos)
            val index = fieldIndex(owner, name)
            val propType = owner.properties.getValue(name).type!!
            val o = fresh("o")
            sb.appendLine("$indent{")
            sb.appendLine("$indent    ZynVal $o = $obj;")
            val value = if (s.op.type == EQ) boxed(s.value) else {
                val op = when (s.op.type) {
                    PLUS_EQ -> PLUS; MINUS_EQ -> MINUS; STAR_EQ -> STAR; SLASH_EQ -> SLASH
                    else -> PERCENT
                }
                val pc = cType(propType, s.pos)
                adapt(arithmetic(op, adapt("zyn_oget($o, $index)", "ZynVal", pc), propType, expr(s.value), typeOf(s.value), propType, s.pos), pc, "ZynVal")
            }
            sb.appendLine("$indent    zyn_oset($o, $index, $value);")
            sb.appendLine("$indent}")
        }

        private fun assign(s: AssignStmt, sb: StringBuilder, indent: String) {
            if (s.target is Index) return assignIndex(s, s.target, sb, indent)
            checker.implicitThis[s]?.let { t -> return assignProperty(s, t, (s.target as Variable).name, adapt(thisCode(s.pos).first, thisCode(s.pos).second, "ZynVal"), sb, indent) }
            if (s.target is Get) return assignProperty(s, typeOf(s.target.obj), s.target.name, boxed(s.target.obj), sb, indent)
            val target = s.target as? Variable ?: nativeNotYet("this assignment", "a later milestone", s.pos)
            val v = (checker.topRefs[s] as? LetStmt)?.let { globals.getValue(it) } ?: lookupTyped(target.name)
                ?: throw compileError("Unknown variable '${target.name}'", target.pos)
            val cName = v.c
            val varType = v.type
            if (s.op.type == EQ) {
                sb.appendLine("$indent$cName = ${adapt(valueOf(s.value), valueCType(s.value), v.storage)};")
                return
            }
            val op = when (s.op.type) {
                PLUS_EQ -> PLUS; MINUS_EQ -> MINUS; STAR_EQ -> STAR; SLASH_EQ -> SLASH
                else -> PERCENT
            }
            val leftType = norm(varType)
            val current = adapt(cName, v.storage, cType(varType, s.pos))
            val result = arithmetic(op, current, leftType, expr(s.value), norm(typeOf(s.value)), leftType, s.pos)
            sb.appendLine("$indent$cName = ${adapt(result, cType(varType, s.pos), v.storage)};")
        }

        /** for x in list / string / range, for i, x in list, for key, value in map. */
        private fun iteratorLoop(s: ForStmt, sb: StringBuilder, indent: String) {
            val iterType = norm(typeOf(s.iterable)) as SimpleType
            val isMap = iterType.name == "Map" || iterType.name == "MutableMap"
            val types = loopTypes(iterType, s.names.size)
            val it = fresh("it")
            val k = fresh("key")
            val v = fresh("val")
            val index = fresh("n")
            val loop = NativeLoop(fresh("cont"), fresh("brk"))
            val withIndex = s.names.size == 2 && !isMap
            sb.appendLine("$indent{")
            sb.appendLine("$indent    ZynIter $it;")
            if (iterType.name == "String") sb.appendLine("$indent    zyn_iter_init_str(&$it, ${expr(s.iterable)});")
            else sb.appendLine("$indent    zyn_iter_init(&$it, ${expr(s.iterable)}, ${ln(s.pos)});")
            sb.appendLine("$indent    ZynVal $k, $v;")
            sb.appendLine("$indent    int64_t $index = -1;")
            sb.appendLine("$indent    while (zyn_iter_next(&$it, &$k, &$v)) {")
            sb.appendLine("$indent        $index++;")
            scoped {
                if (isMap) {
                    sb.appendLine("$indent        ${cType(types[0], s.pos)} ${declare(s.names[0], types[0])} = ${adapt(k, "ZynVal", cType(types[0], s.pos))};")
                    sb.appendLine("$indent        ${cType(types[1], s.pos)} ${declare(s.names[1], types[1])} = ${adapt(v, "ZynVal", cType(types[1], s.pos))};")
                } else {
                    if (withIndex) sb.appendLine("$indent        int64_t ${declare(s.names[0], Types.INT)} = $index;")
                    val itemType = types.last()
                    sb.appendLine("$indent        ${cType(itemType, s.pos)} ${declare(s.names.last(), itemType)} = ${adapt(v, "ZynVal", cType(itemType, s.pos))};")
                }
                loops.addLast(loop)
                block(s.body, sb, "$indent        ")
                loops.removeLast()
            }
            sb.appendLine("$indent        ${loop.continueLabel}: ;")
            sb.appendLine("$indent    }")
            sb.appendLine("$indent    ${loop.breakLabel}: ;")
            sb.appendLine("$indent}")
        }

        /** for i in a..b / a..<b is a plain counting loop; anything else goes through ZynIter. */
        private fun forLoop(s: ForStmt, sb: StringBuilder, indent: String) {
            val range = s.iterable as? RangeExpr
            if (range == null || s.names.size != 1) return iteratorLoop(s, sb, indent)
            val counter = fresh("i")
            val end = fresh("end")
            val loop = NativeLoop(fresh("cont"), fresh("brk"))
            val endValue = if (range.inclusive) expr(range.end) else "zyn_sub(${expr(range.end)}, 1, ${ln(range.pos)})"
            sb.appendLine("$indent{")
            sb.appendLine("$indent    int64_t $counter = ${expr(range.start)};")
            sb.appendLine("$indent    int64_t $end = $endValue;")
            sb.appendLine("$indent    if ($counter <= $end) while (1) {")
            scoped {
                sb.appendLine("$indent        int64_t ${declare(s.names[0], Types.INT)} = $counter;")
                loops.addLast(loop)
                block(s.body, sb, "$indent        ")
                loops.removeLast()
            }
            // Stop at the end without adding 1, so a range ending at the largest Int doesn't overflow
            sb.appendLine("$indent        ${loop.continueLabel}:")
            sb.appendLine("$indent        if ($counter >= $end) break;")
            sb.appendLine("$indent        $counter++;")
            sb.appendLine("$indent    }")
            sb.appendLine("$indent    ${loop.breakLabel}: ;")
            sb.appendLine("$indent}")
        }

        // ---- Expressions: each becomes a C expression ----

        /** The C type an expression's value should have (void for Unit and Nothing). */
        private fun wanted(e: Expr): String = cReturn(typeOf(e), e.pos)

        fun adaptPublic(code: String, from: String, to: String) = adapt(code, from, to)
        fun wantedPublic(e: Expr) = wanted(e)

        /** C code for [e], with the C type of its Zyn type (unboxing after smart casts, for example). */
        fun expr(e: Expr): String {
            val (code, produced) = raw(e)
            return adapt(code, produced, wanted(e))
        }

        /** C code for [e] and the C type it really has. Most expressions already have the wanted type. */
        private fun raw(e: Expr): Pair<String, String> {
            checker.variantRefs[e]?.let { v -> return "zyn_record(&${shape(v, e.pos)}, NULL)" to "ZynVal" }
            if (e is Variable) checker.implicitThis[e]?.let { t -> return property(thisValue(e.pos), t, e.name, e.pos) }
            if (e is ThisExpr) return thisCode(e.pos)
            return raw2(e)
        }

        /** A top-level let/var or fn, from this file or another. */
        private fun top(decl: Any, name: String): Pair<String, String> = when (decl) {
            is LetStmt -> globals.getValue(decl).let { it.c to it.storage }
            else -> "zyn_closure(${fnRef(decl as FnDecl)}, ${cString(name)}, 0, NULL)" to "ZynVal"
        }

        private fun raw2(e: Expr): Pair<String, String> = when (e) {
            is Variable -> {
                val v = lookupTyped(e.name)
                val topDecl = checker.topRefs[e]
                when {
                    topDecl != null -> top(topDecl, e.name)
                    v != null -> v.c to v.storage
                    e.name == "PI" -> floatLiteral(Math.PI) to "double"
                    else -> throw compileError("Unknown variable '${e.name}'", e.pos)
                }
            }
            is NullLit -> "ZYN_NULLV" to "ZynVal"
            is TryExpr -> tryValue(e)
            is Index -> index(e)
            is Get -> get(e)
            is Call -> call(e)
            is Binary -> if (e.op.type == QUESTION_QUESTION) elvis(e) else plain(e)
            else -> plain(e)
        }

        private fun plain(e: Expr): Pair<String, String> = exprPlain(e) to wanted(e)

        private fun exprPlain(e: Expr): String = when (e) {
            is IntLit -> if (e.value == Long.MIN_VALUE) "INT64_MIN" else "INT64_C(${e.value})"
            is FloatLit -> floatLiteral(e.value)
            is BoolLit -> if (e.value) "true" else "false"
            is CharLit -> "((uint32_t)${e.value.code})"
            is StringLit -> literal(e.value)
            is StringTemplate -> {
                val sb = fresh("sb")
                val parts = e.parts.joinToString(" ") { part ->
                    if (part is Expr) "zyn_sb_add(&$sb, ${toStr(part)});"
                    else {
                        val text = part as String
                        "zyn_sb_add_bytes(&$sb, ${cString(text)}, ${text.toByteArray(Charsets.UTF_8).size});"
                    }
                }
                "({ ZynBuilder $sb; zyn_sb_init(&$sb); $parts zyn_sb_done(&$sb); })"
            }
            is Unary -> when (e.op.type) {
                MINUS -> if (norm(typeOf(e.operand)) == Types.INT) "zyn_neg(${expr(e.operand)}, ${ln(e.pos)})" else "(-(${expr(e.operand)}))"
                else -> "(!(${expr(e.operand)}))"
            }
            is Binary -> binary(e)
            is IfExpr -> ifExpr(e)
            is ListLit -> if (e.items.isEmpty()) "zyn_list_lit(0, NULL)" else
                "zyn_list_lit(${e.items.size}, (ZynVal[]){${e.items.joinToString(", ") { boxed(it) }}})"
            is MapLit -> if (e.entries.isEmpty()) "zyn_map_lit(0, NULL)" else
                "zyn_map_lit(${e.entries.size}, (ZynVal[]){${e.entries.joinToString(", ") { "${boxed(it.first)}, ${boxed(it.second)}" }}})"
            is RangeExpr -> ordered(e.start, e.end) { a, b -> "zyn_range($a, $b, ${e.inclusive}, ${ln(e.pos)})" }
            is Lambda -> {
                val type = norm(typeOf(e)) as FnType
                val names = e.params?.map { it.name } ?: if (type.params.size == 1) listOf("it") else emptyList()
                closure("<lambda>", names, type, e.body, null)
            }
            is MatchExpr -> matchExpr(e)
            is IsExpr -> {
                when (val target = checker.patternTargets.getValue(e.target)) {
                    is VariantInfo -> "zyn_has_shape(${boxed(e.value)}, &${shape(target, e.pos)})"
                    else -> {
                        val t = target as Type
                        "zyn_is_type(${boxed(e.value)}, ${cString((norm(nonNull(t)) as SimpleType).name)}, ${isNullable(t)})"
                    }
                }
            }
            else -> nativeNotYet("this expression", "a later milestone", e.pos)
        }

        /** The value of [e] as a ZynVal. */
        private fun boxed(e: Expr): String = adapt(expr(e), wanted(e), "ZynVal")

        /** left ?? right */
        private fun elvis(e: Binary): Pair<String, String> {
            val t = fresh("v")
            return "({ ZynVal $t = ${boxed(e.left)}; zyn_is_null($t) ? ${boxed(e.right)} : $t; })" to "ZynVal"
        }

        private fun index(e: Index): Pair<String, String> {
            val objType = norm(typeOf(e.obj)) as SimpleType
            return when (objType.name) {
                "String" -> ordered(e.obj, e.index) { s, i -> "zyn_char_at($s, $i, ${ln(e.pos)})" } to "uint32_t"
                "Map", "MutableMap" -> {
                    val m = fresh("m")
                    "({ ZynVal $m = ${expr(e.obj)}; zyn_map_get($m, ${boxed(e.index)}); })" to "ZynVal"
                }
                else -> ordered(e.obj, e.index) { l, i -> "zyn_list_get($l, $i, ${ln(e.pos)})" } to "ZynVal"
            }
        }

        /** try value: an Err is returned from the fn right away; an Ok gives its value. */
        private fun tryValue(e: TryExpr): Pair<String, String> {
            val err = checker.enumInfo((norm(typeOf(e.value)) as SimpleType).name)!!.variants.first { it.name == "Err" }
            val r = fresh("res")
            val ret = if (boxedReturn) r else adapt(r, "ZynVal", returnCType)
            return "({ ZynVal $r = ${boxed(e.value)}; if (zyn_has_shape($r, &${shape(err, e.pos)})) return $ret; zyn_field($r, 0); })" to "ZynVal"
        }

        /** obj.name, or obj?.name: null when obj is null. */
        private fun get(e: Get): Pair<String, String> {
            checker.topRefs[e]?.let { return top(it, e.name) } // geometry.origin
            if (e.name == "entries" && e.obj is Variable) {
                checker.enumInfo((e.obj as Variable).name)?.let { info ->
                    val units = info.variants.filter { it.fields == null }.map { "zyn_record(&${shape(it, e.pos)}, NULL)" }
                    return (if (units.isEmpty()) "zyn_list_lit(0, NULL)" else "zyn_list_lit(${units.size}, (ZynVal[]){${units.joinToString(", ")}})") to "ZynVal"
                }
            }
            val objType = nonNull(typeOf(e.obj))
            if (!e.safe) return property(expr(e.obj), objType, e.name, e.pos)
            val o = fresh("o")
            val (value, type) = property(adapt(o, "ZynVal", cType(objType, e.pos)), objType, e.name, e.pos)
            return "({ ZynVal $o = ${boxed(e.obj)}; zyn_is_null($o) ? ZYN_NULLV : ${adapt(value, type, "ZynVal")}; })" to "ZynVal"
        }

        private fun property(obj: String, objType: Type, name: String, pos: Pos): Pair<String, String> {
            val t = norm(objType) as? SimpleType ?: nativeNotYet("this member", "N5", pos)
            checker.dataInfo(t.name)?.let { info ->
                return "zyn_field($obj, ${info.fields.indexOfFirst { it.first == name }})" to "ZynVal"
            }
            checker.propertyOwner(t, name)?.let { owner -> return "zyn_oget($obj, ${fieldIndex(owner, name)})" to "ZynVal" }
            return when ("${t.name}.$name") {
                "String.length" -> "zyn_str_length($obj)" to "int64_t"
                "String.indices" -> "zyn_string_indices($obj)" to "ZynVal"
                "Char.code" -> "((int64_t)($obj))" to "int64_t"
                "List.indices", "MutableList.indices" -> "zyn_indices($obj)" to "ZynVal"
                "List.size", "MutableList.size", "Map.size", "MutableMap.size" -> "zyn_size($obj)" to "int64_t"
                "Map.keys", "MutableMap.keys" -> "zyn_keys($obj)" to "ZynVal"
                "Map.values", "MutableMap.values" -> "zyn_values($obj)" to "ZynVal"
                else -> nativeNotYet("the member '$name' of ${show(t)}", if (checker.isDataName(t.name)) "N4" else "N5", pos)
            }
        }

        private fun floatLiteral(d: Double): String = when {
            d.isNaN() -> "NAN"
            d.isInfinite() -> if (d > 0) "INFINITY" else "(-INFINITY)"
            // Hex floats are exact, so the number is the same bit for bit
            else -> java.lang.Double.toHexString(d).let { if (it.startsWith("-")) "($it)" else it }
        }

        /** Converts a value to a ZynString, the way Zyn prints it. */
        private fun toStr(e: Expr): String {
            val v = expr(e)
            return when (norm(typeOf(e))) {
                Types.STRING -> v
                Types.INT -> "zyn_str_int($v)"
                Types.FLOAT -> "zyn_str_float($v)"
                Types.BOOL -> "zyn_str_bool($v)"
                Types.CHAR -> "zyn_str_char($v)"
                Types.UNIT, Types.NOTHING -> "({ (void)($v); zyn_str_unit(); })"
                else -> "zyn_to_str($v)"
            }
        }

        private fun strOf(value: String, type: Type): String = when (norm(type)) {
            Types.STRING -> value
            Types.INT -> "zyn_str_int($value)"
            Types.FLOAT -> "zyn_str_float($value)"
            Types.BOOL -> "zyn_str_bool($value)"
            Types.CHAR -> "zyn_str_char($value)"
            Types.UNIT, Types.NOTHING -> "zyn_str_unit()"
            else -> "zyn_to_str($value)"
        }

        /** True if evaluating it has no effects, so it can go anywhere in C's (unordered) argument lists. */
        private fun simple(e: Expr) = e is IntLit || e is FloatLit || e is BoolLit || e is CharLit || e is StringLit || e is Variable

        /**
         * C doesn't say in which order a function's arguments run, but Zyn runs left to right.
         * So unless both sides are simple, the left side goes into a temporary first.
         */
        private fun ordered(left: Expr, right: Expr, combine: (String, String) -> String): String {
            if (simple(left) || simple(right)) return combine(expr(left), expr(right))
            val l = fresh("l")
            val lt = cType(typeOf(left), left.pos)
            return "({ $lt $l = ${expr(left)}; ${combine(l, expr(right))}; })"
        }

        private fun arithmetic(op: TokenType, l: String, lt0: Type, r: String, rt: Type, result: Type, pos: Pos): String {
            val lt = norm(lt0)
            if (lt == Types.STRING && op == PLUS) return "zyn_concat($l, ${strOf(r, rt)})"
            if (lt is SimpleType && lt.name in setOf("List", "MutableList")) return "zyn_concat_lists($l, $r)"
            if (norm(result) == Types.INT) {
                val fn = mapOf(PLUS to "zyn_add", MINUS to "zyn_sub", STAR to "zyn_mul", SLASH to "zyn_div", PERCENT to "zyn_rem").getValue(op)
                return "$fn($l, $r, ${ln(pos)})"
            }
            val a = "((double)($l))"
            val b = "((double)($r))"
            return when (op) {
                PLUS -> "($a + $b)"
                MINUS -> "($a - $b)"
                STAR -> "($a * $b)"
                SLASH -> "($a / $b)"
                else -> "fmod($a, $b)"
            }
        }

        private fun binary(e: Binary): String {
            val op = e.op.type
            val lt = norm(typeOf(e.left))
            val rt = norm(typeOf(e.right))
            return when (op) {
                AND_AND -> "(${expr(e.left)} && ${expr(e.right)})"
                OR_OR -> "(${expr(e.left)} || ${expr(e.right)})"
                PLUS, MINUS, STAR, SLASH, PERCENT ->
                    ordered(e.left, e.right) { l, r -> arithmetic(op, l, lt, r, rt, typeOf(e), e.pos) }
                else -> ordered(e.left, e.right) { l, r ->
                    val c = mapOf(EQ_EQ to "==", BANG_EQ to "!=", LT to "<", LT_EQ to "<=", GT to ">", GT_EQ to ">=").getValue(op)
                    val numeric = (lt == Types.INT || lt == Types.FLOAT) && (rt == Types.INT || rt == Types.FLOAT)
                    val boxedCompare = cType(lt, e.pos) == "ZynVal" || cType(rt, e.pos) == "ZynVal"
                    when {
                        boxedCompare -> "(${if (op == BANG_EQ) "!" else ""}zyn_eq(${adapt(l, cType(lt, e.pos), "ZynVal")}, ${adapt(r, cType(rt, e.pos), "ZynVal")}))"
                        numeric && (lt == Types.FLOAT || rt == Types.FLOAT) -> "(((double)($l)) $c ((double)($r)))"
                        lt == Types.STRING && (op == EQ_EQ || op == BANG_EQ) -> "(${if (op == BANG_EQ) "!" else ""}zyn_str_eq($l, $r))"
                        lt == Types.STRING -> "(zyn_str_cmp($l, $r) $c 0)"
                        else -> "(($l) $c ($r))"
                    }
                }
            }
        }

        private fun ifExpr(e: IfExpr): String {
            val type = typeOf(e)
            val sb = StringBuilder()
            if (isUnit(type)) {
                sb.append("({ if (${expr(e.condition)}) ")
                sb.append(blockText(e.thenBlock, null))
                if (e.elseBlock != null) sb.append(" else ").append(blockText(e.elseBlock, null))
                sb.append(" })")
                return sb.toString()
            }
            val result = fresh("t")
            val resultC = cType(type, e.pos)
            sb.append("({ $resultC $result; if (${expr(e.condition)}) ")
            sb.append(blockText(e.thenBlock, result, resultC))
            sb.append(" else ")
            sb.append(blockText(e.elseBlock!!, result, resultC))
            sb.append(" $result; })")
            return sb.toString()
        }

        /** A block as C text. With [resultVar], its last expression is stored there. */
        private fun blockText(b: Block, resultVar: String?, resultC: String = ""): String {
            val sb = StringBuilder()
            sb.append("{\n")
            scoped {
                val last = b.statements.lastOrNull()
                if (resultVar == null || last !is ExprStmt) {
                    statements(b.statements, sb, "    ")
                } else {
                    statements(b.statements.dropLast(1), sb, "    ")
                    if (isNothing(last.expr)) sb.appendLine("    (void)(${expr(last.expr)});")
                    else sb.appendLine("    $resultVar = ${adapt(expr(last.expr), wanted(last.expr), resultC)};")
                }
            }
            sb.append("}")
            return sb.toString()
        }

        private fun call(e: Call): Pair<String, String> {
            checker.constructorTargets[e]?.let { target ->
                if (target is ClassInfo) {
                    val (setup, args) = orderedArgs(target.ctorSig!!.params.map { it.name }, e.args, e.named, target.decl.params.map { it.param.default }, e.pos)
                    return "({ ${setup}zc_${target.name}($args); })" to "ZynVal"
                }
                return constructorCall(e, target) to "ZynVal"
            }
            checker.methodTargets[e]?.let { m -> return methodCall(e, m) }
            checker.callSigs[e]?.let { sig ->
                val decl = sigToDecl[sig]
                if (decl != null && decl.receiver != null) return extensionCall(e, decl)
                // A top-level fn, maybe from another file: distance(a, b), geometry.distance(a, b)
                if (decl != null && checker.topFile.containsKey(decl)) return topCall(e, decl)
            }
            val callee0 = e.callee
            if (callee0 is Get && callee0.name == "copy") {
                val t = norm(nonNull(typeOf(callee0.obj)))
                if (t is SimpleType) checker.dataInfo(t.name)?.let { return copyCall(e, callee0.obj, it) to "ZynVal" }
            }
            val sig = checker.callSigs[e]
            val callee = e.callee
            val isPrint = callee is Variable && callee.name.let { it == "print" || it == "println" } &&
                lookupTyped(callee.name) == null && checker.topRefs[callee] == null
            if (sig != null && sig in checker.builtinSigSet && !isPrint) return builtinCall(e, sig)
            if (callee is Variable) {
                val v = lookupTyped(callee.name)
                if (v?.nested != null) return nestedCall(e, v)
                if (v != null) return callValue(adapt(v.c, v.storage, "ZynVal"), e.args, e.pos)
                if (checker.topRefs[callee] is LetStmt) return callValue(boxed(callee), e.args, e.pos)
                // A property of this that holds a function: handler(x) in a method
                checker.implicitThis[e]?.let { t ->
                    val (text, ctype) = property(thisValue(e.pos), t, callee.name, e.pos)
                    return callValue(adapt(text, ctype, "ZynVal"), e.args, e.pos)
                }
                return userCall(e)
            }
            // A property that holds a function: config.handler(x)
            if (callee is Get) {
                if (callee.safe) nativeNotYet("calling a function in a property with ?.", "N5", e.pos)
                val (text, ctype) = property(boxed(callee.obj), typeOf(callee.obj), callee.name, e.pos)
                return callValue(adapt(text, ctype, "ZynVal"), e.args, e.pos)
            }
            // Calling any expression that gives a function: makeAdder(1)(2), { it * 2 }(5)
            return callValue(boxed(callee), e.args, e.pos)
        }

        /** obj.method(...), method(...) on this, or super.method(...). */
        private fun methodCall(e: Call, m: MethodInfo): Pair<String, String> {
            val callee = e.callee
            val names = checker.methodSigOf(m).params.map { it.name }
            val r = fresh("recv")
            val safe = callee is Get && callee.safe
            val receiver = when {
                callee is Get && callee.obj is SuperExpr -> {
                    val (setup, args) = orderedArgs(names, e.args, e.named, m.decl.params.map { it.default }, e.pos)
                    return "({ ${setup}zyn_invoke(${methodFn(m)}, ${adapt(thisCode(e.pos).first, thisCode(e.pos).second, "ZynVal")}, $args, ${ln(e.pos)}); })" to "ZynVal"
                }
                callee is Get -> boxed(callee.obj)
                else -> adapt(thisCode(e.pos).first, thisCode(e.pos).second, "ZynVal")
            }
            val (setup, args) = orderedArgs(names, e.args, e.named, m.decl.params.map { it.default }, e.pos)
            val call = "zyn_method($r, ${slots.getValue(m.decl.name)}, $args, ${ln(e.pos)})"
            if (!safe) return "({ ZynVal $r = $receiver; $setup$call; })" to "ZynVal"
            return "({ ZynVal $r = $receiver; zyn_is_null($r) ? ZYN_NULLV : ({ $setup$call; }); })" to "ZynVal"
        }

        /** "hey".shout(), shout("hey"), "hey" |> shout, or shout() on this: a C function with the receiver first. */
        private fun extensionCall(e: Call, decl: FnDecl): Pair<String, String> {
            val callee = e.callee
            val sig = checker.fnSigs.getValue(decl) // the declared types: generic ones are ZynVals
            val recvC = cType(sig.receiver!!, e.pos)
            val ret = cReturn(sig.ret, e.pos)
            val fn = extensionNames[decl] ?: throw compileError("'${decl.name}' was never declared", e.pos)
            val safe = callee is Get && callee.safe
            val r = fresh("recv")
            var args = e.args
            val receiver = when {
                checker.implicitThis[e] != null -> adapt(thisCode(e.pos).first, thisCode(e.pos).second, if (safe) "ZynVal" else recvC)
                callee is Get -> if (safe) boxed(callee.obj) else adapt(expr(callee.obj), wanted(callee.obj), recvC)
                else -> adapt(expr(e.args[0]), wanted(e.args[0]), recvC).also { args = e.args.drop(1) }
            }
            val setup = StringBuilder()
            val temps = arrayOfNulls<String>(sig.params.size)
            fun bind(i: Int, a: Expr) {
                val pc = cType(sig.params[i].type, a.pos)
                temps[i] = fresh("a").also { setup.append("$pc $it = ${adapt(valueOf(a), valueCType(a), pc)}; ") }
            }
            args.forEachIndexed { i, a -> bind(i, a) }
            for ((n, a) in e.named) bind(sig.params.indexOfFirst { it.name == n }, a)
            val values = sig.params.indices.map { i ->
                temps[i] ?: decl.params[i].default!!.let { d -> adapt(valueOf(d), valueCType(d), cType(sig.params[i].type, d.pos)) }
            }
            if (!safe) {
                val call = "$fn(${(listOf(r) + values).joinToString(", ")})"
                return "({ $recvC $r = $receiver; $setup$call; })" to ret
            }
            val call = "$fn(${(listOf(adapt(r, "ZynVal", recvC)) + values).joinToString(", ")})"
            val result = if (ret == "void") "({ $call; ZYN_NULLV; })" else adapt(call, ret, "ZynVal")
            return "({ ZynVal $r = $receiver; zyn_is_null($r) ? ZYN_NULLV : ({ $setup$result; }); })" to "ZynVal"
        }

        /** Calls a function value with [args], which run in order. The result is a ZynVal. */
        private fun callValue(fn: String, args: List<Expr>, pos: Pos): Pair<String, String> {
            val f = fresh("f")
            val setup = StringBuilder("ZynVal $f = $fn; ")
            val temps = args.map { a -> fresh("a").also { setup.append("ZynVal $it = ${boxed(a)}; ") } }
            val argArray = if (temps.isEmpty()) "NULL" else "(ZynVal[]){${temps.joinToString(", ")}}"
            return "({ ${setup}zyn_call($f, $argArray, ${ln(pos)}); })" to "ZynVal"
        }

        /** A call to a fn declared inside another: named and default arguments are sorted out here. */
        private fun nestedCall(e: Call, v: NVar): Pair<String, String> {
            val fn = v.nested!!
            val sig = checker.fnSigs.getValue(fn)
            val setup = StringBuilder()
            val temps = arrayOfNulls<String>(sig.params.size)
            fun bind(i: Int, a: Expr) {
                temps[i] = fresh("a").also { setup.append("ZynVal $it = ${boxed(a)}; ") }
            }
            e.args.forEachIndexed { i, a -> bind(i, a) }
            for ((n, a) in e.named) bind(sig.params.indexOfFirst { it.name == n }, a)
            val args = sig.params.indices.map { i -> temps[i] ?: boxed(fn.params[i].default!!) }
            val argArray = if (args.isEmpty()) "NULL" else "(ZynVal[]){${args.joinToString(", ")}}"
            return "({ ${setup}zyn_call(${v.c}, $argArray, ${ln(e.pos)}); })" to "ZynVal"
        }

        /**
         * Makes a function value: a new C function for [body], plus the outer variables it uses
         * (their values, or their cells for shared `var`s), kept in the function value.
         */
        fun closure(name: String, paramNames: List<String>, type: FnType, body: Block, decl: FnDecl?): String {
            val defaults = decl?.params?.mapNotNull { it.default }?.flatMap { FreeVars.usedNames(it) } ?: emptyList()
            val used = FreeVars.usedNames(body.statements) + defaults - paramNames.toSet()
            // `this` is captured too when there is one, as "this" (not a Zyn name, so it can't clash)
            val captures = (used.mapNotNull { n -> lookupLocal(n)?.let { n to it } } +
                listOfNotNull(thisVar?.let { "this" to it })).sortedBy { it.first }
            val cName = fresh("zlam")
            val isUnit = norm(type.ret) == Types.UNIT || norm(type.ret) == Types.NOTHING

            val gen = Gen(name, returnCType = "ZynVal", cellNames = FreeVars.capturedInside(body.statements), boxedReturn = true, unitReturn = isUnit)
            captures.forEachIndexed { i, (n, v) ->
                if (n == "this") {
                    gen.thisVar = NVar("self->caps[$i]", v.type, "ZynVal")
                    return@forEachIndexed
                }
                gen.bind(n, if (v.cell != null) {
                    NVar("(*(ZynVal*)self->caps[$i].p)", v.type, "ZynVal", "((ZynVal*)self->caps[$i].p)", v.nested)
                } else {
                    NVar("self->caps[$i]", v.type, "ZynVal")
                })
            }
            val sb = StringBuilder()
            sb.appendLine("static ZynVal $cName(ZynFn* self, ZynVal* args) {")
            sb.appendLine("    (void)self; (void)args;")
            for ((i, p) in paramNames.withIndex()) {
                val pc = cType(type.params[i], body.pos)
                val local = fresh("zl_$p")
                sb.appendLine("    $pc $local = ${adapt("args[$i]", "ZynVal", pc)};")
                gen.bind(p, NVar(local, type.params[i], pc))
            }
            if (decl != null && !decl.expressionBody) {
                gen.statements(body.statements, sb, "    ")
                if (isUnit) sb.appendLine("    return zyn_v_unit();")
                else sb.appendLine("    zyn_error(\"Runtime error\", \"'${decl.name}' reached its end without returning a value\", ${ln(decl.pos)});")
            } else if (isUnit) {
                gen.statements(body.statements, sb, "    ")
                sb.appendLine("    return zyn_v_unit();")
            } else {
                val last = body.statements.lastOrNull()
                if (last is ExprStmt) {
                    gen.statements(body.statements.dropLast(1), sb, "    ")
                    sb.appendLine("    return ${gen.boxedPublic(last.expr)};")
                } else {
                    gen.statements(body.statements, sb, "    ")
                    sb.appendLine("    return zyn_v_unit();")
                }
            }
            sb.appendLine("}")
            sb.appendLine()
            lambdaPrototypes.appendLine("static ZynVal $cName(ZynFn* self, ZynVal* args);")
            lambdaBodies.append(sb)

            val caps = captures.map { (_, v) -> if (v.cell != null) "zyn_v_cell(${v.cell})" else adapt(v.c, v.storage, "ZynVal") }
            val capArray = if (caps.isEmpty()) "NULL" else "(ZynVal[]){${caps.joinToString(", ")}}"
            return "zyn_closure($cName, ${cString(name)}, ${caps.size}, $capArray)"
        }

        fun boxedPublic(e: Expr) = boxed(e)

        /** User("Ada", age = 36), Circle(2.0): arguments run in order, then go into the record in field order. */
        private fun constructorCall(e: Call, info: Any): String {
            val sig = checker.callSigs.getValue(e)
            val params = recordParams.getValue(info)
            val setup = StringBuilder()
            val temps = arrayOfNulls<String>(sig.params.size)
            fun bind(i: Int, a: Expr) {
                temps[i] = fresh("a").also { setup.append("ZynVal $it = ${boxed(a)}; ") }
            }
            e.args.forEachIndexed { i, a -> bind(i, a) }
            for ((n, a) in e.named) bind(sig.params.indexOfFirst { it.name == n }, a)
            val values = sig.params.indices.map { i -> temps[i] ?: boxed(params[i].default!!) }
            val array = if (values.isEmpty()) "NULL" else "(ZynVal[]){${values.joinToString(", ")}}"
            return "({ ${setup}zyn_record(&${shape(info, e.pos)}, $array); })"
        }

        /** user.copy(age = 37): values not given are taken from the original. */
        private fun copyCall(e: Call, receiver: Expr, info: DataInfo): String {
            val names = info.fields.map { it.first }
            val original = fresh("orig")
            val setup = StringBuilder("ZynVal $original = ${expr(receiver)}; ")
            val temps = arrayOfNulls<String>(names.size)
            fun bind(i: Int, a: Expr) {
                temps[i] = fresh("a").also { setup.append("ZynVal $it = ${boxed(a)}; ") }
            }
            e.args.forEachIndexed { i, a -> bind(i, a) }
            for ((n, a) in e.named) bind(names.indexOf(n), a)
            val values = names.indices.map { i -> temps[i] ?: "zyn_field($original, $i)" }
            return "({ ${setup}zyn_record(&${shape(info, e.pos)}, (ZynVal[]){${values.joinToString(", ")}}); })"
        }

        // ---- match ----

        private fun matchExpr(e: MatchExpr): String {
            val type = typeOf(e)
            val resultC = cReturn(type, e.pos) // void when used as a statement
            val result = fresh("m")
            val done = fresh("done")
            val sb = StringBuilder("({ ")
            if (resultC != "void") sb.append("$resultC $result; ")
            val subject = e.subject
            val subj = fresh("subj")
            var subjC = "ZynVal"
            if (subject != null) {
                subjC = cType(typeOf(subject), subject.pos)
                sb.append("$subjC $subj = ${expr(subject)}; ")
            }
            for (arm in e.arms) {
                val next = fresh("next")
                scoped {
                    sb.append("{ ")
                    when {
                        subject != null -> pattern(arm.pattern!!, subj, subjC, next, sb)
                        arm.condition != null -> sb.append("if (!(${expr(arm.condition)})) goto $next; ")
                        else -> {}
                    }
                    arm.guard?.let { sb.append("if (!(${expr(it)})) goto $next; ") }
                    sb.append(blockText(arm.body, if (resultC == "void") null else result, resultC))
                    sb.append(" goto $done; } $next: ; ")
                }
            }
            sb.append("zyn_error(\"Runtime error\", \"No branch of 'match' matched\", ${ln(e.pos)}); $done: ; ")
            if (resultC != "void") sb.append("$result; ")
            sb.append("})")
            return sb.toString()
        }

        /** C code testing [subj] (of C type [subjC]) against [p]: binds names, and jumps to [fail] when it doesn't match. */
        private fun pattern(p: Pattern, subj: String, subjC: String, fail: String, sb: StringBuilder) {
            val boxedSubj = adapt(subj, subjC, "ZynVal")
            fun constant(v: Any): String = when (v) {
                is Long -> "zyn_v_int(${if (v == Long.MIN_VALUE) "INT64_MIN" else "INT64_C($v)"})"
                is Double -> "zyn_v_float(${floatLiteral(v)})"
                is Boolean -> "zyn_v_bool($v)"
                is Char -> "zyn_v_char(${v.code})"
                is String -> "zyn_v_str(${literal(v)})"
                else -> "ZYN_NULLV"
            }
            when (p) {
                is WildcardPattern -> {}
                is LiteralPattern -> if (p.value == ZynNull) {
                    sb.append("if (!zyn_is_null($boxedSubj)) goto $fail; ")
                } else {
                    sb.append("if (!zyn_eq($boxedSubj, ${constant(p.value)})) goto $fail; ")
                }
                is RangePattern ->
                    sb.append("if (!zyn_in_range($boxedSubj, ${constant(p.start)}, ${constant(p.end)}, ${p.inclusive}, ${ln(p.pos)})) goto $fail; ")
                is NamePattern -> if (!p.name[0].isUpperCase()) {
                    val t = checker.patternTypes.getValue(p)
                    val c = cType(t, p.pos)
                    sb.append("$c ${declare(p.name, t)} = ${adapt(subj, subjC, c)}; ")
                } else when (val target = checker.patternTargets[p]) {
                    is VariantInfo, is DataInfo -> sb.append("if (!zyn_has_shape($boxedSubj, &${shape(target, p.pos)})) goto $fail; ")
                    else -> { // a constant like PI
                        val v = lookupTyped(p.name)!!
                        sb.append("if (!zyn_eq($boxedSubj, ${adapt(v.c, v.storage, "ZynVal")})) goto $fail; ")
                    }
                }
                is ConstructorPattern -> {
                    val target = checker.patternTargets.getValue(p)
                    sb.append("if (!zyn_has_shape($boxedSubj, &${shape(target, p.pos)})) goto $fail; ")
                    val args = p.args ?: return
                    for ((i, sub) in args.withIndex()) {
                        if (sub is WildcardPattern) continue
                        val field = fresh("fld")
                        sb.append("ZynVal $field = zyn_field($boxedSubj, $i); ")
                        pattern(sub, field, "ZynVal", fail, sb)
                    }
                }
            }
        }

        /** The C name of a built-in, like zs_seq_take__i (see zyn_std.h). */
        private fun builtinName(sig: Sig): String {
            val kinds = sig.params.joinToString("") { p ->
                if (p.vararg) "V" else when (norm(p.type)) {
                    Types.INT -> "i"; Types.FLOAT -> "f"; Types.BOOL -> "b"; Types.CHAR -> "c"; Types.STRING -> "s"
                    else -> "v"
                }
            }
            return "zs_${stdName(sig)}__$kinds"
        }

        /** A call to a built-in: list.take(2), take(list, 2), sqrt(x), xs?.size() ... */
        private fun builtinCall(e: Call, sig: Sig): Pair<String, String> {
            val implicit = checker.implicitThis[e] != null
            val receiverExpr: Expr? = when {
                sig.receiver == null -> null
                implicit -> ThisExpr(e.pos)
                e.callee is Get -> (e.callee as Get).obj
                else -> e.args[0]
            }
            val args = if (sig.receiver != null && e.callee !is Get && !implicit) e.args.drop(1) else e.args
            val safe = (e.callee as? Get)?.safe == true
            val ret = cReturn(sig.ret, e.pos)

            // Everything runs in the order it's written, into temporaries; then the call.
            val setup = StringBuilder()
            val values = mutableListOf<String>()
            val r = fresh("r")
            val receiverC = sig.receiver?.let { cType(it, e.pos) }
            if (receiverExpr is ThisExpr) {
                setup.append("$receiverC $r = ${adapt(thisCode(e.pos).first, thisCode(e.pos).second, receiverC!!)}; ")
            } else if (receiverExpr != null) {
                if (safe) setup.append("ZynVal $r = ${boxed(receiverExpr)}; ")
                else setup.append("$receiverC $r = ${adapt(expr(receiverExpr), wanted(receiverExpr), receiverC!!)}; ")
            }
            val varargIndex = sig.params.indexOfFirst { it.vararg }
            if (varargIndex >= 0) {
                val items = args.drop(varargIndex)
                values += items.size.toString()
                values += if (items.isEmpty()) "NULL" else "(ZynVal[]){${items.joinToString(", ") { boxed(it) }}}"
            } else {
                val slots = arrayOfNulls<String>(sig.params.size)
                fun bind(i: Int, arg: Expr) {
                    val t = fresh("a")
                    val pc = cType(sig.params[i].type, arg.pos)
                    setup.append("$pc $t = ${adapt(expr(arg), wanted(arg), pc)}; ")
                    slots[i] = t
                }
                args.forEachIndexed { i, a -> bind(i, a) }
                for ((name, a) in e.named) bind(sig.params.indexOfFirst { it.name == name }, a)
                values += slots.map { it!! }
            }
            val receiverArg = if (receiverExpr == null) emptyList() else listOf(if (safe) adapt(r, "ZynVal", receiverC!!) else r)
            val callText = "${builtinName(sig)}(${(receiverArg + values + ln(e.pos).toString()).joinToString(", ")})"
            if (!safe) return "({ $setup$callText; })" to ret
            val result = if (ret == "void") "({ $callText; ZYN_NULLV; })" else adapt(callText, ret, "ZynVal")
            return "({ $setup zyn_is_null($r) ? ZYN_NULLV : $result; })" to "ZynVal"
        }

        private fun userCall(e: Call): Pair<String, String> {
            val callee = e.callee as? Variable ?: nativeNotYet("calling methods and function values", "N5", e.pos)
            val name = callee.name
            if (lookup(name) != null) nativeNotYet("calling function values", "N3", e.pos)
            if (name == "println" || name == "print") {
                if (e.args.isEmpty()) return "zyn_println_empty()" to "void"
                return "zyn_$name(${toStr(e.args[0])})" to "void"
            }
            nativeNotYet("the built-in function '$name'", "N2", e.pos)
        }

        /** A call to a top-level fn: arguments run in the order written, then go to their parameters. */
        private fun topCall(e: Call, fn: FnDecl): Pair<String, String> {
            val sig = checker.fnSigs.getValue(fn)

            // Arguments run in the order they're written, then go to their parameters.
            val temps = arrayOfNulls<String>(sig.params.size)
            val setup = StringBuilder()
            fun bind(i: Int, arg: Expr) {
                val t = fresh("a")
                val pc = cType(sig.params[i].type, arg.pos)
                setup.append("$pc $t = ${adapt(valueOf(arg), valueCType(arg), pc)}; ")
                temps[i] = t
            }
            e.args.forEachIndexed { i, arg -> bind(i, arg) }
            for ((argName, arg) in e.named) bind(sig.params.indexOfFirst { it.name == argName }, arg)
            val args = sig.params.indices.joinToString(", ") { i ->
                temps[i] ?: fn.params[i].default!!.let { d -> adapt(valueOf(d), valueCType(d), cType(sig.params[i].type, d.pos)) }
            }
            val callText = "${cName(fn)}($args)"
            val ret = cReturn(sig.ret, e.pos)
            return (if (setup.isEmpty()) callText else "({ $setup$callText; })") to ret
        }
    }
}
