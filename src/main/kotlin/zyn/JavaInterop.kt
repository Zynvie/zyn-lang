package zyn

import java.io.File
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.GenericArrayType
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.TypeVariable
import java.lang.reflect.WildcardType
import java.net.URLClassLoader

/*
 * Java interop: how the type checker sees Java classes (through reflection) and how their types
 * look in Zyn. The JVM compiler then calls them directly.
 *
 * A Java class's Zyn type is a SimpleType named by the class's full name ("java.util.UUID"), so it can't
 * clash with Zyn's own type names (which have no dots). Error messages show the short name.
 *
 *   int, long, short, byte, Integer, Long, ...   → Int      (Zyn's Int is 64 bits; smaller ones are checked)
 *   double, float, Double, Float                 → Float
 *   boolean / Boolean, char / Character          → Bool, Char
 *   String                                       → String
 *   Object                                       → Any
 *   java.util.List<E>, java.util.Map<K, V>       → MutableList<E>, MutableMap<K, V>
 *   arrays (T[])                                 → List<T> (copied in and out)
 *   void                                         → Unit
 *
 * Nullability: a Java result is nullable when annotated @Nullable (any annotation with that simple name);
 * otherwise Zyn treats it as not null and the compiled code checks that it isn't. Java parameters of
 * object types accept null.
 */

/** Finds Java classes: the JDK's, and those in the jars and folders of the classpath. */
class JavaClasses(classpath: List<File>) {
    val loader: ClassLoader = URLClassLoader(classpath.map { it.toURI().toURL() }.toTypedArray(), ClassLoader.getPlatformClassLoader())
    private val cache = mutableMapOf<String, Class<*>?>()

    /** Classes that exist but were compiled for a newer Java than the one running Zyn: name → that Java's version. */
    val tooNew = mutableMapOf<String, Int>()

    /** The public class with this full name ("java.util.Map.Entry" finds the nested class too), or null. */
    fun find(name: String): Class<*>? = cache.getOrPut(name) {
        val parts = name.split('.')
        // Try java.util.Map.Entry as a top-level class, then as Map$Entry, ...
        for (nested in 0 until parts.size) {
            val binary = parts.dropLast(nested).joinToString(".") + parts.takeLast(nested).joinToString("") { "$$it" }
            val c = try {
                Class.forName(binary, false, loader)
            } catch (e: ClassNotFoundException) {
                null
            } catch (e: UnsupportedClassVersionError) {
                // "... class file version 69.0 ..." → Java 25
                Regex("""class file version (\d+)""").find(e.message ?: "")?.groupValues?.get(1)?.toIntOrNull()?.let { tooNew[name] = it - 44 }
                null
            } catch (e: LinkageError) {
                null
            }
            if (c != null && Modifier.isPublic(c.modifiers)) return@getOrPut c
        }
        null
    }
}

object JavaInterop {
    /**
     * Runs reflection on [c], turning "a class it needs is missing" into a Zyn error that says which jar
     * to add, instead of a crash.
     */
    fun <T> reflect(c: Class<*>, block: () -> T): T = try {
        block()
    } catch (e: LinkageError) {
        throw missing(c, e.message)
    } catch (e: TypeNotPresentException) {
        throw missing(c, e.typeName())
    }

    private fun missing(c: Class<*>, what: String?): ZynError {
        val name = what?.replace('/', '.')?.removePrefix("L")?.removeSuffix(";")
        return ZynError("Import error", "Java's ${shortName(c.name)} needs the class $name, which isn't on the classpath. " +
            "Add the jar that has it to --classpath", null)
    }

    /** Zyn's type names have no dots, so a dotted name is a Java class. */
    fun isJava(t: Type): Boolean = (norm(t) as? SimpleType)?.name?.contains('.') == true

    /** How a Java type's name is shown: java.util.Map$Entry → Map.Entry */
    fun shortName(name: String): String = name.substringAfterLast('.').replace('$', '.')

    private val boxedInts = setOf("java.lang.Integer", "java.lang.Long", "java.lang.Short", "java.lang.Byte")
    private val boxedFloats = setOf("java.lang.Double", "java.lang.Float")

    /** The Zyn type for a Java class used without type arguments. */
    fun classType(c: Class<*>): Type = when {
        c.isPrimitive -> when (c) {
            Int::class.javaPrimitiveType, Long::class.javaPrimitiveType, Short::class.javaPrimitiveType, Byte::class.javaPrimitiveType -> Types.INT
            Double::class.javaPrimitiveType, Float::class.javaPrimitiveType -> Types.FLOAT
            Boolean::class.javaPrimitiveType -> Types.BOOL
            Char::class.javaPrimitiveType -> Types.CHAR
            else -> Types.UNIT // void
        }
        c.name in boxedInts -> Types.INT
        c.name in boxedFloats -> Types.FLOAT
        c.name == "java.lang.Boolean" -> Types.BOOL
        c.name == "java.lang.Character" -> Types.CHAR
        c.name == "java.lang.Void" -> Types.UNIT
        c == String::class.java -> Types.STRING
        c == Any::class.java -> Types.ANY
        c.isArray -> Types.list(classType(c.componentType))
        c == java.util.List::class.java -> Types.mutableList(Types.ANY)
        c == java.util.Map::class.java -> SimpleType("MutableMap", listOf(Types.ANY, Types.ANY))
        else -> SimpleType(c.name, c.typeParameters.map { Types.ANY })
    }

    /** The Zyn type for a Java type. [vars] gives the Zyn types of type variables (T → Int). */
    fun type(t: java.lang.reflect.Type, vars: Map<String, Type>): Type = when (t) {
        is Class<*> -> classType(t)
        is ParameterizedType -> {
            val raw = t.rawType as Class<*>
            val args = t.actualTypeArguments.map { type(it, vars) }
            when (raw) {
                java.util.List::class.java -> Types.mutableList(args[0])
                java.util.Map::class.java -> SimpleType("MutableMap", args)
                else -> if (classType(raw) is SimpleType && (classType(raw) as SimpleType).name == raw.name) SimpleType(raw.name, args) else classType(raw)
            }
        }
        is TypeVariable<*> -> vars[t.name] ?: Types.ANY
        is WildcardType -> type(t.lowerBounds.firstOrNull() ?: t.upperBounds.first(), vars)
        is GenericArrayType -> Types.list(type(t.genericComponentType, vars))
        else -> Types.ANY
    }

    private val nullableNames = setOf("Nullable", "CheckForNull")
    private val notNullNames = setOf("NotNull", "NonNull", "Nonnull")

    /**
     * JDK methods that return null for "nothing", which the JDK doesn't annotate: class → "name/parameter count".
     * They count for the classes that inherit them too (HashMap.get is Map.get).
     */
    private val jdkNullable = mapOf(
        "java.util.Map" to setOf("get/1", "remove/1", "put/2", "putIfAbsent/2", "replace/2"),
        "java.util.Queue" to setOf("poll/0", "peek/0"),
        "java.util.Deque" to setOf("pollFirst/0", "pollLast/0", "peekFirst/0", "peekLast/0"),
        "java.util.NavigableSet" to setOf("lower/1", "floor/1", "ceiling/1", "higher/1", "pollFirst/0", "pollLast/0"),
        "java.util.NavigableMap" to setOf(
            "lowerKey/1", "floorKey/1", "ceilingKey/1", "higherKey/1", "lowerEntry/1", "floorEntry/1", "ceilingEntry/1",
            "higherEntry/1", "firstEntry/0", "lastEntry/0", "pollFirstEntry/0", "pollLastEntry/0",
        ),
        "java.util.concurrent.BlockingQueue" to setOf("poll/2"),
        "java.io.BufferedReader" to setOf("readLine/0"),
        "java.lang.System" to setOf("getenv/1", "getProperty/1"),
        "java.util.Properties" to setOf("getProperty/1"),
        "java.lang.Class" to setOf("getResource/1", "getResourceAsStream/1"),
        "java.lang.ClassLoader" to setOf("getResource/1", "getResourceAsStream/1"),
        "java.lang.Throwable" to setOf("getMessage/0", "getLocalizedMessage/0", "getCause/0"),
        "java.lang.ref.Reference" to setOf("get/0"),
    )

    private fun jdkNullableResult(m: Method): Boolean {
        if (m.returnType.isPrimitive) return false
        val key = "${m.name}/${m.parameterCount}"
        val seen = mutableSetOf<Class<*>>()
        val todo = ArrayDeque<Class<*>>().apply { add(m.declaringClass) }
        while (todo.isNotEmpty()) {
            val c = todo.removeFirst()
            if (!seen.add(c)) continue
            if (jdkNullable[c.name]?.contains(key) == true) return true
            c.superclass?.let { todo += it }
            todo += c.interfaces
        }
        return false
    }

    /** True if Java says this may be null: an annotation named Nullable or CheckForNull, or a JDK method known to. */
    fun nullableResult(m: Method): Boolean =
        (m.annotations.asList() + m.annotatedReturnType.annotations).any { it.annotationClass.java.simpleName in nullableNames } ||
            ClassFileAnnotations.of(m.declaringClass).nullableResults.contains(m.name + org.objectweb.asm.Type.getMethodDescriptor(m)) ||
            jdkNullableResult(m)

    fun nullableField(f: Field): Boolean =
        (f.annotations.asList() + f.annotatedType.annotations).any { it.annotationClass.java.simpleName in nullableNames } ||
            ClassFileAnnotations.of(f.declaringClass).nullableFields.contains(f.name)

    private fun notNullParam(e: Executable, i: Int): Boolean {
        if ((e.parameterAnnotations[i].asList() + e.annotatedParameterTypes[i].annotations).any { it.annotationClass.java.simpleName in notNullNames }) return true
        val desc = when (e) {
            is Method -> e.name + org.objectweb.asm.Type.getMethodDescriptor(e)
            else -> "<init>" + org.objectweb.asm.Type.getConstructorDescriptor(e as Constructor<*>)
        }
        return ClassFileAnnotations.of(e.declaringClass).notNullParams[desc]?.contains(i) == true
    }

    /**
     * Nullability annotations that reflection can't see: many libraries (JetBrains' @Nullable, used by Paper,
     * for example) keep them only in the class file. Read with ASM, once per class.
     */
    private class ClassFileAnnotations {
        val nullableResults = mutableSetOf<String>() // name + descriptor
        val nullableFields = mutableSetOf<String>()
        val notNullParams = mutableMapOf<String, MutableSet<Int>>()

        companion object {
            private val cache = java.util.concurrent.ConcurrentHashMap<Class<*>, ClassFileAnnotations>()
            private fun simple(desc: String) = desc.removeSuffix(";").substringAfterLast('/').substringAfterLast('$')

            fun of(c: Class<*>): ClassFileAnnotations = cache.getOrPut(c) {
                val info = ClassFileAnnotations()
                // The JDK's own classes don't use these annotations (and are in the newest class file format)
                val loader = c.classLoader
                if (loader == null || loader === ClassLoader.getPlatformClassLoader()) return@getOrPut info
                val bytes = try {
                    loader.getResourceAsStream(c.name.replace('.', '/') + ".class")?.use { it.readBytes() }
                } catch (e: Exception) {
                    null
                } ?: return@getOrPut info
                try {
                    read(bytes, info)
                } catch (e: Exception) {
                    // A class file newer than this ASM knows, or a damaged one: go without its annotations
                    // (its results are then treated as not null, and checked when they arrive)
                }
                info
            }

            private fun read(bytes: ByteArray, info: ClassFileAnnotations) {
                val api = org.objectweb.asm.Opcodes.ASM9
                org.objectweb.asm.ClassReader(bytes).accept(object : org.objectweb.asm.ClassVisitor(api) {
                    override fun visitField(access: Int, name: String, descriptor: String, signature: String?, value: Any?) =
                        object : org.objectweb.asm.FieldVisitor(api) {
                            override fun visitAnnotation(d: String, visible: Boolean): org.objectweb.asm.AnnotationVisitor? {
                                if (simple(d) in nullableNames) info.nullableFields += name
                                return null
                            }
                            override fun visitTypeAnnotation(typeRef: Int, typePath: org.objectweb.asm.TypePath?, d: String, visible: Boolean): org.objectweb.asm.AnnotationVisitor? {
                                if (typePath == null && simple(d) in nullableNames) info.nullableFields += name
                                return null
                            }
                        }

                    override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?) =
                        object : org.objectweb.asm.MethodVisitor(api) {
                            val key = name + descriptor
                            override fun visitAnnotation(d: String, visible: Boolean): org.objectweb.asm.AnnotationVisitor? {
                                if (simple(d) in nullableNames) info.nullableResults += key
                                return null
                            }
                            override fun visitParameterAnnotation(parameter: Int, d: String, visible: Boolean): org.objectweb.asm.AnnotationVisitor? {
                                if (simple(d) in notNullNames) info.notNullParams.getOrPut(key) { mutableSetOf() } += parameter
                                return null
                            }
                            override fun visitTypeAnnotation(typeRef: Int, typePath: org.objectweb.asm.TypePath?, d: String, visible: Boolean): org.objectweb.asm.AnnotationVisitor? {
                                if (typePath != null) return null // an annotation inside the type, like List<@Nullable T>
                                val ref = org.objectweb.asm.TypeReference(typeRef)
                                when (ref.sort) {
                                    org.objectweb.asm.TypeReference.METHOD_RETURN -> if (simple(d) in nullableNames) info.nullableResults += key
                                    org.objectweb.asm.TypeReference.METHOD_FORMAL_PARAMETER ->
                                        if (simple(d) in notNullNames) info.notNullParams.getOrPut(key) { mutableSetOf() } += ref.formalParameterIndex
                                }
                                return null
                            }
                        }
                }, org.objectweb.asm.ClassReader.SKIP_CODE)
            }
        }
    }

    /** The type a parameter accepts: object types also accept null, unless annotated @NotNull. */
    fun paramType(e: Executable, i: Int, vars: Map<String, Type>, vararg: Boolean): Type {
        val generic = e.genericParameterTypes.getOrNull(i) ?: e.parameterTypes[i]
        val raw = e.parameterTypes[i]
        val t = if (vararg) {
            when (generic) {
                is GenericArrayType -> type(generic.genericComponentType, vars)
                else -> classType(raw.componentType)
            }
        } else type(generic, vars)
            // Java lists and maps as parameters accept read-only ones too (if Java changes them, that's an error then)
            .let { if (it is SimpleType && it.name == "MutableList") SimpleType("List", it.args) else if (it is SimpleType && it.name == "MutableMap") SimpleType("Map", it.args) else it }
        val primitive = if (vararg) raw.componentType.isPrimitive else raw.isPrimitive
        return if (primitive || notNullParam(e, i)) t else nullable(t)
    }

    /** Public and protected, not synthetic: what Zyn code can use. */
    private fun usable(modifiers: Int) = Modifier.isPublic(modifiers) || Modifier.isProtected(modifiers)

    /** The methods named [name] that Zyn can call on [c] (static or not), including inherited ones. */
    fun methods(c: Class<*>, name: String, static: Boolean): List<Method> = reflect(c) { methodsOf(c, name, static) }

    private fun methodsOf(c: Class<*>, name: String, static: Boolean): List<Method> {
        val found = LinkedHashMap<List<Class<*>>, Method>()
        fun add(m: Method) {
            if (m.name != name || m.isBridge || m.isSynthetic || !usable(m.modifiers) || Modifier.isStatic(m.modifiers) != static) return
            found.putIfAbsent(m.parameterTypes.toList(), m)
        }
        c.methods.forEach(::add)
        // Protected methods aren't in getMethods(): look through the superclasses
        var k: Class<*>? = c
        while (k != null) {
            k.declaredMethods.forEach(::add)
            k = k.superclass
        }
        if (c.isInterface && !static) Any::class.java.methods.forEach(::add)
        return found.values.toList()
    }

    /** All names of methods and fields Zyn can use on [c], for "did you mean". */
    fun memberNames(c: Class<*>): Set<String> = reflect(c) { (c.methods.map { it.name } + c.fields.map { it.name }).toSet() }

    fun field(c: Class<*>, name: String, static: Boolean): Field? = reflect(c) { fieldOf(c, name, static) }

    private fun fieldOf(c: Class<*>, name: String, static: Boolean): Field? {
        var k: Class<*>? = c
        while (k != null) {
            k.declaredFields.firstOrNull { it.name == name && usable(it.modifiers) && Modifier.isStatic(it.modifiers) == static }?.let { return it }
            k = k.superclass
        }
        return c.fields.firstOrNull { it.name == name && Modifier.isStatic(it.modifiers) == static }
    }

    fun constructors(c: Class<*>, forSubclass: Boolean): List<Constructor<*>> = reflect(c) {
        c.declaredConstructors.filter { Modifier.isPublic(it.modifiers) || (forSubclass && Modifier.isProtected(it.modifiers)) }
    }

    /** The one abstract method of a functional interface (Runnable.run, Comparator.compare, ...), or null. */
    fun samMethod(c: Class<*>): Method? = reflect(c) { samMethodOf(c) }

    private fun samMethodOf(c: Class<*>): Method? {
        if (!c.isInterface) return null
        val objectMethods = Any::class.java.methods.map { it.name to it.parameterTypes.toList() }.toSet()
        val abstract = c.methods.filter { Modifier.isAbstract(it.modifiers) && (it.name to it.parameterTypes.toList()) !in objectMethods }
            .distinctBy { it.name to it.parameterTypes.toList() }
        return abstract.singleOrNull()
    }

    /** The type variables of a Java class type: its own (T of ArrayList<T>) → the Zyn type arguments. */
    fun classVars(c: Class<*>, t: SimpleType): Map<String, Type> =
        c.typeParameters.map { it.name }.zip(t.args).toMap()

    /** The direct supertypes of a Java class type, with type arguments filled in. */
    fun supertypes(c: Class<*>, t: SimpleType): List<SimpleType> = reflect(c) { supertypesOf(c, t) }

    private fun supertypesOf(c: Class<*>, t: SimpleType): List<SimpleType> {
        val vars = classVars(c, t)
        val result = mutableListOf<SimpleType>()
        val supers = listOfNotNull(c.genericSuperclass) + c.genericInterfaces
        for (s in supers) {
            when (val z = norm(type(s, vars))) {
                is SimpleType -> if (z != Types.ANY) result += z
                else -> {}
            }
        }
        // Java's own collections fit where Zyn's are wanted
        return result
    }

    /**
     * How well a Zyn argument of type [arg] fits a Java parameter of class [param]: lower is better.
     * Used to pick between overloads like println(long) and println(int).
     */
    fun cost(param: Class<*>, arg: Type?, classes: JavaClasses): Int {
        val a = arg?.let { nonNull(it) } as? SimpleType ?: return 5
        fun rank(vararg classes: Class<*>?): Int {
            val i = classes.indexOfFirst { it == param }
            return if (i >= 0) i else 6
        }
        return when (a.name) {
            "Int" -> rank(Long::class.javaPrimitiveType, java.lang.Long::class.java, Int::class.javaPrimitiveType, Integer::class.java,
                Short::class.javaPrimitiveType, java.lang.Short::class.java, Byte::class.javaPrimitiveType, java.lang.Byte::class.java)
            "Float" -> rank(Double::class.javaPrimitiveType, java.lang.Double::class.java, Float::class.javaPrimitiveType, java.lang.Float::class.java)
            "Bool" -> rank(Boolean::class.javaPrimitiveType, java.lang.Boolean::class.java)
            "Char" -> rank(Char::class.javaPrimitiveType, Character::class.java)
            "String" -> rank(String::class.java, CharSequence::class.java)
            "List", "MutableList" -> rank(java.util.List::class.java, java.util.Collection::class.java, java.lang.Iterable::class.java)
            else -> {
                val c = if (isJava(a)) classes.find(a.name) else null
                when {
                    c == null -> if (param == Any::class.java) 5 else 2
                    c == param -> 0
                    param.isAssignableFrom(c) -> if (param == Any::class.java) 5 else 1 + depth(c) - depth(param).coerceAtMost(depth(c))
                    else -> 6
                }
            }
        }
    }

    private fun depth(c: Class<*>): Int = generateSequence(c) { it.superclass }.count()
}
