package zyn

import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Opcodes.*
import zyn.TokenType.*

/*
 * The compiler: turns each type-checked Zyn file of a program into a JVM class.
 *
 *   geometry.zyn → class GeometryZyn (utils/text.zyn → utils/TextZyn, the prelude → ZynPrelude),
 *   in a project's package (zynproject.<project>, or <group>.<project>): zynproject/hello_zyn/utils/TextZyn
 *   Classes and interfaces are JVM classes of their own, in the file's package: zynproject/hello_zyn/utils/Dog
 *     - each top-level fn      → a static method
 *     - each top-level let/var → a static field
 *     - the top-level code     → zyn$run() for the main file; zyn$init() for an imported file, which runs
 *                                once, when it's first imported (like the interpreter)
 *     - test blocks            → test$0(), test$1(), ... and zyn$testInit() (see Zyn.runTests)
 *     - main(String[])         → starts zyn$run() through the runtime (zyn.runtime.Zyn)
 *
 * Bytecode is written with ASM. Types come from the type checker, which must run first.
 * Features the compiler can't handle yet stop with a "Compile error" that says so.
 */

/** How a Zyn value is stored on the JVM. */
enum class JType(val desc: String, val slots: Int) {
    LONG("J", 2), DOUBLE("D", 2), BOOL("Z", 1), CHAR("C", 1),
    STRING("Ljava/lang/String;", 1), OBJECT("Ljava/lang/Object;", 1), VOID("V", 0);

    fun load() = when (this) { LONG -> LLOAD; DOUBLE -> DLOAD; BOOL, CHAR -> ILOAD; else -> ALOAD }
    fun ret() = when (this) { LONG -> LRETURN; DOUBLE -> DRETURN; BOOL, CHAR -> IRETURN; VOID -> Opcodes.RETURN; else -> ARETURN }
}

private const val RT = "zyn/runtime/Zyn"

/** Where `continue` and `break` jump to in a loop. */
private class Loop(val continueLabel: Label, val breakLabel: Label)

/**
 * Where a variable lives. [nested] is set for a fn declared inside another one (stored as a function value).
 *   LocalVar      a JVM local
 *   CellVar       a JVM local holding a Ref: a `var` that a lambda captures, shared with it
 *   FieldVar      a field of the running lambda: a captured value
 *   CellFieldVar  a field of the running lambda holding a Ref: a captured `var`
 */
private sealed class JVar(val type: JType, val nested: FnDecl? = null)
private class LocalVar(val slot: Int, type: JType) : JVar(type)
private class CellVar(val slot: Int, type: JType, nested: FnDecl? = null) : JVar(type, nested)
private class FieldVar(val owner: String, val field: String, type: JType) : JVar(type)
private class CellFieldVar(val owner: String, val field: String, type: JType, nested: FnDecl? = null) : JVar(type, nested)

private const val REF = "zyn/runtime/Ref"
private const val FN = "zyn/runtime/Fn"

/** The name and descriptor of Fn's call method for [arity] arguments. */
private fun callMethod(arity: Int): Pair<String, String> =
    if (arity <= 3) "call$arity" to "(${"Ljava/lang/Object;".repeat(arity)})Ljava/lang/Object;"
    else "callN" to "([Ljava/lang/Object;)Ljava/lang/Object;"

fun compileError(message: String, pos: Pos) = ZynError("Compile error", message, pos)

/** Something the type checker allows but the compiler can't handle: a gap in Zyn ([milestone] is where it began). */
@Suppress("UNUSED_PARAMETER")
private fun notYet(what: String, milestone: String, pos: Pos): Nothing =
    throw compileError("The compiler can't handle $what yet. 'zyn run' can run it (please report this as a bug)", pos)

/**
 * What the compilers of a program's files share: where each declaration lives on the JVM.
 * Every file is declared (registered here) before any is compiled, so files can use each other.
 */
class JvmProgram(val checker: Checker, basePackage: String = "") {
    /** A project's package ("zynproject/hello_zyn/"), before every class of the program; "" for a single file. */
    private val prefix = if (basePackage.isEmpty()) "" else "$basePackage/"

    /** File key ("" for the main file, PRELUDE_FILE, or a module's file) → its JVM class. */
    val classes = mutableMapOf<String, String>()

    /** FnDecl, LetStmt, DataInfo, VariantInfo, ClassInfo → the JVM class of the file declaring it. */
    val owners = java.util.IdentityHashMap<Any, String>()

    /** Top-level fns and extension functions → their method names (extension overloads get different names). */
    val methodNames = java.util.IdentityHashMap<FnDecl, String>()

    /** Data types and variants → the static field holding their shape, and their declared fields (for defaults). */
    val shapeFields = java.util.IdentityHashMap<Any, String>()
    val recordParams = java.util.IdentityHashMap<Any, List<Param>>()

    /**
     * The JVM class for a file: the main file by its name, modules in packages by their folders, all in the
     * project's package: src/pets/dogs.zyn of the project hello-zyn → zynproject/hello_zyn/pets/DogsZyn.
     */
    fun classFor(fileKey: String, mainFile: String): String = prefix + when (fileKey) {
        "" -> classNameFor(mainFile)
        PRELUDE_FILE -> "ZynPrelude"
        else -> fileKey.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" } + classNameFor(fileKey)
    }
}

/** The JVM class name for a file: "bench.zyn" → "BenchZyn". */
fun classNameFor(file: String): String {
    val base = file.substringAfterLast('/').removeSuffix(".zyn")
        .split('-', '_', '.').filter { it.isNotEmpty() }
        .joinToString("") { part -> part.replaceFirstChar { it.uppercase() } }
        .filter { it.isLetterOrDigit() }
    return (if (base.isEmpty() || !base[0].isLetter()) "Program$base" else base) + "Zyn"
}

/** Compiles one file: [fileKey] is "" for the main file, PRELUDE_FILE, or the module's file. */
class Compiler(private val checker: Checker, private val file: String, private val fileKey: String, private val program: JvmProgram) {
    val className = program.classes.getValue(fileKey)

    private val globals = mutableMapOf<String, JType>()
    private val functions = mutableMapOf<String, FnDecl>()
    private lateinit var cw: ClassWriter

    /** Classes made for lambdas and function values, besides the main class. */
    private val extraClasses = mutableMapOf<String, ByteArray>()

    private val shapeDecls = mutableListOf<Triple<String, Any, List<String>>>() // field, info, field names
    private val recordParams get() = program.recordParams

    /** Classes and interfaces declared in the program. */
    private val classDecls = mutableListOf<ClassDecl>()

    /** This file's extension functions, with their JVM method names. */
    private val extensionNames = java.util.IdentityHashMap<FnDecl, String>()
    private val sigToDecl by lazy { java.util.IdentityHashMap<Sig, FnDecl>().also { m -> checker.fnSigs.forEach { (d, sig) -> m[sig] = d } } }

    /**
     * The JVM name of a Zyn class: its own name, in its file's package (the file's folder), like Kotlin.
     * Animal in app.zyn → Animal; in pets/dogs.zyn → pets.Animal. Java, and tools that load classes by
     * name (plugin.yml, frameworks), use these names.
     */
    private fun jvmName(info: ClassInfo): String {
        val pkg = (program.owners[info] ?: className).substringBeforeLast('/', "")
        return if (pkg.isEmpty()) info.name else "$pkg/${info.name}"
    }
    private var lambdaCount = 0
    private val fnRefClasses = java.util.IdentityHashMap<FnDecl, String>()
    private lateinit var statements: List<Stmt>

    private fun newClassWriter() = object : ClassWriter(COMPUTE_FRAMES) {
        override fun getCommonSuperClass(type1: String, type2: String) = if (type1 == type2) type1 else "java/lang/Object"
    }

    /** Registers this file's declarations in [program], so other files can use them. Runs before [compile]. */
    fun declare(stmts: List<Stmt>) {
        statements = stmts
        // Frames only need a common superclass when branches leave different types on the stack: Object fits both.
        cw = newClassWriter()
        cw.visit(V17, ACC_PUBLIC or ACC_FINAL or ACC_SUPER, className, null, "java/lang/Object", null)
        cw.visitSource(file, null)

        for (stmt in stmts) {
            when (stmt) {
                is FnDecl -> {
                    if (stmt.receiver != null) {
                        extensionNames[stmt] = "ext\$${stmt.name}\$${extensionNames.size}"
                        program.methodNames[stmt] = extensionNames.getValue(stmt)
                    } else {
                        functions[stmt.name] = stmt
                        program.methodNames[stmt] = stmt.name
                    }
                    program.owners[stmt] = className
                }
                is LetStmt -> {
                    val type = valueType(checker.letTypes.getValue(stmt), stmt.pos)
                    globals[stmt.name] = type
                    program.owners[stmt] = className
                    cw.visitField(ACC_PUBLIC or ACC_STATIC, stmt.name, type.desc, null, null).visitEnd()
                }
                is DataDecl -> {
                    val info = checker.declInfos.getValue(stmt) as DataInfo
                    addShape("shape\$${stmt.name}", info, stmt.fields)
                }
                is EnumDecl -> {
                    val info = checker.declInfos.getValue(stmt) as EnumInfo
                    for ((v, decl) in info.variants.zip(stmt.variants)) addShape("shape\$${stmt.name}\$${v.name}", v, decl.fields ?: emptyList())
                }
                is ClassDecl -> {
                    classDecls += stmt
                    program.owners[checker.declInfos.getValue(stmt) as ClassInfo] = className
                }
                else -> {}
            }
        }
    }

    /** Compiles the file. Returns the class files: JVM internal name → bytes. */
    fun compile(): Map<String, ByteArray> {
        for (fn in functions.values) compileFunction(fn)
        for ((fn, name) in extensionNames) compileFunction(fn, name)
        for (c in classDecls) compileClass(c)
        compileShapes()
        compileRun(statements)
        if (fileKey == "") {
            compileTests(statements)
            compileMain()
        }
        cw.visitEnd()
        return mapOf(className to cw.toByteArray()) + extraClasses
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
        // Collections, ranges, functions, nullable values and generic values are objects (numbers boxed as Long, Double, ...)
        else -> when {
            n is NullableType || n is VarType || n is ParamType || n == Types.ANY || n is FnType -> JType.OBJECT
            n is SimpleType && n.name in setOf("List", "MutableList", "Map", "MutableMap", "Range", "Iterable") -> JType.OBJECT
            n is SimpleType && (checker.dataInfo(n.name) != null || checker.enumInfo(n.name) != null || checker.classInfo(n.name) != null) -> JType.OBJECT
            JavaInterop.isJava(n) -> JType.OBJECT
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

    private fun compileFunction(fn: FnDecl, jvmMethodName: String = fn.name) {
        val sig = checker.fnSigs[fn] ?: throw compileError("'${fn.name}' was never type-checked", fn.pos)
        val receiver = sig.receiver?.let { valueType(it, fn.pos) }
        val params = sig.params.map { valueType(it.type, fn.pos) }
        val ret = returnType(sig.ret, fn.pos)
        annotatedBridge(cw, fn, listOfNotNull(sig.receiver) + sig.params.map { it.type }, sig.ret, className, jvmMethodName, static = true)
        val mv = cw.visitMethod(ACC_PUBLIC or ACC_STATIC, jvmMethodName, descriptor(listOfNotNull(receiver) + params, ret), null, null)
        if (!hasTypedBridge(fn, listOfNotNull(sig.receiver) + sig.params.map { it.type }, sig.ret)) writeAnnotations(fn, mv::visitAnnotation)
        mv.visitCode()
        val gen = MethodGen(mv, ret, fn.name, topLevel = false, cellNames = FreeVars.capturedInside(fn.body.statements))
        if (receiver != null) {
            // In an extension function, `this` is the receiver
            val slot = gen.declare(null, receiver)
            gen.thisVar = LocalVar(slot, receiver)
            gen.thisType = sig.receiver
        }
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
        try { mv.visitMaxs(0, 0) } catch (ex: RuntimeException) { throw IllegalStateException("Bad bytecode in ${fn.name} (${file})", ex) }
        mv.visitEnd()
    }

    /** Runs the zyn$init() of each file this one imports, in order (each runs once). */
    private fun initImports(mv: MethodVisitor) {
        for (f in checker.importsOf[fileKey] ?: emptyList()) {
            mv.visitMethodInsn(INVOKESTATIC, program.classes.getValue(f), "zyn\$init", "()V", false)
        }
    }

    /**
     * The main file's zyn$run(): its imports, its top-level code, then main() if there is one.
     * An imported file's zyn$init() runs its imports and its top-level code the first time it's called.
     */
    private fun compileRun(stmts: List<Stmt>) {
        if (fileKey == PRELUDE_FILE) return // only declarations
        val isMain = fileKey == ""
        // zyn$init() runs once: when the program starts, when another file imports this one, or when Java
        // first uses one of its classes (a plugin's class, say), so top-level values are always set up
        cw.visitField(ACC_PUBLIC or ACC_STATIC, "zyn\$started", "Z", null, null).visitEnd()
        val mv = cw.visitMethod(ACC_PUBLIC or ACC_STATIC, "zyn\$init", "()V", null, null)
        mv.visitCode()
        val first = Label()
        mv.visitFieldInsn(GETSTATIC, className, "zyn\$started", "Z")
        mv.visitJumpInsn(IFEQ, first)
        mv.visitInsn(Opcodes.RETURN)
        mv.visitLabel(first)
        mv.visitInsn(ICONST_1)
        mv.visitFieldInsn(PUTSTATIC, className, "zyn\$started", "Z")
        initImports(mv)
        val code = stmts.filter { it !is FnDecl && it !is TestDecl && it !is ClassDecl && it !is ImportStmt }
        MethodGen(mv, JType.VOID, "zyn\$init", topLevel = true, cellNames = FreeVars.capturedInside(code)).statements(code)
        mv.visitInsn(Opcodes.RETURN)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
        if (!isMain) return

        // The main file's zyn$run(): the checks, its code, then main() if there is one
        val run = cw.visitMethod(ACC_PUBLIC or ACC_STATIC, "zyn\$run", "()V", null, null)
        run.visitCode()
        val gen = MethodGen(run, JType.VOID, "zyn\$run", topLevel = true)
        mainProblem(stmts)?.let { (message, pos) ->
            gen.line(pos)
            gen.throwError(message)
        }
        run.visitMethodInsn(INVOKESTATIC, className, "zyn\$init", "()V", false)
        functions["main"]?.let { main ->
            // fn main() or fn main(args: List<String>)
            val sig = checker.fnSigs.getValue(main)
            val params = sig.params.map { valueType(it.type, main.pos) }
            val ret = returnType(sig.ret, main.pos)
            if (params.size == 1) run.visitMethodInsn(INVOKESTATIC, RT, "argsList", "()Ljava/util/List;", false)
            run.visitMethodInsn(INVOKESTATIC, className, "main", descriptor(params, ret), false)
            when (ret.slots) {
                2 -> run.visitInsn(POP2)
                1 -> run.visitInsn(POP)
            }
        }
        run.visitInsn(Opcodes.RETURN)
        run.visitMaxs(0, 0)
        run.visitEnd()
    }

    /**
     * For `zyn test`: zyn$testInit() runs the imports and the top-level let/vars (not the loose code, and
     * not main), zyn$testNames() lists the tests, and test$0(), test$1(), ... run them.
     */
    private fun compileTests(stmts: List<Stmt>) {
        val init = cw.visitMethod(ACC_PUBLIC or ACC_STATIC, "zyn\$testInit", "()V", null, null)
        init.visitCode()
        // Tests skip the loose top-level code: mark the file as started, so its classes don't run it
        init.visitInsn(ICONST_1)
        init.visitFieldInsn(PUTSTATIC, className, "zyn\$started", "Z")
        initImports(init)
        val lets = stmts.filterIsInstance<LetStmt>()
        MethodGen(init, JType.VOID, "zyn\$testInit", topLevel = true, cellNames = FreeVars.capturedInside(lets)).statements(lets)
        init.visitInsn(Opcodes.RETURN)
        init.visitMaxs(0, 0)
        init.visitEnd()

        val tests = stmts.filterIsInstance<TestDecl>()
        val names = cw.visitMethod(ACC_PUBLIC or ACC_STATIC, "zyn\$testNames", "()[Ljava/lang/String;", null, null)
        names.visitCode()
        names.visitLdcInsn(tests.size)
        names.visitTypeInsn(ANEWARRAY, "java/lang/String")
        for ((i, t) in tests.withIndex()) {
            names.visitInsn(DUP)
            names.visitLdcInsn(i)
            names.visitLdcInsn(t.name)
            names.visitInsn(AASTORE)
        }
        names.visitInsn(ARETURN)
        names.visitMaxs(0, 0)
        names.visitEnd()

        for ((i, t) in tests.withIndex()) {
            val mv = cw.visitMethod(ACC_PUBLIC or ACC_STATIC, "test\$$i", "()V", null, null)
            mv.visitCode()
            val gen = MethodGen(mv, JType.VOID, "test \"${t.name}\"", topLevel = false, cellNames = FreeVars.capturedInside(t.body.statements))
            gen.statements(t.body.statements)
            mv.visitInsn(Opcodes.RETURN)
            mv.visitMaxs(0, 0)
            mv.visitEnd()
        }
    }

    // ---- Classes ---------------------------------------------------------------

    /** The topmost declaration of a method: overrides use its JVM signature, so dispatch works with generics. */
    private fun rootOf(m: MethodInfo): MethodInfo {
        val owner = m.owner
        for (s in listOfNotNull(owner.superclass) + owner.interfaces) {
            val inherited = checker.findMethodInfo(s, m.decl.name)
            if (inherited != null) return rootOf(inherited)
        }
        return m
    }

    private fun methodDescriptor(m: MethodInfo): Pair<List<JType>, JType> {
        val sig = checker.methodSigOf(rootOf(m))
        return sig.params.map { valueType(it.type, m.decl.pos) } to returnType(sig.ret, m.decl.pos)
    }

    /** True if [info] or a class it extends has a toString() of its own. */
    private fun hasToString(info: ClassInfo): Boolean =
        info.methods["toString"]?.decl?.params?.isEmpty() == true ||
            (info.superclass?.let { checker.classInfo(it.name) }?.let(::hasToString) ?: false)

    /** All fields in the order they're set up: the superclass's first. */
    private fun allFields(info: ClassInfo): List<Pair<ClassInfo, PropInfo>> =
        (info.superclass?.let { checker.classInfo(it.name) }?.let(::allFields) ?: emptyList()) +
            info.properties.values.map { info to it }

    private fun compileClass(decl: ClassDecl) {
        val info = checker.declInfos.getValue(decl) as ClassInfo
        val name = jvmName(info)
        val superName = info.superclass?.let { superJvmName(it) } ?: "java/lang/Object"
        val w = newClassWriter()
        val access = if (decl.isInterface) ACC_PUBLIC or ACC_INTERFACE or ACC_ABSTRACT
            else ACC_PUBLIC or ACC_SUPER or (if (decl.isOpen) 0 else ACC_FINAL)
        w.visit(V17, access, name, null, if (decl.isInterface) "java/lang/Object" else superName,
            info.interfaces.map { superJvmName(it) }.toTypedArray())
        w.visitSource(file, null)
        writeAnnotations(decl, w::visitAnnotation)

        if (!decl.isInterface) {
            for (prop in info.properties.values) {
                val fv = w.visitField(ACC_PUBLIC, prop.name, valueType(prop.type ?: ErrorType, decl.pos).desc, null, null)
                decl.members.firstOrNull { it is LetStmt && it.name == prop.name }?.let { member -> writeAnnotations(member, fv::visitAnnotation) }
                fv.visitEnd()
            }
            compileConstructor(w, decl, info, name, superName)
        }
        for (m in info.methods.values) compileMethod(w, m, info, name, decl.isInterface)
        if (fileKey != PRELUDE_FILE) {
            // Using the class (from Java too) first sets up its file's top-level values
            val clinit = w.visitMethod(ACC_STATIC, "<clinit>", "()V", null, null)
            clinit.visitCode()
            clinit.visitMethodInsn(INVOKESTATIC, className, "zyn\$init", "()V", false)
            clinit.visitInsn(Opcodes.RETURN)
            clinit.visitMaxs(0, 0)
            clinit.visitEnd()
        }
        // Classes extending Java classes keep Java's toString()
        if (!decl.isInterface && !hasToString(info) && !extendsJava(info)) compileToString(w, info, name)
        w.visitEnd()
        extraClasses[name] = w.toByteArray()
    }

    private fun compileConstructor(w: ClassWriter, decl: ClassDecl, info: ClassInfo, name: String, superName: String) {
        val sig = info.ctorSig!!
        val params = sig.params.map { valueType(it.type, decl.pos) }
        val mv = w.visitMethod(ACC_PUBLIC, "<init>", descriptor(params, JType.VOID), null, null)
        mv.visitCode()
        val code = decl.members.flatMap { m -> when (m) { is LetStmt -> listOf(ExprStmt(m.value, m.pos)); is InitBlock -> m.body.statements; else -> emptyList() } }
        val gen = MethodGen(mv, JType.VOID, "<init>", topLevel = false, cellNames = FreeVars.capturedInside(code), firstSlot = 1)
        gen.thisVar = LocalVar(0, JType.OBJECT)
        gen.thisType = info.type()
        decl.params.zip(params).forEach { (cp, t) -> gen.declare(cp.param.name, t) }
        gen.constructorBody(decl, info, name, superName)
        mv.visitInsn(Opcodes.RETURN)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }

    private fun compileMethod(w: ClassWriter, m: MethodInfo, info: ClassInfo, owner: String, inInterface: Boolean) {
        val (rootParams, rootRet) = methodDescriptor(m)
        val desc = descriptor(rootParams, rootRet)
        val bridged = checker.javaOverrides[m]?.let { jm -> javaOverrideBridge(w, m, jm, owner, desc, inInterface) } ?: false
        val sig0 = checker.methodSigOf(m)
        val typedBridge = checker.javaOverrides[m] == null && hasTypedBridge(m.decl, sig0.params.map { it.type }, sig0.ret)
        if (!m.decl.isAbstract && typedBridge) annotatedBridge(w, m.decl, sig0.params.map { it.type }, sig0.ret, owner, m.decl.name, static = false, ownerIsInterface = inInterface)
        if (m.decl.isAbstract) {
            w.visitMethod(ACC_PUBLIC or ACC_ABSTRACT, m.decl.name, desc, null, null).visitEnd()
            return
        }
        val sig = checker.methodSigOf(m)
        val mv = w.visitMethod(ACC_PUBLIC, m.decl.name, desc, null, null)
        if (!bridged && !typedBridge) writeAnnotations(m.decl, mv::visitAnnotation)
        mv.visitCode()
        val gen = MethodGen(mv, rootRet, m.decl.name, topLevel = false, cellNames = FreeVars.capturedInside(m.decl.body.statements), firstSlot = 1)
        gen.thisVar = LocalVar(0, JType.OBJECT)
        gen.thisType = info.type()
        gen.methodBody(m.decl, sig, rootParams)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }

    /** Dog(name=Rex, energy=10), like the interpreter, for classes without their own toString(). */
    private fun compileToString(w: ClassWriter, info: ClassInfo, owner: String) {
        val mv = w.visitMethod(ACC_PUBLIC, "toString", "()Ljava/lang/String;", null, null)
        mv.visitCode()
        mv.visitTypeInsn(NEW, "java/lang/StringBuilder")
        mv.visitInsn(DUP)
        mv.visitLdcInsn("${info.name}(")
        mv.visitMethodInsn(INVOKESPECIAL, "java/lang/StringBuilder", "<init>", "(Ljava/lang/String;)V", false)
        for ((i, f) in allFields(info).withIndex()) {
            val (declaring, prop) = f
            mv.visitLdcInsn((if (i > 0) ", " else "") + prop.name + "=")
            mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false)
            val t = valueType(prop.type ?: ErrorType, Pos(0, 0))
            mv.visitVarInsn(ALOAD, 0)
            mv.visitFieldInsn(GETFIELD, jvmName(declaring), prop.name, t.desc)
            mv.visitMethodInsn(INVOKESTATIC, RT, "str", "(${if (t == JType.STRING) "Ljava/lang/Object;" else t.desc})Ljava/lang/String;", false)
            mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false)
        }
        mv.visitLdcInsn(")")
        mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false)
        mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/StringBuilder", "toString", "()Ljava/lang/String;", false)
        mv.visitInsn(ARETURN)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }

    // ---- Java ---------------------------------------------------------------------

    private fun internalName(c: Class<*>) = c.name.replace('.', '/')

    /** The JVM name of a superclass or interface: a Zyn class, or a Java one. */
    private fun superJvmName(t: SimpleType): String =
        if (JavaInterop.isJava(t)) t.name.replace('.', '/') else jvmName(checker.classInfo(t.name)!!)

    private fun extendsJava(info: ClassInfo): Boolean {
        val s = info.superclass ?: return false
        return JavaInterop.isJava(s) || checker.classInfo(s.name)?.let(::extendsJava) == true
    }

    /** The descriptor type for a Zyn type when Java needs the real class (Lorg/bukkit/Player; instead of Object). */
    private fun typedDesc(t: Type, pos: Pos): String {
        val n = norm(t)
        if (n is SimpleType && JavaInterop.isJava(n)) return "L${n.name.replace('.', '/')};"
        if (n == Types.UNIT || n == Types.NOTHING) return "V"
        return valueType(t, pos).desc
    }

    private fun hasTypedBridge(decl: FnDecl, params: List<Type>, ret: Type): Boolean =
        decl.annotations.isNotEmpty() && (params + ret).any { JavaInterop.isJava(nonNull(it)) }

    /**
     * Annotated fns with Java-typed parameters get a twin whose signature has the real Java classes (Java tools
     * like event systems look for those), carrying the annotations. It calls the fn.
     */
    private fun annotatedBridge(w: ClassWriter, decl: FnDecl, params: List<Type>, ret: Type, owner: String, name: String, static: Boolean, ownerIsInterface: Boolean = false) {
        if (!hasTypedBridge(decl, params, ret)) return
        val typed = params.joinToString("", "(", ")") { typedDesc(it, decl.pos) } + typedDesc(ret, decl.pos)
        val zynParams = params.map { valueType(it, decl.pos) }
        val zynRet = returnType(ret, decl.pos)
        val mv = w.visitMethod(ACC_PUBLIC or (if (static) ACC_STATIC else 0), name, typed, null, null)
        writeAnnotations(decl, mv::visitAnnotation)
        mv.visitCode()
        var slot = 0
        if (!static) { mv.visitVarInsn(ALOAD, 0); slot = 1 }
        for (t in zynParams) {
            mv.visitVarInsn(t.load(), slot)
            slot += t.slots
        }
        mv.visitMethodInsn(if (static) INVOKESTATIC else if (ownerIsInterface) INVOKEINTERFACE else INVOKEVIRTUAL, owner, name, descriptor(zynParams, zynRet), ownerIsInterface)
        val retDesc = typedDesc(ret, decl.pos)
        if (retDesc.startsWith("L") && zynRet == JType.OBJECT) mv.visitTypeInsn(CHECKCAST, retDesc.substring(1, retDesc.length - 1))
        mv.visitInsn(zynRet.ret())
        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }

    /**
     * A method overriding a Java method: when the Java signature differs from Zyn's (int instead of long, ...),
     * a method with Java's signature converts the arguments, calls the Zyn version and converts the result.
     */
    private fun javaOverrideBridge(w: ClassWriter, m: MethodInfo, jm: java.lang.reflect.Method, owner: String, zynDesc: String, inInterface: Boolean): Boolean {
        val javaDesc = org.objectweb.asm.Type.getMethodDescriptor(jm)
        if (javaDesc == zynDesc) return false
        val (zynParams, zynRet) = methodDescriptor(m)
        val mv = w.visitMethod(ACC_PUBLIC, m.decl.name, javaDesc, null, null)
        writeAnnotations(m.decl, mv::visitAnnotation)
        mv.visitCode()
        val gen = MethodGen(mv, zynRet, m.decl.name, topLevel = false)
        mv.visitVarInsn(ALOAD, 0)
        var slot = 1
        for ((i, pc) in jm.parameterTypes.withIndex()) {
            gen.loadJavaArg(pc, slot, zynParams[i], m.decl.pos)
            slot += if (pc == Long::class.javaPrimitiveType || pc == Double::class.javaPrimitiveType) 2 else 1
        }
        mv.visitMethodInsn(if (inInterface) INVOKEINTERFACE else INVOKEVIRTUAL, owner, m.decl.name, zynDesc, inInterface)
        gen.returnToJava(zynRet, jm.returnType, m.decl.pos)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
        return true
    }

    /** Writes the checked annotations of [decl] with [visit] (a class's, method's or field's visitAnnotation). */
    private fun writeAnnotations(decl: Any, visit: (String, Boolean) -> org.objectweb.asm.AnnotationVisitor?) {
        for (a in checker.annotationsOf[decl] ?: return) {
            val retention = a.c.getAnnotation(java.lang.annotation.Retention::class.java)?.value ?: java.lang.annotation.RetentionPolicy.CLASS
            if (retention == java.lang.annotation.RetentionPolicy.SOURCE) continue
            val av = visit(org.objectweb.asm.Type.getDescriptor(a.c), retention == java.lang.annotation.RetentionPolicy.RUNTIME) ?: continue
            for ((name, value) in a.values) writeAnnotationValue(av, name, value, a.c.getMethod(name).returnType)
            av.visitEnd()
        }
    }

    private fun writeAnnotationValue(av: org.objectweb.asm.AnnotationVisitor, name: String?, value: Any, type: Class<*>) {
        when {
            type.isArray -> {
                val array = av.visitArray(name)
                for (item in value as List<*>) writeAnnotationValue(array, null, item!!, type.componentType)
                array.visitEnd()
            }
            value is JavaEnumConstant -> av.visitEnum(name, org.objectweb.asm.Type.getDescriptor(value.c), value.name)
            type == Int::class.javaPrimitiveType -> av.visit(name, (value as Long).toInt())
            type == Short::class.javaPrimitiveType -> av.visit(name, (value as Long).toInt().toShort())
            type == Byte::class.javaPrimitiveType -> av.visit(name, (value as Long).toInt().toByte())
            type == Float::class.javaPrimitiveType -> av.visit(name, (value as Double).toFloat())
            else -> av.visit(name, value) // Long, Double, Boolean, Char, String
        }
    }

    private fun addShape(field: String, info: Any, params: List<Param>) {
        program.shapeFields[info] = field
        program.owners[info] = className
        recordParams[info] = params
        shapeDecls += Triple(field, info, params.map { it.name })
        cw.visitField(ACC_PUBLIC or ACC_STATIC or ACC_FINAL, field, "Lzyn/runtime/RecordShape;", null, null).visitEnd()
    }

    /** Creates the shapes when the class loads: static RecordShape shape$User = new RecordShape(...) */
    private fun compileShapes() {
        if (shapeDecls.isEmpty()) return
        val mv = cw.visitMethod(ACC_STATIC, "<clinit>", "()V", null, null)
        mv.visitCode()
        for ((field, info, fields) in shapeDecls) {
            val (typeName, name, isVariant) = when (info) {
                is VariantInfo -> Triple(info.enum.name, info.name, true)
                is DataInfo -> Triple(info.name, info.name, false)
                else -> error("shape")
            }
            mv.visitTypeInsn(NEW, "zyn/runtime/RecordShape")
            mv.visitInsn(DUP)
            mv.visitLdcInsn(typeName)
            mv.visitLdcInsn(name)
            mv.visitLdcInsn(fields.size)
            mv.visitTypeInsn(ANEWARRAY, "java/lang/String")
            for ((i, f) in fields.withIndex()) {
                mv.visitInsn(DUP)
                mv.visitLdcInsn(i)
                mv.visitLdcInsn(f)
                mv.visitInsn(AASTORE)
            }
            mv.visitInsn(if (isVariant) ICONST_1 else ICONST_0)
            mv.visitMethodInsn(INVOKESPECIAL, "zyn/runtime/RecordShape", "<init>", "(Ljava/lang/String;Ljava/lang/String;[Ljava/lang/String;Z)V", false)
            mv.visitFieldInsn(PUTSTATIC, className, field, "Lzyn/runtime/RecordShape;")
        }
        mv.visitInsn(Opcodes.RETURN)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }

    private fun shapeField(info: Any, pos: Pos): String =
        program.shapeFields[info] ?: throw compileError("This type was never declared", pos)

    private fun functionTypeOf(fn: FnDecl): FnType {
        val sig = checker.fnSigs.getValue(fn)
        return FnType(sig.params.map { it.type }, sig.ret)
    }

    /** A class whose objects call a top-level fn: for using the fn as a value, like map(::double). */
    private fun fnRefClass(fn: FnDecl): String = fnRefClasses.getOrPut(fn) {
        val sig = checker.fnSigs.getValue(fn)
        val refClass = "$className\$Ref\$${fn.name}" + if (fnRefClasses.values.any { it == "$className\$Ref\$${fn.name}" }) "\$${fnRefClasses.size}" else ""
        val w = newClassWriter()
        w.visit(V17, ACC_FINAL or ACC_SUPER, refClass, null, FN, null)
        w.visitSource(file, null)
        val ctor = w.visitMethod(0, "<init>", "()V", null, null)
        ctor.visitCode()
        ctor.visitVarInsn(ALOAD, 0)
        ctor.visitLdcInsn(fn.name)
        ctor.visitMethodInsn(INVOKESPECIAL, FN, "<init>", "(Ljava/lang/String;)V", false)
        ctor.visitInsn(Opcodes.RETURN)
        ctor.visitMaxs(0, 0)
        ctor.visitEnd()
        val arity = sig.params.size
        val (method, desc) = callMethod(arity)
        val mv = w.visitMethod(ACC_PUBLIC, method, desc, null, null)
        mv.visitCode()
        val params = sig.params.map { valueType(it.type, fn.pos) }
        for ((i, t) in params.withIndex()) {
            if (arity <= 3) mv.visitVarInsn(ALOAD, 1 + i) else { mv.visitVarInsn(ALOAD, 1); mv.visitLdcInsn(i); mv.visitInsn(AALOAD) }
            val gen = MethodGen(mv, JType.OBJECT, fn.name, false)
            gen.unboxPublic(t)
        }
        val ret = returnType(sig.ret, fn.pos)
        mv.visitMethodInsn(INVOKESTATIC, program.owners.getValue(fn), program.methodNames.getValue(fn), descriptor(params, ret), false)
        MethodGen(mv, JType.OBJECT, fn.name, false).boxResult(ret)
        mv.visitInsn(ARETURN)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
        w.visitEnd()
        extraClasses[refClass] = w.toByteArray()
        refClass
    }

    /** The standard Java entry point, so `java -jar` can run the program. */
    private fun compileMain() {
        val mv = cw.visitMethod(ACC_PUBLIC or ACC_STATIC, "main", "([Ljava/lang/String;)V", null, null)
        mv.visitCode()
        mv.visitLdcInsn(org.objectweb.asm.Type.getObjectType(className))
        mv.visitVarInsn(ALOAD, 0)
        mv.visitMethodInsn(INVOKESTATIC, RT, "start", "(Ljava/lang/Class;[Ljava/lang/String;)V", false)
        mv.visitInsn(Opcodes.RETURN)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }

    /** Writes the bytecode of one method. */
    /**
     * Writes the bytecode of one method: a fn, the top-level code, or a lambda's call method.
     * In a lambda, [owner] is the lambda's class, [firstSlot] skips `this` and the arguments, and
     * [boxedReturn] means results are returned as objects (with Unit as zyn.runtime.Unit).
     */
    private inner class MethodGen(
        val mv: MethodVisitor,
        val returnType: JType,
        val name: String,
        val topLevel: Boolean,
        /** Names that inner lambdas use: `var`s with these names are stored in cells. */
        val cellNames: Set<String> = emptySet(),
        firstSlot: Int = 0,
        val owner: String? = null,
        val boxedReturn: Boolean = false,
        val unitReturn: Boolean = false,
    ) {
        private val scopes = ArrayDeque<MutableMap<String, JVar>>().apply { addLast(mutableMapOf()) }
        private var nextSlot = firstSlot
        private val loops = ArrayDeque<Loop>()

        /** `this`: the object in a method or constructor, the receiver in an extension function. */
        var thisVar: JVar? = null
        var thisType: Type? = null

        private fun loadThis(pos: Pos): JType {
            val v = thisVar ?: throw compileError("'this' isn't available here", pos)
            return loadVar(v)
        }

        /** The body of a constructor: the superclass's constructor, then properties and init blocks in order. */
        fun constructorBody(decl: ClassDecl, info: ClassInfo, owner: String, superName: String) {
            val superRef = decl.supers.firstOrNull { it.args != null }
            val superInfo = info.superclass?.let { checker.classInfo(it.name) }
            mv.visitVarInsn(ALOAD, 0)
            val javaSuper = checker.javaSuperCtors[info]
            if (superRef != null && javaSuper != null) {
                javaArgs(javaSuper.target, superRef.args!!)
                mv.visitMethodInsn(INVOKESPECIAL, superName, "<init>", org.objectweb.asm.Type.getConstructorDescriptor(javaSuper.target as java.lang.reflect.Constructor<*>), false)
            } else if (superRef != null && superInfo != null) {
                val superSig = superInfo.ctorSig!!
                val superParams = superSig.params.map { valueType(it.type, decl.pos) }
                val defaults = superInfo.decl.params.map { it.param.default }
                pushOrderedArgs(superSig.params.map { it.name }, superRef.args!!, superRef.named, superParams, defaults, superRef.pos)
                mv.visitMethodInsn(INVOKESPECIAL, superName, "<init>", descriptor(superParams, JType.VOID), false)
            } else {
                mv.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            }
            for (cp in decl.params) {
                if (!cp.property) continue
                val prop = info.properties.getValue(cp.param.name)
                val t = valueType(prop.type!!, decl.pos)
                mv.visitVarInsn(ALOAD, 0)
                coerce(loadVariable(cp.param.name, decl.pos), t, decl.pos)
                mv.visitFieldInsn(PUTFIELD, owner, cp.param.name, t.desc)
            }
            for (member in decl.members) {
                line(member.pos)
                when (member) {
                    is LetStmt -> {
                        val prop = info.properties.getValue(member.name)
                        val t = valueType(prop.type!!, member.pos)
                        mv.visitVarInsn(ALOAD, 0)
                        coerce(expr(member.value), t, member.value.pos)
                        mv.visitFieldInsn(PUTFIELD, owner, member.name, t.desc)
                    }
                    is InitBlock -> block(member.body)
                    else -> {}
                }
            }
        }

        /** A method's body. Arguments arrive with the root method's types and are converted to this one's. */
        fun methodBody(decl: FnDecl, sig: Sig, rootParams: List<JType>) {
            val incoming = rootParams.map { declare(null, it) }
            for ((i, p) in decl.params.withIndex()) {
                val t = valueType(sig.params[i].type, decl.pos)
                load(incoming[i], rootParams[i])
                coerce(rootParams[i], t, decl.pos)
                store(declare(p.name, t), t)
            }
            if (decl.expressionBody) {
                val expr = (decl.body.statements.single() as ExprStmt).expr
                line(expr.pos)
                returnValue(expr(expr), expr)
            } else {
                statements(decl.body.statements)
                if (returnType == JType.VOID) mv.visitInsn(Opcodes.RETURN)
                else throwError("'${decl.name}' reached its end without returning a value")
            }
        }

        /**
         * Pushes arguments for parameters [names] (of types [types]): they run in the order written,
         * then go in parameter order, with [defaults] for the missing ones.
         */
        fun pushOrderedArgs(names: List<String>, positional: List<Expr>, named: List<Pair<String, Expr>>, types: List<JType>, defaults: List<Expr?>, pos: Pos) {
            val slots = arrayOfNulls<Int>(names.size)
            for ((i, a) in positional.withIndex()) {
                coerce(expr(a), types[i], a.pos)
                slots[i] = declare(null, types[i]).also { store(it, types[i]) }
            }
            for ((n, a) in named) {
                val i = names.indexOf(n)
                coerce(expr(a), types[i], a.pos)
                slots[i] = declare(null, types[i]).also { store(it, types[i]) }
            }
            for (i in names.indices) {
                val slot = slots[i]
                if (slot != null) load(slot, types[i])
                else coerce(expr(defaults[i] ?: throw compileError("Missing argument '${names[i]}'", pos)), types[i], pos)
            }
        }

        fun declare(name: String?, type: JType): Int {
            val slot = nextSlot
            nextSlot += maxOf(1, type.slots)
            if (name != null) scopes.last()[name] = LocalVar(slot, type)
            return slot
        }

        fun bind(name: String, v: JVar) {
            scopes.last()[name] = v
        }

        private fun lookupVar(name: String): JVar? {
            for (scope in scopes.reversed()) scope[name]?.let { return it }
            return null
        }

        private fun local(name: String): JVar? = lookupVar(name)

        /** Pushes a variable's value (unboxed to its type). */
        private fun loadVar(v: JVar): JType {
            when (v) {
                is LocalVar -> load(v.slot, v.type)
                is CellVar -> {
                    mv.visitVarInsn(ALOAD, v.slot)
                    mv.visitFieldInsn(GETFIELD, REF, "value", "Ljava/lang/Object;")
                    unbox(v.type)
                }
                is FieldVar -> {
                    mv.visitVarInsn(ALOAD, 0)
                    mv.visitFieldInsn(GETFIELD, v.owner, v.field, v.type.desc)
                }
                is CellFieldVar -> {
                    mv.visitVarInsn(ALOAD, 0)
                    mv.visitFieldInsn(GETFIELD, v.owner, v.field, "L$REF;")
                    mv.visitFieldInsn(GETFIELD, REF, "value", "Ljava/lang/Object;")
                    unbox(v.type)
                }
            }
            return v.type
        }

        /** Stores the value on the stack (of the variable's type) into the variable. */
        private fun storeVar(v: JVar, pos: Pos) {
            when (v) {
                is LocalVar -> store(v.slot, v.type)
                is CellVar -> {
                    coerce(v.type, JType.OBJECT, pos)
                    mv.visitVarInsn(ALOAD, v.slot)
                    mv.visitInsn(SWAP)
                    mv.visitFieldInsn(PUTFIELD, REF, "value", "Ljava/lang/Object;")
                }
                is CellFieldVar -> {
                    coerce(v.type, JType.OBJECT, pos)
                    mv.visitVarInsn(ALOAD, 0)
                    mv.visitFieldInsn(GETFIELD, v.owner, v.field, "L$REF;")
                    mv.visitInsn(SWAP)
                    mv.visitFieldInsn(PUTFIELD, REF, "value", "Ljava/lang/Object;")
                }
                is FieldVar -> throw compileError("A captured value can't be changed", pos)
            }
        }

        /** Declares a new variable holding the value on the stack. A `var` that lambdas capture goes into a cell. */
        private fun declareWithValue(name: String, type: JType, mutable: Boolean, pos: Pos) {
            if (mutable && name in cellNames) {
                coerce(type, JType.OBJECT, pos)
                newRef()
                val slot = declare(null, JType.OBJECT)
                store(slot, JType.OBJECT)
                bind(name, CellVar(slot, type))
            } else {
                store(declare(name, type), type)
            }
        }

        /** Wraps the object on the stack in a new Ref. */
        private fun newRef() {
            mv.visitTypeInsn(NEW, REF)
            mv.visitInsn(DUP_X1)
            mv.visitInsn(SWAP)
            mv.visitMethodInsn(INVOKESPECIAL, REF, "<init>", "(Ljava/lang/Object;)V", false)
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

        fun unboxPublic(type: JType) = unbox(type)

        /** Turns a result on the stack into an object (Unit for nothing). */
        fun boxResult(type: JType) = if (type == JType.VOID) pushUnit() else coerce(type, JType.OBJECT, Pos(0, 0))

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
            // Nested fns can be called before their line, and can call each other: make all their cells first
            val nested = list.filterIsInstance<FnDecl>()
            for (fn in nested) {
                mv.visitInsn(ACONST_NULL)
                newRef()
                val slot = declare(null, JType.OBJECT)
                store(slot, JType.OBJECT)
                bind(fn.name, CellVar(slot, JType.OBJECT, fn))
            }
            for (fn in nested) {
                line(fn.pos)
                closure(fn.name, fn.params.map { it.name }, functionTypeOf(fn), fn.body, fn, fn.pos)
                storeVar(lookupVar(fn.name)!!, fn.pos)
            }
            for (s in list) if (s !is FnDecl) statement(s)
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
                        declareWithValue(s.name, type, s.mutable, s.pos)
                    }
                }
                is AssignStmt -> assign(s)
                is ReturnStmt -> {
                    if (s.value == null && boxedReturn) {
                        pushUnit()
                        mv.visitInsn(ARETURN)
                    } else if (s.value == null) {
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
                is FnDecl -> {} // handled by statements()
                is TestDecl, is DataDecl, is EnumDecl, is ClassDecl -> {} // types are set up when the class loads
                else -> notYet("this statement", "a later milestone", s.pos)
            }
        }

        fun returnValue(type: JType, value: Expr) {
            if (isNothing(value)) return
            if (boxedReturn) {
                if (unitReturn) {
                    pop(type)
                    pushUnit()
                } else {
                    coerce(type, JType.OBJECT, value.pos)
                }
                mv.visitInsn(ARETURN)
                return
            }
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
                if (!isNothing(last.expr)) coerce(t, type, last.pos) else unreachableValue(t, type)
            }
        }

        /**
         * After something that never finishes (panic, return, ...): the code after it never runs, but the
         * JVM still checks that every path leaves the same kind of value, so put a placeholder there.
         */
        private fun unreachableValue(produced: JType, wanted: JType) {
            if (produced != JType.VOID) pop(produced)
            when (wanted) {
                JType.LONG -> mv.visitInsn(LCONST_0)
                JType.DOUBLE -> mv.visitInsn(DCONST_0)
                JType.BOOL, JType.CHAR -> mv.visitInsn(ICONST_0)
                JType.VOID -> {}
                else -> mv.visitInsn(ACONST_NULL)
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

        /** obj.prop = value, obj.prop += value, or a bare prop inside a method. */
        private fun assignProperty(s: AssignStmt, objType: Type, name: String, pushObj: () -> Unit) {
            val t = norm(nonNull(objType)) as SimpleType
            val owner = checker.propertyOwner(t, name) ?: throw compileError("No property '$name'", s.pos)
            val jvm = jvmName(owner)
            val propType = owner.properties.getValue(name).type!!
            val ft = valueType(propType, s.pos)
            pushObj()
            mv.visitTypeInsn(CHECKCAST, jvm)
            if (s.op.type == EQ) {
                coerce(expr(s.value), ft, s.value.pos)
            } else {
                mv.visitInsn(DUP)
                mv.visitFieldInsn(GETFIELD, jvm, name, ft.desc)
                val op = when (s.op.type) {
                    PLUS_EQ -> PLUS; MINUS_EQ -> MINUS; STAR_EQ -> STAR; SLASH_EQ -> SLASH
                    else -> PERCENT
                }
                val result = valueType(propType, s.pos)
                var left = ft
                if (result == JType.DOUBLE && ft != JType.DOUBLE) { coerce(ft, JType.DOUBLE, s.pos); left = JType.DOUBLE }
                coerce(arithmetic(op, left, expr(s.value), result, s.pos), ft, s.pos)
            }
            mv.visitFieldInsn(PUTFIELD, jvm, name, ft.desc)
        }

        private fun assign(s: AssignStmt) {
            if (s.target is Index) return assignIndex(s, s.target)
            checker.javaFields[s]?.let { f -> return javaFieldSet(s, f) }
            checker.javaSetters[s]?.let { (setter, getter) -> return javaSetterCall(s, setter, getter) }
            checker.implicitThis[s]?.let { t -> return assignProperty(s, t, (s.target as Variable).name) { loadThis(s.pos) } }
            if (s.target is Get) {
                val g = s.target
                return assignProperty(s, typeOf(g.obj), g.name) { expr(g.obj) }
            }
            val target = s.target as? Variable ?: notYet("this assignment", "a later milestone", s.pos)
            val top = checker.topRefs[s] as? LetStmt
            val local = if (top != null) null else local(target.name)
            val type = local?.type ?: top?.let { valueType(checker.letTypes.getValue(it), it.pos) }
                ?: throw compileError("Unknown variable '${target.name}'", target.pos)
            if (s.op.type == EQ) {
                coerce(expr(s.value), type, s.value.pos)
            } else {
                if (top != null) loadTop(top) else loadVariable(target.name, target.pos)
                val right = expr(s.value)
                val op = when (s.op.type) {
                    PLUS_EQ -> PLUS; MINUS_EQ -> MINUS; STAR_EQ -> STAR; SLASH_EQ -> SLASH
                    else -> PERCENT
                }
                arithmetic(op, type, right, type, s.pos)
            }
            if (local != null) storeVar(local, s.pos) else mv.visitFieldInsn(PUTSTATIC, program.owners.getValue(top!!), target.name, type.desc)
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

        private fun exprRaw(e: Expr): JType {
            checker.variantRefs[e]?.let { v -> return newRecord(v, emptyList(), e.pos) }
            checker.samConversions[e]?.let { iface -> return samValue(e, iface) }
            checker.javaFields[e]?.let { f -> return javaFieldGet(e, f) }
            checker.javaGetters[e]?.let { m -> return javaGetterCall(e, m) }
            if (e is Variable) checker.implicitThis[e]?.let { t ->
                // A bare name that means this.name
                loadThis(e.pos)
                return property(t, (e as Variable).name, e.pos)
            }
            if (e is ThisExpr) return loadThis(e.pos)
            return exprRaw2(e)
        }

        /** Pushes a new Record of [info]'s shape, with values from [push] (each pushes one boxed value). */
        private fun newRecord(info: Any, values: List<() -> Unit>, pos: Pos): JType {
            mv.visitTypeInsn(NEW, "zyn/runtime/Record")
            mv.visitInsn(DUP)
            mv.visitFieldInsn(GETSTATIC, program.owners.getValue(info), shapeField(info, pos), "Lzyn/runtime/RecordShape;")
            pushInt(values.size)
            mv.visitTypeInsn(ANEWARRAY, "java/lang/Object")
            for ((i, push) in values.withIndex()) {
                mv.visitInsn(DUP)
                pushInt(i)
                push()
                mv.visitInsn(AASTORE)
            }
            mv.visitMethodInsn(INVOKESPECIAL, "zyn/runtime/Record", "<init>", "(Lzyn/runtime/RecordShape;[Ljava/lang/Object;)V", false)
            return JType.OBJECT
        }

        /** User("Ada", age = 36), Circle(2.0): arguments run in order, then go into the record in field order. */
        private fun constructorCall(e: Call, info: Any): JType {
            val sig = checker.callSigs.getValue(e)
            val params = recordParams.getValue(info)
            val slots = arrayOfNulls<Int>(sig.params.size)
            for ((i, a) in e.args.withIndex()) {
                coerce(expr(a), JType.OBJECT, a.pos)
                slots[i] = declare(null, JType.OBJECT).also { store(it, JType.OBJECT) }
            }
            for ((n, a) in e.named) {
                val i = sig.params.indexOfFirst { it.name == n }
                coerce(expr(a), JType.OBJECT, a.pos)
                slots[i] = declare(null, JType.OBJECT).also { store(it, JType.OBJECT) }
            }
            return newRecord(info, sig.params.indices.map { i ->
                { slots[i]?.let { load(it, JType.OBJECT) } ?: coerce(expr(params[i].default!!), JType.OBJECT, e.pos) }
            }, e.pos)
        }

        /** user.copy(age = 37): values not given are taken from the original. */
        private fun copyCall(e: Call, receiver: Expr, info: DataInfo): JType {
            val names = info.fields.map { it.first }
            val original = declare(null, JType.OBJECT)
            expr(receiver)
            store(original, JType.OBJECT)
            val slots = arrayOfNulls<Int>(names.size)
            for ((i, a) in e.args.withIndex()) {
                coerce(expr(a), JType.OBJECT, a.pos)
                slots[i] = declare(null, JType.OBJECT).also { store(it, JType.OBJECT) }
            }
            for ((n, a) in e.named) {
                coerce(expr(a), JType.OBJECT, a.pos)
                slots[names.indexOf(n)] = declare(null, JType.OBJECT).also { store(it, JType.OBJECT) }
            }
            return newRecord(info, names.indices.map { i ->
                {
                    val slot = slots[i]
                    if (slot != null) {
                        load(slot, JType.OBJECT)
                    } else {
                        load(original, JType.OBJECT)
                        recordField(i)
                    }
                }
            }, e.pos)
        }

        /** Replaces the Record on the stack with its field number [i] (as an object). */
        /** try value: an Err is returned from the fn right away; an Ok gives its value. */
        private fun tryValue(e: TryExpr): JType {
            val err = checker.enumInfo((norm(typeOf(e.value)) as SimpleType).name)!!.variants.first { it.name == "Err" }
            val ok = Label()
            coerce(expr(e.value), JType.OBJECT, e.pos)
            mv.visitInsn(DUP)
            mv.visitFieldInsn(GETSTATIC, program.owners.getValue(err), shapeField(err, e.pos), "Lzyn/runtime/RecordShape;")
            mv.visitMethodInsn(INVOKESTATIC, RT, "hasShape", "(Ljava/lang/Object;Lzyn/runtime/RecordShape;)Z", false)
            mv.visitJumpInsn(IFEQ, ok)
            mv.visitInsn(ARETURN) // functions returning a Result return objects
            mv.visitLabel(ok)
            recordField(0)
            return JType.OBJECT
        }

        private fun recordField(i: Int) {
            mv.visitTypeInsn(CHECKCAST, "zyn/runtime/Record")
            mv.visitFieldInsn(GETFIELD, "zyn/runtime/Record", "values", "[Ljava/lang/Object;")
            pushInt(i)
            mv.visitInsn(AALOAD)
        }

        // ---- match ----

        private fun matchExpr(e: MatchExpr): JType {
            val result = returnType(typeOf(e), e.pos)
            val end = Label()
            scoped {
                val subject = e.subject
                var subjectSlot = -1
                var subjectType = JType.OBJECT
                if (subject != null) {
                    subjectType = valueType(typeOf(subject), subject.pos)
                    expr(subject)
                    subjectSlot = declare(null, subjectType)
                    store(subjectSlot, subjectType)
                }
                for (arm in e.arms) {
                    val next = Label()
                    scoped {
                        when {
                            subject != null -> pattern(arm.pattern!!, subjectSlot, subjectType, next)
                            arm.condition != null -> condition(arm.condition, next)
                            else -> {} // `_` in a match without a subject
                        }
                        arm.guard?.let { condition(it, next) }
                        blockValue(arm.body, result)
                        mv.visitJumpInsn(GOTO, end)
                    }
                    mv.visitLabel(next)
                }
                // The type checker makes sure some branch matches; this is just in case
                throwError("No branch of 'match' matched")
            }
            mv.visitLabel(end)
            return result
        }

        /** Tests the value in [slot] against [p], binding names; jumps to [fail] if it doesn't match. */
        private fun pattern(p: Pattern, slot: Int, type: JType, fail: Label) {
            fun loadBoxed() {
                load(slot, type)
                coerce(type, JType.OBJECT, p.pos)
            }
            fun pushConstant(v: Any) {
                when (v) {
                    is Long -> { pushLong(v); box(JType.LONG) }
                    is Double -> { mv.visitLdcInsn(v); box(JType.DOUBLE) }
                    is Boolean -> { mv.visitInsn(if (v) ICONST_1 else ICONST_0); box(JType.BOOL) }
                    is Char -> { pushInt(v.code); box(JType.CHAR) }
                    else -> mv.visitLdcInsn(v) // String
                }
            }
            fun shapeTest(info: Any) {
                loadBoxed()
                mv.visitFieldInsn(GETSTATIC, program.owners.getValue(info), shapeField(info, p.pos), "Lzyn/runtime/RecordShape;")
                mv.visitMethodInsn(INVOKESTATIC, RT, "hasShape", "(Ljava/lang/Object;Lzyn/runtime/RecordShape;)Z", false)
                mv.visitJumpInsn(IFEQ, fail)
            }
            when (p) {
                is WildcardPattern -> {}
                is LiteralPattern -> {
                    loadBoxed()
                    if (p.value == ZynNull) {
                        mv.visitJumpInsn(IFNONNULL, fail)
                    } else {
                        pushConstant(p.value)
                        mv.visitMethodInsn(INVOKESTATIC, RT, "eq", "(Ljava/lang/Object;Ljava/lang/Object;)Z", false)
                        mv.visitJumpInsn(IFEQ, fail)
                    }
                }
                is RangePattern -> {
                    loadBoxed()
                    pushConstant(p.start)
                    pushConstant(p.end)
                    mv.visitInsn(if (p.inclusive) ICONST_1 else ICONST_0)
                    mv.visitMethodInsn(INVOKESTATIC, RT, "inRange", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Z)Z", false)
                    mv.visitJumpInsn(IFEQ, fail)
                }
                is NamePattern -> {
                    if (!p.name[0].isUpperCase()) {
                        // Binds the value; after a `null` branch its type may be the non-null one
                        val t = valueType(checker.patternTypes.getValue(p), p.pos)
                        load(slot, type)
                        coerce(type, t, p.pos)
                        store(declare(p.name, t), t)
                    } else when (val target = checker.patternTargets[p]) {
                        is VariantInfo, is DataInfo -> shapeTest(target)
                        else -> { // a constant like PI
                            loadBoxed()
                            coerce(loadVariable(p.name, p.pos), JType.OBJECT, p.pos)
                            mv.visitMethodInsn(INVOKESTATIC, RT, "eq", "(Ljava/lang/Object;Ljava/lang/Object;)Z", false)
                            mv.visitJumpInsn(IFEQ, fail)
                        }
                    }
                }
                is ConstructorPattern -> {
                    val target = checker.patternTargets.getValue(p)
                    if (target is java.lang.reflect.Field) {
                        // A Java enum's constant: the same object
                        loadBoxed()
                        mv.visitFieldInsn(GETSTATIC, internalName(target.declaringClass), target.name, org.objectweb.asm.Type.getDescriptor(target.type))
                        mv.visitJumpInsn(IF_ACMPNE, fail)
                        return
                    }
                    shapeTest(target)
                    val args = p.args ?: return
                    for ((i, sub) in args.withIndex()) {
                        if (sub is WildcardPattern) continue
                        loadBoxed()
                        recordField(i)
                        val fieldSlot = declare(null, JType.OBJECT)
                        store(fieldSlot, JType.OBJECT)
                        pattern(sub, fieldSlot, JType.OBJECT, fail)
                    }
                }
            }
        }

        /** `value is T` */
        private fun isCheck(e: IsExpr): JType {
            coerce(expr(e.value), JType.OBJECT, e.pos)
            when (val target = checker.patternTargets.getValue(e.target)) {
                is VariantInfo -> {
                    mv.visitFieldInsn(GETSTATIC, program.owners.getValue(target), shapeField(target, e.pos), "Lzyn/runtime/RecordShape;")
                    mv.visitMethodInsn(INVOKESTATIC, RT, "hasShape", "(Ljava/lang/Object;Lzyn/runtime/RecordShape;)Z", false)
                }
                else -> {
                    val t = target as Type
                    val classInfo = checker.classInfo((norm(nonNull(t)) as SimpleType).name)
                    if (classInfo != null) {
                        mv.visitTypeInsn(INSTANCEOF, jvmName(classInfo))
                        return JType.BOOL
                    }
                    if (JavaInterop.isJava(nonNull(t))) {
                        mv.visitTypeInsn(INSTANCEOF, (norm(nonNull(t)) as SimpleType).name.replace('.', '/'))
                        return JType.BOOL
                    }
                    mv.visitLdcInsn((norm(nonNull(t)) as SimpleType).name)
                    mv.visitInsn(if (isNullable(t)) ICONST_1 else ICONST_0)
                    mv.visitMethodInsn(INVOKESTATIC, RT, "isType", "(Ljava/lang/Object;Ljava/lang/String;Z)Z", false)
                }
            }
            return JType.BOOL
        }

        private fun exprRaw2(e: Expr): JType = when (e) {
            is IntLit -> { pushLong(e.value); JType.LONG }
            is FloatLit -> { mv.visitLdcInsn(e.value); JType.DOUBLE }
            is BoolLit -> { mv.visitInsn(if (e.value) ICONST_1 else ICONST_0); JType.BOOL }
            is CharLit -> { pushInt(e.value.code); JType.CHAR }
            is StringLit -> { mv.visitLdcInsn(e.value); JType.STRING }
            is Variable -> checker.topRefs[e]?.let { loadTop(it) } ?: loadVariable(e.name, e.pos)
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
            is Lambda -> {
                val type = norm(typeOf(e)) as FnType
                val names = e.params?.map { it.name } ?: if (type.params.size == 1) listOf("it") else emptyList()
                closure("<lambda>", names, type, e.body, null, e.pos)
            }
            is MatchExpr -> matchExpr(e)
            is IsExpr -> isCheck(e)
            is TryExpr -> tryValue(e)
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
            checker.topRefs[e]?.let { return loadTop(it) } // geometry.origin
            // Color.entries
            if (e.name == "entries" && e.obj is Variable) {
                checker.enumInfo((e.obj as Variable).name)?.let { info ->
                    val units = info.variants.filter { it.fields == null }
                    pushInt(units.size)
                    mv.visitTypeInsn(ANEWARRAY, "java/lang/Object")
                    for ((i, v) in units.withIndex()) {
                        mv.visitInsn(DUP)
                        pushInt(i)
                        newRecord(v, emptyList(), e.pos)
                        mv.visitInsn(AASTORE)
                    }
                    mv.visitMethodInsn(INVOKESTATIC, RT, "list", "([Ljava/lang/Object;)Ljava/util/List;", false)
                    return JType.OBJECT
                }
            }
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
            checker.dataInfo(t.name)?.let { info ->
                recordField(info.fields.indexOfFirst { it.first == name })
                return JType.OBJECT
            }
            checker.propertyOwner(t, name)?.let { owner ->
                val ft = valueType(owner.properties.getValue(name).type!!, pos)
                mv.visitTypeInsn(CHECKCAST, jvmName(owner))
                mv.visitFieldInsn(GETFIELD, jvmName(owner), name, ft.desc)
                return ft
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

        /** A top-level let/var (a static field) or fn (a function value), from this file or another. */
        private fun loadTop(decl: Any): JType = when (decl) {
            is LetStmt -> {
                val t = valueType(checker.letTypes.getValue(decl), decl.pos)
                mv.visitFieldInsn(GETSTATIC, program.owners.getValue(decl), decl.name, t.desc)
                t
            }
            else -> {
                val refClass = fnRefClass(decl as FnDecl)
                mv.visitTypeInsn(NEW, refClass)
                mv.visitInsn(DUP)
                mv.visitMethodInsn(INVOKESPECIAL, refClass, "<init>", "()V", false)
                JType.OBJECT
            }
        }

        private fun loadVariable(name: String, pos: Pos): JType {
            lookupVar(name)?.let { return loadVar(it) }
            globals[name]?.let { type -> mv.visitFieldInsn(GETSTATIC, className, name, type.desc); return type }
            functions[name]?.let { fn ->
                // A fn used as a value: an object of a small class that calls it
                val refClass = fnRefClass(fn)
                mv.visitTypeInsn(NEW, refClass)
                mv.visitInsn(DUP)
                mv.visitMethodInsn(INVOKESPECIAL, refClass, "<init>", "()V", false)
                return JType.OBJECT
            }
            if (name == "PI") {
                mv.visitLdcInsn(Math.PI)
                return JType.DOUBLE
            }
            notYet("'$name' here", "a later milestone", pos)
        }

        // ---- Lambdas and closures ----

        /**
         * Makes a function value: a new class extending Fn whose call method runs [body], with the
         * outer variables it uses passed to its constructor and kept in fields.
         */
        fun closure(fnName: String, paramNames: List<String>, type: FnType, body: Block, decl: FnDecl?, pos: Pos): JType {
            val used = FreeVars.usedNames(body.statements) + (decl?.params?.mapNotNull { it.default }?.flatMap { FreeVars.usedNames(it) } ?: emptyList()) - paramNames.toSet()
            // `this` is captured too when there is one, as "this" (not a Zyn name, so it can't clash)
            val captures = (used.mapNotNull { n -> lookupVar(n)?.let { n to it } } +
                listOfNotNull(thisVar?.let { "this" to it })).sortedBy { it.first }
            val lambdaClass = "$className\$Lambda${++lambdaCount}"
            val ctorDesc = captures.joinToString("", "(", ")V") { (_, v) -> fieldDesc(v) }

            // Make the object: new LambdaN(captures...)
            mv.visitTypeInsn(NEW, lambdaClass)
            mv.visitInsn(DUP)
            for ((_, v) in captures) pushCapture(v)
            mv.visitMethodInsn(INVOKESPECIAL, lambdaClass, "<init>", ctorDesc, false)

            // Write the class
            val lw = newClassWriter()
            lw.visit(V17, ACC_FINAL or ACC_SUPER, lambdaClass, null, FN, null)
            lw.visitSource(file, null)
            for ((n, v) in captures) lw.visitField(ACC_FINAL, "c_$n", fieldDesc(v), null, null).visitEnd()
            val ctor = lw.visitMethod(0, "<init>", ctorDesc, null, null)
            ctor.visitCode()
            ctor.visitVarInsn(ALOAD, 0)
            ctor.visitLdcInsn(if (decl != null) fnName else "<lambda>")
            ctor.visitMethodInsn(INVOKESPECIAL, FN, "<init>", "(Ljava/lang/String;)V", false)
            var slot = 1
            for ((n, v) in captures) {
                ctor.visitVarInsn(ALOAD, 0)
                val t = if (v is CellVar || v is CellFieldVar) JType.OBJECT else v.type
                ctor.visitVarInsn(when (t) { JType.LONG -> LLOAD; JType.DOUBLE -> DLOAD; JType.BOOL, JType.CHAR -> ILOAD; else -> ALOAD }, slot)
                ctor.visitFieldInsn(PUTFIELD, lambdaClass, "c_$n", fieldDesc(v))
                slot += maxOf(1, t.slots)
            }
            ctor.visitInsn(Opcodes.RETURN)
            ctor.visitMaxs(0, 0)
            ctor.visitEnd()

            val arity = type.params.size
            val (method, desc) = callMethod(arity)
            val cm = lw.visitMethod(ACC_PUBLIC, method, desc, null, null)
            cm.visitCode()
            val isUnit = norm(type.ret) == Types.UNIT || norm(type.ret) == Types.NOTHING
            val gen = MethodGen(
                cm, JType.OBJECT, fnName, topLevel = false,
                cellNames = FreeVars.capturedInside(body.statements),
                firstSlot = if (arity <= 3) 1 + arity else 2,
                owner = lambdaClass, boxedReturn = true, unitReturn = isUnit,
            )
            for ((n, v) in captures) {
                val captured = if (v is CellVar || v is CellFieldVar) CellFieldVar(lambdaClass, "c_$n", v.type, v.nested) else FieldVar(lambdaClass, "c_$n", v.type)
                if (n == "this") {
                    gen.thisVar = captured
                    gen.thisType = thisType
                } else {
                    gen.bind(n, captured)
                }
            }
            gen.loadParams(paramNames, type, arity)
            gen.lambdaBody(body, type, decl)
            cm.visitMaxs(0, 0)
            cm.visitEnd()
            lw.visitEnd()
            extraClasses[lambdaClass] = lw.toByteArray()
            return JType.OBJECT
        }

        private fun fieldDesc(v: JVar) = if (v is CellVar || v is CellFieldVar) "L$REF;" else v.type.desc

        /** Pushes what a lambda keeps for an outer variable: its value, or its cell. */
        private fun pushCapture(v: JVar) {
            when (v) {
                is LocalVar -> load(v.slot, v.type)
                is CellVar -> mv.visitVarInsn(ALOAD, v.slot)
                is FieldVar -> { mv.visitVarInsn(ALOAD, 0); mv.visitFieldInsn(GETFIELD, v.owner, v.field, v.type.desc) }
                is CellFieldVar -> { mv.visitVarInsn(ALOAD, 0); mv.visitFieldInsn(GETFIELD, v.owner, v.field, "L$REF;") }
            }
        }

        /** In a lambda's call method: unboxes the arguments into typed locals. */
        fun loadParams(names: List<String>, type: FnType, arity: Int) {
            for ((i, n) in names.withIndex()) {
                val t = valueType(type.params[i], Pos(0, 0))
                if (arity <= 3) {
                    mv.visitVarInsn(ALOAD, 1 + i)
                } else {
                    mv.visitVarInsn(ALOAD, 1)
                    pushInt(i)
                    mv.visitInsn(AALOAD)
                }
                unbox(t)
                store(declare(n, t), t)
            }
        }

        /** In a lambda's call method: runs the body and returns its value as an object. */
        fun lambdaBody(body: Block, type: FnType, decl: FnDecl?) {
            val isUnit = norm(type.ret) == Types.UNIT || norm(type.ret) == Types.NOTHING
            if (decl != null && !decl.expressionBody) {
                // A nested fn with a block body: it returns with `return`
                statements(body.statements)
                if (isUnit) {
                    pushUnit()
                    mv.visitInsn(ARETURN)
                } else {
                    throwError("'${decl.name}' reached its end without returning a value")
                }
                return
            }
            if (isUnit) {
                statements(body.statements)
                pushUnit()
            } else {
                blockValue(body, valueType(type.ret, body.pos))
                coerce(valueType(type.ret, body.pos), JType.OBJECT, body.pos)
            }
            mv.visitInsn(ARETURN)
        }

        /** Calls the function value on the stack (an Fn) with [args], and converts the result to [ret]. */
        private fun callValue(args: List<Expr>, paramTypes: List<Type>?, ret: Type, pos: Pos): JType {
            mv.visitTypeInsn(CHECKCAST, FN)
            val (method, desc) = callMethod(args.size)
            if (args.size <= 3) {
                for (a in args) coerce(expr(a), JType.OBJECT, a.pos)
            } else {
                objectArray(args)
            }
            mv.visitMethodInsn(INVOKEVIRTUAL, FN, method, desc, false)
            val r = returnType(ret, pos)
            if (r == JType.VOID) mv.visitInsn(POP) else unbox(r)
            return r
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
            checker.javaCalls[e]?.let { jc -> return javaCall(e, jc) }
            checker.constructorTargets[e]?.let { target ->
                if (target is ClassInfo) return newObject(e, target)
                return constructorCall(e, target)
            }
            checker.methodTargets[e]?.let { m -> return methodCall(e, m) }
            checker.callSigs[e]?.let { sig ->
                val decl = sigToDecl[sig]
                if (decl != null && decl.receiver != null) return extensionCall(e, decl, sig)
                // A top-level fn, maybe from another file: distance(a, b), geometry.distance(a, b)
                if (decl != null && checker.topFile.containsKey(decl)) return topCall(e, decl)
            }
            val callee0 = e.callee
            if (callee0 is Get && callee0.name == "copy") {
                val t = norm(nonNull(typeOf(callee0.obj)))
                if (t is SimpleType) checker.dataInfo(t.name)?.let { return copyCall(e, callee0.obj, it) }
            }
            val usedSig = checker.callSigs[e]
            val isPrint = e.callee is Variable && (e.callee as Variable).name.let { it == "print" || it == "println" } &&
                lookupVar((e.callee as Variable).name) == null && (e.callee as Variable).name !in functions
            if (usedSig != null && usedSig in checker.builtinSigSet && !isPrint) return builtinCall(e, usedSig)
            // A property that holds a function: config.handler(x), or handler(x) in a method
            checker.functionProperties[e]?.let { fn ->
                val g = e.callee
                val t = if (g is Get) {
                    if (g.safe) notYet("calling a function in a property with ?.", "C5", e.pos)
                    expr(g.obj)
                    property(nonNull(typeOf(g.obj)), g.name, e.pos)
                } else {
                    loadThis(e.pos)
                    property(checker.implicitThis[e]!!, (g as Variable).name, e.pos)
                }
                coerce(t, JType.OBJECT, e.pos)
                return callValue(e.args, fn.params, fn.ret, e.pos)
            }
            val callee = e.callee as? Variable
            if (callee == null) {
                // Calling any expression that gives a function: makeAdder(1)(2), { it * 2 }(5)
                if (e.callee is Get) notYet("calling methods", "C5", e.pos)
                val fnType = norm(typeOf(e.callee)) as FnType
                expr(e.callee)
                return callValue(e.args, fnType.params, fnType.ret, e.pos)
            }
            val name = callee.name
            val v = lookupVar(name)
            if (v != null && v.nested != null) return nestedCall(e, v)
            if (v != null || checker.topRefs[callee] is LetStmt) {
                val fnType = norm(typeOf(callee)) as FnType
                expr(callee)
                return callValue(e.args, fnType.params, fnType.ret, e.pos)
            }

            val fn = functions[name]
            if (fn == null) {
                if (name == "println" || name == "print") return printCall(e, name)
                notYet("the built-in function '$name'", "C2", e.pos)
            }
            return topCall(e, fn)
        }

        /** A call to a top-level fn: arguments run in the order written, then go to their parameters. */
        private fun topCall(e: Call, fn: FnDecl): JType {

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
            mv.visitMethodInsn(INVOKESTATIC, program.owners.getValue(fn), program.methodNames.getValue(fn), descriptor(paramTypes, ret), false)
            return ret
        }

        /** A call to a built-in: list.take(2), take(list, 2), sqrt(x), "a".uppercase(), xs?.size() ... */
        private fun builtinCall(e: Call, sig: Sig): JType {
            val implicit = checker.implicitThis[e] != null
            val receiverExpr: Expr? = when {
                sig.receiver == null -> null
                implicit -> ThisExpr(e.pos)
                e.callee is Get -> (e.callee as Get).obj
                else -> e.args[0]
            }
            val args = if (sig.receiver != null && e.callee !is Get && !implicit) e.args.drop(1) else e.args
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
                } else if (receiverExpr is ThisExpr) {
                    coerce(loadThis(e.pos), receiverType!!, e.pos)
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

        // ---- Java ----

        /** A Zyn value of type [produced] on the stack → what Java wants for a parameter of class [pc]. */
        private fun toJava(produced: JType, pc: Class<*>, pos: Pos) {
            when (pc) {
                Long::class.javaPrimitiveType -> coerce(produced, JType.LONG, pos)
                Int::class.javaPrimitiveType -> { coerce(produced, JType.LONG, pos); mv.visitMethodInsn(INVOKESTATIC, RT, "javaInt", "(J)I", false) }
                Short::class.javaPrimitiveType -> { coerce(produced, JType.LONG, pos); mv.visitMethodInsn(INVOKESTATIC, RT, "javaShort", "(J)S", false) }
                Byte::class.javaPrimitiveType -> { coerce(produced, JType.LONG, pos); mv.visitMethodInsn(INVOKESTATIC, RT, "javaByte", "(J)B", false) }
                Double::class.javaPrimitiveType -> coerce(produced, JType.DOUBLE, pos)
                Float::class.javaPrimitiveType -> { coerce(produced, JType.DOUBLE, pos); mv.visitInsn(D2F) }
                Boolean::class.javaPrimitiveType -> coerce(produced, JType.BOOL, pos)
                Char::class.javaPrimitiveType -> coerce(produced, JType.CHAR, pos)
                else -> {
                    coerce(produced, JType.OBJECT, pos)
                    val needsConverting = pc.isArray || pc.name in setOf("java.lang.Integer", "java.lang.Short", "java.lang.Byte", "java.lang.Float")
                    if (needsConverting) {
                        mv.visitLdcInsn(org.objectweb.asm.Type.getType(pc))
                        mv.visitMethodInsn(INVOKESTATIC, RT, "toJava", "(Ljava/lang/Object;Ljava/lang/Class;)Ljava/lang/Object;", false)
                    }
                    if (pc != Any::class.java) mv.visitTypeInsn(CHECKCAST, org.objectweb.asm.Type.getInternalName(pc))
                }
            }
        }

        /** A Java value of class [jc] on the stack → a Zyn value. Returns its JType. [nullable]: Zyn's type allows null. */
        private fun fromJava(jc: Class<*>, nullable: Boolean, what: String): JType = when (jc) {
            Void.TYPE -> JType.VOID
            Long::class.javaPrimitiveType -> JType.LONG
            Int::class.javaPrimitiveType, Short::class.javaPrimitiveType, Byte::class.javaPrimitiveType -> { mv.visitInsn(I2L); JType.LONG }
            Double::class.javaPrimitiveType -> JType.DOUBLE
            Float::class.javaPrimitiveType -> { mv.visitInsn(F2D); JType.DOUBLE }
            Boolean::class.javaPrimitiveType -> JType.BOOL
            Char::class.javaPrimitiveType -> JType.CHAR
            else -> {
                mv.visitMethodInsn(INVOKESTATIC, RT, "fromJava", "(Ljava/lang/Object;)Ljava/lang/Object;", false)
                if (!nullable) {
                    mv.visitLdcInsn(what)
                    mv.visitMethodInsn(INVOKESTATIC, RT, "notNull", "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;", false)
                }
                JType.OBJECT
            }
        }

        /** Loads an argument a Java caller passed (in [slot], of class [pc]) as the Zyn type [want]. */
        fun loadJavaArg(pc: Class<*>, slot: Int, want: JType, pos: Pos) {
            val op = when (pc) {
                Long::class.javaPrimitiveType -> LLOAD
                Double::class.javaPrimitiveType -> DLOAD
                Float::class.javaPrimitiveType -> FLOAD
                Int::class.javaPrimitiveType, Short::class.javaPrimitiveType, Byte::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType, Char::class.javaPrimitiveType -> ILOAD
                else -> ALOAD
            }
            mv.visitVarInsn(op, slot)
            coerce(fromJava(pc, nullable = true, what = ""), want, pos)
        }

        /** Returns a Zyn result of type [produced] to a Java caller wanting [rc]. */
        fun returnToJava(produced: JType, rc: Class<*>, pos: Pos) {
            if (rc == Void.TYPE) {
                if (produced != JType.VOID) pop(produced)
                mv.visitInsn(Opcodes.RETURN)
                return
            }
            toJava(produced, rc, pos)
            mv.visitInsn(org.objectweb.asm.Type.getType(rc).getOpcode(IRETURN))
        }

        /** Pushes the arguments of a call to Java's [target], converted; varargs go into an array. */
        fun javaArgs(target: java.lang.reflect.Executable, args: List<Expr>) {
            val pcs = target.parameterTypes
            val fixed = if (target.isVarArgs) pcs.size - 1 else pcs.size
            for (i in 0 until fixed) toJava(expr(args[i]), pcs[i], args[i].pos)
            if (!target.isVarArgs) return
            val component = pcs.last().componentType
            val rest = args.drop(fixed)
            pushInt(rest.size)
            if (component.isPrimitive) mv.visitIntInsn(NEWARRAY, primitiveArrayCode(component)) else mv.visitTypeInsn(ANEWARRAY, org.objectweb.asm.Type.getInternalName(component))
            for ((i, a) in rest.withIndex()) {
                mv.visitInsn(DUP)
                pushInt(i)
                toJava(expr(a), component, a.pos)
                mv.visitInsn(org.objectweb.asm.Type.getType(component).getOpcode(IASTORE))
            }
        }

        private fun primitiveArrayCode(c: Class<*>) = when (c) {
            Int::class.javaPrimitiveType -> T_INT; Long::class.javaPrimitiveType -> T_LONG; Double::class.javaPrimitiveType -> T_DOUBLE
            Float::class.javaPrimitiveType -> T_FLOAT; Short::class.javaPrimitiveType -> T_SHORT; Byte::class.javaPrimitiveType -> T_BYTE
            Char::class.javaPrimitiveType -> T_CHAR; else -> T_BOOLEAN
        }

        /** The JVM class a receiver is called through: its Java class, or its Zyn class. */
        private fun receiverOwner(t: Type, fallback: Class<*>): Pair<String, Boolean> {
            val n = norm(nonNull(t)) as? SimpleType
            if (n != null && JavaInterop.isJava(n)) {
                val c = javaClassFor(n.name) ?: fallback
                return internalName(c) to c.isInterface
            }
            if (n != null) checker.classInfo(n.name)?.let { return jvmName(it) to it.isInterface }
            return internalName(fallback) to fallback.isInterface
        }

        private fun javaClassFor(name: String): Class<*>? = checker.javaClass(name)

        /** A call to Java: a constructor, a static method, a method of an object, or super.method(). */
        private fun javaCall(e: Call, jc: JavaCall): JType {
            val target = jc.target
            val callee = e.callee
            val what = when (target) {
                is java.lang.reflect.Method -> "Java's ${JavaInterop.shortName(target.declaringClass.name)}.${target.name}()"
                else -> "Java"
            }
            when (jc.kind) {
                JavaCallKind.CONSTRUCTOR -> {
                    val owner = internalName(jc.owner)
                    mv.visitTypeInsn(NEW, owner)
                    mv.visitInsn(DUP)
                    javaArgs(target, e.args)
                    mv.visitMethodInsn(INVOKESPECIAL, owner, "<init>", org.objectweb.asm.Type.getConstructorDescriptor(target as java.lang.reflect.Constructor<*>), false)
                    return JType.OBJECT
                }
                JavaCallKind.STATIC -> {
                    val m = target as java.lang.reflect.Method
                    javaArgs(m, e.args)
                    mv.visitMethodInsn(INVOKESTATIC, internalName(m.declaringClass), m.name, org.objectweb.asm.Type.getMethodDescriptor(m), m.declaringClass.isInterface)
                    return fromJava(m.returnType, isNullable(typeOf(e)), what)
                }
                JavaCallKind.SUPER -> {
                    val m = target as java.lang.reflect.Method
                    loadThis(e.pos)
                    javaArgs(m, e.args)
                    mv.visitMethodInsn(INVOKESPECIAL, internalName(jc.owner), m.name, org.objectweb.asm.Type.getMethodDescriptor(m), jc.owner.isInterface)
                    return fromJava(m.returnType, isNullable(typeOf(e)), what)
                }
                JavaCallKind.INSTANCE -> {
                    val m = target as java.lang.reflect.Method
                    val implicit = checker.implicitThis[e]
                    val receiverType: Type = implicit ?: typeOf((callee as Get).obj)
                    val (owner, isInterface) = receiverOwner(receiverType, m.declaringClass)
                    val safe = callee is Get && callee.safe
                    val isNull = Label()
                    val end = Label()
                    if (implicit != null) loadThis(e.pos) else coerce(expr((callee as Get).obj), JType.OBJECT, e.pos)
                    if (safe) {
                        mv.visitInsn(DUP)
                        mv.visitJumpInsn(IFNULL, isNull)
                    }
                    mv.visitTypeInsn(CHECKCAST, owner)
                    javaArgs(m, e.args)
                    mv.visitMethodInsn(if (isInterface) INVOKEINTERFACE else INVOKEVIRTUAL, owner, m.name, org.objectweb.asm.Type.getMethodDescriptor(m), isInterface)
                    val result = fromJava(m.returnType, safe || isNullable(typeOf(e)), what)
                    if (!safe) return result
                    if (result == JType.VOID) pushUnit() else coerce(result, JType.OBJECT, e.pos)
                    mv.visitJumpInsn(GOTO, end)
                    mv.visitLabel(isNull)
                    mv.visitLabel(end)
                    return JType.OBJECT
                }
            }
        }

        /** Integer.MAX_VALUE, point.x (a Java field), or a field of `this` from a Java superclass. */
        private fun javaFieldGet(e: Expr, f: java.lang.reflect.Field): JType {
            val static = java.lang.reflect.Modifier.isStatic(f.modifiers)
            val desc = org.objectweb.asm.Type.getDescriptor(f.type)
            val what = "Java's ${JavaInterop.shortName(f.declaringClass.name)}.${f.name}"
            if (static) {
                mv.visitFieldInsn(GETSTATIC, internalName(f.declaringClass), f.name, desc)
                return fromJava(f.type, isNullable(typeOf(e)), what)
            }
            val safe = e is Get && e.safe
            val isNull = Label()
            val end = Label()
            val receiverType: Type = if (e is Get) typeOf(e.obj) else checker.implicitThis[e]!!
            val (owner, _) = receiverOwner(receiverType, f.declaringClass)
            if (e is Get) coerce(expr(e.obj), JType.OBJECT, e.pos) else loadThis(e.pos)
            if (safe) {
                mv.visitInsn(DUP)
                mv.visitJumpInsn(IFNULL, isNull)
            }
            mv.visitTypeInsn(CHECKCAST, owner)
            mv.visitFieldInsn(GETFIELD, owner, f.name, desc)
            val result = fromJava(f.type, safe || isNullable(typeOf(e)), what)
            if (!safe) return result
            coerce(result, JType.OBJECT, e.pos)
            mv.visitJumpInsn(GOTO, end)
            mv.visitLabel(isNull)
            mv.visitLabel(end)
            return JType.OBJECT
        }

        /** event.player: Java's getPlayer(), read like a property (also `player` inside a subclass). */
        private fun javaGetterCall(e: Expr, m: java.lang.reflect.Method): JType {
            val safe = e is Get && e.safe
            val isNull = Label()
            val end = Label()
            val receiverType: Type = if (e is Get) typeOf(e.obj) else checker.implicitThis[e]!!
            val (owner, isInterface) = receiverOwner(receiverType, m.declaringClass)
            if (e is Get) coerce(expr(e.obj), JType.OBJECT, e.pos) else loadThis(e.pos)
            if (safe) {
                mv.visitInsn(DUP)
                mv.visitJumpInsn(IFNULL, isNull)
            }
            mv.visitTypeInsn(CHECKCAST, owner)
            mv.visitMethodInsn(if (isInterface) INVOKEINTERFACE else INVOKEVIRTUAL, owner, m.name, org.objectweb.asm.Type.getMethodDescriptor(m), isInterface)
            val result = fromJava(m.returnType, safe || isNullable(typeOf(e)), "Java's ${JavaInterop.shortName(m.declaringClass.name)}.${m.name}()")
            if (!safe) return result
            coerce(result, JType.OBJECT, e.pos)
            mv.visitJumpInsn(GOTO, end)
            mv.visitLabel(isNull)
            mv.visitLabel(end)
            return JType.OBJECT
        }

        /** date.time = 0 → setTime(0); date.time += 1 → setTime(getTime() + 1). */
        private fun javaSetterCall(s: AssignStmt, setter: java.lang.reflect.Method, getter: java.lang.reflect.Method?) {
            val target = s.target
            val receiverType: Type = if (target is Get) typeOf(target.obj) else checker.implicitThis[s]!!
            val (owner, isInterface) = receiverOwner(receiverType, setter.declaringClass)
            val invoke = if (isInterface) INVOKEINTERFACE else INVOKEVIRTUAL
            if (target is Get) coerce(expr(target.obj), JType.OBJECT, s.pos) else loadThis(s.pos)
            mv.visitTypeInsn(CHECKCAST, owner)
            val pc = setter.parameterTypes[0]
            if (s.op.type == EQ || getter == null) {
                toJava(expr(s.value), pc, s.value.pos)
            } else {
                val (getterOwner, getterInterface) = receiverOwner(receiverType, getter.declaringClass)
                mv.visitInsn(DUP)
                if (getterOwner != owner) mv.visitTypeInsn(CHECKCAST, getterOwner)
                mv.visitMethodInsn(if (getterInterface) INVOKEINTERFACE else INVOKEVIRTUAL, getterOwner, getter.name, org.objectweb.asm.Type.getMethodDescriptor(getter), getterInterface)
                val zt = valueType(JavaInterop.classType(getter.returnType), s.pos)
                coerce(fromJava(getter.returnType, false, "Java's ${JavaInterop.shortName(getter.declaringClass.name)}.${getter.name}()"), zt, s.pos)
                val op = when (s.op.type) {
                    PLUS_EQ -> PLUS; MINUS_EQ -> MINUS; STAR_EQ -> STAR; SLASH_EQ -> SLASH
                    else -> PERCENT
                }
                toJava(arithmetic(op, zt, expr(s.value), zt, s.pos), pc, s.pos)
            }
            mv.visitMethodInsn(invoke, owner, setter.name, org.objectweb.asm.Type.getMethodDescriptor(setter), isInterface)
            when (setter.returnType) {
                Void.TYPE -> {}
                Long::class.javaPrimitiveType, Double::class.javaPrimitiveType -> mv.visitInsn(POP2)
                else -> mv.visitInsn(POP)
            }
        }

        /** point.x = 3, point.x += 1 for Java fields. */
        private fun javaFieldSet(s: AssignStmt, f: java.lang.reflect.Field) {
            val static = java.lang.reflect.Modifier.isStatic(f.modifiers)
            val desc = org.objectweb.asm.Type.getDescriptor(f.type)
            val target = s.target
            var owner = internalName(f.declaringClass)
            if (!static) {
                val receiverType: Type = if (target is Get) typeOf(target.obj) else checker.implicitThis[s]!!
                owner = receiverOwner(receiverType, f.declaringClass).first
                if (target is Get) coerce(expr(target.obj), JType.OBJECT, s.pos) else loadThis(s.pos)
                mv.visitTypeInsn(CHECKCAST, owner)
            }
            if (s.op.type == EQ) {
                toJava(expr(s.value), f.type, s.value.pos)
            } else {
                val zt = valueType(JavaInterop.classType(f.type), s.pos)
                if (static) mv.visitFieldInsn(GETSTATIC, owner, f.name, desc) else {
                    mv.visitInsn(DUP)
                    mv.visitFieldInsn(GETFIELD, owner, f.name, desc)
                }
                coerce(fromJava(f.type, false, f.name), zt, s.pos)
                val op = when (s.op.type) {
                    PLUS_EQ -> PLUS; MINUS_EQ -> MINUS; STAR_EQ -> STAR; SLASH_EQ -> SLASH
                    else -> PERCENT
                }
                toJava(arithmetic(op, zt, expr(s.value), zt, s.pos), f.type, s.pos)
            }
            mv.visitFieldInsn(if (static) PUTSTATIC else PUTFIELD, owner, f.name, desc)
        }

        /** A lambda or function value where Java wants an interface (Runnable, Comparator, ...). */
        private fun samValue(e: Expr, iface: Class<*>): JType {
            mv.visitLdcInsn(org.objectweb.asm.Type.getType(iface))
            coerce(exprRaw2Sam(e), JType.OBJECT, e.pos)
            mv.visitTypeInsn(CHECKCAST, FN)
            mv.visitMethodInsn(INVOKESTATIC, RT, "sam", "(Ljava/lang/Class;Lzyn/runtime/Fn;)Ljava/lang/Object;", false)
            mv.visitTypeInsn(CHECKCAST, internalName(iface))
            return JType.OBJECT
        }

        /** The function value itself, before it's wrapped for Java. */
        private fun exprRaw2Sam(e: Expr): JType {
            val saved = checker.samConversions.remove(e)
            try { return expr(e) } finally { if (saved != null) checker.samConversions[e] = saved }
        }

        /** new Dog("Rex") */
        private fun newObject(e: Call, info: ClassInfo): JType {
            val jvm = jvmName(info)
            val sig = info.ctorSig!!
            val params = sig.params.map { valueType(it.type, e.pos) }
            mv.visitTypeInsn(NEW, jvm)
            mv.visitInsn(DUP)
            pushOrderedArgs(sig.params.map { it.name }, e.args, e.named, params, info.decl.params.map { it.param.default }, e.pos)
            mv.visitMethodInsn(INVOKESPECIAL, jvm, "<init>", descriptor(params, JType.VOID), false)
            return JType.OBJECT
        }

        /** obj.method(...), method(...) on this, or super.method(...): a virtual call (special for super). */
        private fun methodCall(e: Call, m: MethodInfo): JType {
            val callee = e.callee
            val root = rootOf(m)
            val (params, ret) = methodDescriptor(m)
            val desc = descriptor(params, ret)
            val defaults = m.decl.params.map { it.default }
            val names = checker.methodSigOf(m).params.map { it.name }
            val isSuper = callee is Get && callee.obj is SuperExpr
            val safe = callee is Get && callee.safe
            val receiverType: Type = when {
                isSuper -> m.owner.type()
                callee is Get -> nonNull(typeOf(callee.obj))
                else -> checker.implicitThis[e] ?: thisType!!
            }
            val receiverInfo = checker.classInfo((norm(receiverType) as SimpleType).name)!!
            val isNull = Label()
            val end = Label()
            when {
                isSuper -> loadThis(e.pos)
                callee is Get && safe -> {
                    coerce(expr(callee.obj), JType.OBJECT, e.pos)
                    mv.visitInsn(DUP)
                    mv.visitJumpInsn(IFNULL, isNull)
                }
                callee is Get -> expr(callee.obj)
                else -> loadThis(e.pos)
            }
            if (!isSuper) mv.visitTypeInsn(CHECKCAST, jvmName(receiverInfo))
            pushOrderedArgs(names, e.args, e.named, params, defaults, e.pos)
            when {
                isSuper -> {
                    // Through the direct superclass when there is one (the method may be an interface's default
                    // that the superclass inherits); otherwise straight to the interface
                    val current = checker.classInfo((norm(thisType!!) as SimpleType).name)!!
                    val viaClass = current.superclass?.let { checker.classInfo(it.name) }
                    if (viaClass != null && !(m.owner.isInterface && m.owner in current.interfaces.map { checker.classInfo(it.name) })) {
                        mv.visitMethodInsn(INVOKESPECIAL, jvmName(viaClass), root.decl.name, desc, false)
                    } else {
                        mv.visitMethodInsn(INVOKESPECIAL, jvmName(m.owner), root.decl.name, desc, m.owner.isInterface)
                    }
                }
                receiverInfo.isInterface -> mv.visitMethodInsn(INVOKEINTERFACE, jvmName(receiverInfo), root.decl.name, desc, true)
                else -> mv.visitMethodInsn(INVOKEVIRTUAL, jvmName(receiverInfo), root.decl.name, desc, false)
            }
            if (!safe) return ret
            coerce(ret, JType.OBJECT, e.pos)
            mv.visitJumpInsn(GOTO, end)
            mv.visitLabel(isNull)
            mv.visitLabel(end)
            return JType.OBJECT
        }

        /** "hey".shout(), shout("hey"), "hey" |> shout, or shout() on this: a static call with the receiver first. */
        private fun extensionCall(e: Call, decl: FnDecl, sig: Sig): JType {
            val callee = e.callee
            val receiverJ = valueType(sig.receiver!!, e.pos)
            val params = sig.params.map { valueType(it.type, e.pos) }
            val ret = returnType(sig.ret, e.pos)
            val methodName = program.methodNames.getValue(decl)
            val safe = callee is Get && callee.safe
            val isNull = Label()
            val end = Label()
            var args = e.args
            when {
                checker.implicitThis[e] != null -> coerce(loadThis(e.pos), receiverJ, e.pos)
                callee is Get && safe -> {
                    coerce(expr(callee.obj), JType.OBJECT, e.pos)
                    mv.visitInsn(DUP)
                    mv.visitJumpInsn(IFNULL, isNull)
                    unbox(receiverJ)
                }
                callee is Get -> coerce(expr(callee.obj), receiverJ, e.pos)
                else -> {
                    coerce(expr(e.args[0]), receiverJ, e.pos)
                    args = e.args.drop(1)
                }
            }
            pushOrderedArgs(sig.params.map { it.name }, args, e.named, params, decl.params.map { it.default }, e.pos)
            mv.visitMethodInsn(INVOKESTATIC, program.owners.getValue(decl), methodName, descriptor(listOf(receiverJ) + params, ret), false)
            if (!safe) return ret
            if (ret == JType.VOID) mv.visitInsn(ACONST_NULL) else coerce(ret, JType.OBJECT, e.pos)
            mv.visitJumpInsn(GOTO, end)
            mv.visitLabel(isNull)
            mv.visitLabel(end)
            return JType.OBJECT
        }

        /** A call to a fn declared inside another one: named and default arguments are sorted out here. */
        private fun nestedCall(e: Call, v: JVar): JType {
            val fn = v.nested!!
            val sig = checker.fnSigs.getValue(fn)
            // Arguments run in the order they're written, into temporaries; then go in parameter order
            val slots = arrayOfNulls<Int>(sig.params.size)
            for ((i, a) in e.args.withIndex()) {
                coerce(expr(a), JType.OBJECT, a.pos)
                slots[i] = declare(null, JType.OBJECT).also { store(it, JType.OBJECT) }
            }
            for ((n, a) in e.named) {
                val i = sig.params.indexOfFirst { it.name == n }
                coerce(expr(a), JType.OBJECT, a.pos)
                slots[i] = declare(null, JType.OBJECT).also { store(it, JType.OBJECT) }
            }
            loadVar(v)
            mv.visitTypeInsn(CHECKCAST, FN)
            val arity = sig.params.size
            if (arity > 3) {
                pushInt(arity)
                mv.visitTypeInsn(ANEWARRAY, "java/lang/Object")
            }
            for (i in sig.params.indices) {
                if (arity > 3) { mv.visitInsn(DUP); pushInt(i) }
                val slot = slots[i]
                if (slot != null) load(slot, JType.OBJECT) else coerce(expr(fn.params[i].default!!), JType.OBJECT, e.pos)
                if (arity > 3) mv.visitInsn(AASTORE)
            }
            val (method, desc) = callMethod(arity)
            mv.visitMethodInsn(INVOKEVIRTUAL, FN, method, desc, false)
            val r = returnType(sig.ret, e.pos)
            if (r == JType.VOID) mv.visitInsn(POP) else unbox(r)
            return r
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
