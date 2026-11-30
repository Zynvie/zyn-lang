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
            } catch (e: LinkageError) {
                null
            }
            if (c != null && Modifier.isPublic(c.modifiers)) return@getOrPut c
        }
        null
    }
}

object JavaInterop {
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

    /** True if Java says this may be null: an annotation named Nullable or CheckForNull. */
    fun nullableResult(m: Method): Boolean =
        (m.annotations.asList() + m.annotatedReturnType.annotations).any { it.annotationClass.java.simpleName in setOf("Nullable", "CheckForNull") }

    fun nullableField(f: Field): Boolean =
        (f.annotations.asList() + f.annotatedType.annotations).any { it.annotationClass.java.simpleName in setOf("Nullable", "CheckForNull") }

    private fun notNullParam(e: Executable, i: Int): Boolean =
        (e.parameterAnnotations[i].asList() + e.annotatedParameterTypes[i].annotations)
            .any { it.annotationClass.java.simpleName in setOf("NotNull", "NonNull", "Nonnull") }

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
    fun methods(c: Class<*>, name: String, static: Boolean): List<Method> {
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
    fun memberNames(c: Class<*>): Set<String> = (c.methods.map { it.name } + c.fields.map { it.name }).toSet()

    fun field(c: Class<*>, name: String, static: Boolean): Field? {
        var k: Class<*>? = c
        while (k != null) {
            k.declaredFields.firstOrNull { it.name == name && usable(it.modifiers) && Modifier.isStatic(it.modifiers) == static }?.let { return it }
            k = k.superclass
        }
        return c.fields.firstOrNull { it.name == name && Modifier.isStatic(it.modifiers) == static }
    }

    fun constructors(c: Class<*>, forSubclass: Boolean): List<Constructor<*>> =
        c.declaredConstructors.filter { Modifier.isPublic(it.modifiers) || (forSubclass && Modifier.isProtected(it.modifiers)) }

    /** The one abstract method of a functional interface (Runnable.run, Comparator.compare, ...), or null. */
    fun samMethod(c: Class<*>): Method? {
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
    fun supertypes(c: Class<*>, t: SimpleType): List<SimpleType> {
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
