import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/*
 * zyn-compiler's view of Java classes. zyn-compiler is a native program, so it can't look inside Java classes
 * itself: it compiles this (with javac, once) and runs it, with the program's classpath, to ask about them.
 *
 *     java -cp <this folder> ZynJava <classpath, separated by File.pathSeparator>
 *
 * It reads requests from stdin, one per line, and answers each with one line of JSON on stdout:
 *
 *     class java.util.HashMap   what the class has: its type parameters, supertypes, methods, fields,
 *                               constructors, ... ({"missing": true} if there's no such public class)
 *     exit                      ends it (as the end of its input does)
 *     classes                   every class that can be imported: the JDK's exported packages, and the classpath's
 *
 * Types are JSON: {"c": "java.util.Map", "n": 2} is a class (n: how many type parameters it has), with "a": [...]
 * when it's given type arguments; {"v": "T"} is a type variable; {"arr": type} an array. A wildcard is its bound.
 *
 * Java's results are taken to be non-null unless something says they may be null: a @Nullable annotation (also
 * one kept only in the class file, which reflection can't see, like JetBrains'), or the JDK's own methods that
 * return null for "nothing" (a map's get, a queue's poll, ...), which the JDK doesn't mark.
 */
public class ZynJava {
    static ClassLoader loader;
    static List<File> classpath = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        if (args.length > 0) {
            for (String p : args[0].split(File.pathSeparator)) {
                if (!p.isEmpty()) classpath.add(new File(p));
            }
        }
        URL[] urls = new URL[classpath.size()];
        for (int i = 0; i < urls.length; i++) urls[i] = classpath.get(i).toURI().toURL();
        loader = new URLClassLoader(urls, ClassLoader.getPlatformClassLoader());
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        PrintStream out = new PrintStream(System.out, false, StandardCharsets.UTF_8);
        String line;
        while ((line = in.readLine()) != null) {
            String answer;
            try {
                if (line.startsWith("class ")) answer = describe(line.substring(6).trim());
                else if (line.equals("classes")) answer = classes();
                else if (line.equals("exit")) break;
                else answer = "{\"error\":" + str("Unknown request: " + line) + "}";
            } catch (Exception e) {
                answer = "{\"error\":" + str(e.toString()) + "}";
            }
            out.println(answer);
            out.flush();
        }
    }

    // ---- Finding classes ----

    static Map<String, Class<?>> found = new HashMap<>();

    // Classes compiled for a newer Java than this one: their name → that Java's version
    static Map<String, Integer> tooNew = new HashMap<>();

    // The public class with this full name ("java.util.Map.Entry" finds the nested class too), or null
    static Class<?> find(String name) {
        if (found.containsKey(name)) return found.get(name);
        Class<?> result = null;
        String[] parts = name.split("\\.");
        // java.util.Map.Entry as a top-level class, then as Map$Entry, ...
        for (int nested = 0; nested < parts.length && result == null; nested++) {
            StringBuilder binary = new StringBuilder();
            for (int i = 0; i < parts.length; i++) {
                if (i > 0) binary.append(i >= parts.length - nested ? "$" : ".");
                binary.append(parts[i]);
            }
            try {
                Class<?> c = Class.forName(binary.toString(), false, loader);
                if (Modifier.isPublic(c.getModifiers())) result = c;
            } catch (ClassNotFoundException e) {
                // not this one
            } catch (UnsupportedClassVersionError e) {
                // "... class file version 69.0 ..." → Java 25
                String m = e.getMessage() == null ? "" : e.getMessage();
                int at = m.indexOf("class file version ");
                if (at >= 0) {
                    String v = m.substring(at + 19).split("[^0-9]")[0];
                    try {
                        tooNew.put(name, Integer.parseInt(v) - 44);
                    } catch (NumberFormatException ignored) {
                        // no version to say
                    }
                }
            } catch (LinkageError e) {
                // a class that can't load: as if it weren't there
            }
        }
        found.put(name, result);
        return result;
    }

    // ---- Describing a class ----

    // The class, or {"missing": true} (with "tooNew": the Java version it needs and "running": the one running the
    // helper, if it's for a newer Java). A class that uses classes that aren't on the classpath is
    // {"name": ..., "needs": "the.Missing.Class"}
    static String describe(String name) {
        Class<?> c = find(name);
        if (c == null) {
            Integer v = tooNew.get(name);
            return "{\"missing\":true" + (v != null ? ",\"tooNew\":" + v + ",\"running\":" + Runtime.version().feature() : "") + "}";
        }
        try {
            return describe(c);
        } catch (LinkageError | TypeNotPresentException e) {
            String what = e instanceof TypeNotPresentException t ? t.typeName() : e.getMessage();
            if (what != null) {
                what = what.replace('/', '.');
                if (what.startsWith("L") && what.endsWith(";")) what = what.substring(1, what.length() - 1);
            }
            return "{\"name\":" + str(c.getName()) + ",\"needs\":" + str(what) + "}";
        }
    }

    static String describe(Class<?> c) {
        Json j = new Json();
        j.field("name", str(c.getName()));
        j.field("interface", c.isInterface());
        j.field("enum", c.isEnum());
        j.field("annotation", c.isAnnotation());
        j.field("abstract", Modifier.isAbstract(c.getModifiers()));
        j.field("final", Modifier.isFinal(c.getModifiers()));
        j.field("typeParams", names(c.getTypeParameters()));
        List<String> supers = new ArrayList<>();
        if (c.getGenericSuperclass() != null) supers.add(type(c.getGenericSuperclass()));
        for (Type t : c.getGenericInterfaces()) supers.add(type(t));
        j.field("supers", list(supers));
        // Every class and interface it is (itself included), for "is this a that"
        List<String> ancestors = new ArrayList<>();
        Set<Class<?>> seen = new HashSet<>();
        ArrayDeque<Class<?>> todo = new ArrayDeque<>();
        todo.add(c);
        while (!todo.isEmpty()) {
            Class<?> k = todo.removeFirst();
            if (!seen.add(k)) continue;
            ancestors.add(str(k.getName()));
            if (k.getSuperclass() != null) todo.add(k.getSuperclass());
            todo.addAll(List.of(k.getInterfaces()));
        }
        if (c.isInterface()) ancestors.add(str("java.lang.Object"));
        j.field("ancestors", list(ancestors));
        int depth = 0;
        for (Class<?> k = c; k != null; k = k.getSuperclass()) depth++;
        j.field("depth", depth);

        List<String> methods = new ArrayList<>();
        for (Method m : usableMethods(c)) methods.add(method(m));
        j.field("methods", list(methods));
        List<String> fields = new ArrayList<>();
        for (Field f : usableFields(c)) fields.add(field(f));
        j.field("fields", list(fields));
        List<String> ctors = new ArrayList<>();
        for (Constructor<?> k : c.getDeclaredConstructors()) {
            if (Modifier.isPublic(k.getModifiers()) || Modifier.isProtected(k.getModifiers())) ctors.add(constructor(k));
        }
        j.field("constructors", list(ctors));
        Method sam = samMethod(c);
        j.field("sam", sam == null ? "null" : str(sam.getName() + descriptor(sam)));
        List<String> constants = new ArrayList<>();
        if (c.isEnum()) {
            for (Object o : c.getEnumConstants()) constants.add(str(((Enum<?>) o).name()));
        }
        j.field("enumConstants", list(constants));
        // For "did you mean": the public methods' and fields' names
        Set<String> memberNames = new TreeSet<>();
        for (Method m : c.getMethods()) memberNames.add(m.getName());
        for (Field f : c.getFields()) memberNames.add(f.getName());
        List<String> shown = new ArrayList<>();
        for (String n : memberNames) shown.add(str(n));
        j.field("memberNames", list(shown));
        if (c.isAnnotation()) {
            java.lang.annotation.Target target = c.getAnnotation(java.lang.annotation.Target.class);
            if (target != null) {
                List<String> where = new ArrayList<>();
                for (java.lang.annotation.ElementType t : target.value()) where.add(str(t.name()));
                j.field("targets", list(where));
            }
            List<String> elements = new ArrayList<>();
            for (Method m : c.getDeclaredMethods()) {
                Json e = new Json();
                e.field("name", str(m.getName()));
                e.field("type", rawName(m.getReturnType()));
                e.field("hasDefault", m.getDefaultValue() != null);
                elements.add(e.done());
            }
            j.field("elements", list(elements));
        }
        return j.done();
    }

    // Public and protected, not synthetic: what Zyn code can use
    static boolean usable(int modifiers) {
        return Modifier.isPublic(modifiers) || Modifier.isProtected(modifiers);
    }

    // The methods Zyn can call on [c], static or not, including inherited ones; the first of each name and
    // parameter types (and static or not) counts
    static List<Method> usableMethods(Class<?> c) {
        Map<String, Method> found = new LinkedHashMap<>();
        List<Method> all = new ArrayList<>(List.of(c.getMethods()));
        // Protected methods aren't in getMethods(): look through the superclasses
        for (Class<?> k = c; k != null; k = k.getSuperclass()) all.addAll(List.of(k.getDeclaredMethods()));
        if (c.isInterface()) {
            for (Method m : Object.class.getMethods()) {
                if (!Modifier.isStatic(m.getModifiers())) all.add(m);
            }
        }
        for (Method m : all) {
            if (m.isBridge() || m.isSynthetic() || !usable(m.getModifiers())) continue;
            StringBuilder key = new StringBuilder(m.getName()).append(Modifier.isStatic(m.getModifiers()) ? " static(" : "(");
            for (Class<?> p : m.getParameterTypes()) key.append(p.getName()).append(',');
            found.putIfAbsent(key.toString(), m);
        }
        return new ArrayList<>(found.values());
    }

    // The fields Zyn can use: a class's own and its superclasses' (public or protected), then public ones of
    // interfaces; the first of each name (and static or not) counts
    static List<Field> usableFields(Class<?> c) {
        Map<String, Field> found = new LinkedHashMap<>();
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            for (Field f : k.getDeclaredFields()) {
                if (usable(f.getModifiers())) found.putIfAbsent(f.getName() + (Modifier.isStatic(f.getModifiers()) ? " static" : ""), f);
            }
        }
        for (Field f : c.getFields()) found.putIfAbsent(f.getName() + (Modifier.isStatic(f.getModifiers()) ? " static" : ""), f);
        return new ArrayList<>(found.values());
    }

    // The one abstract method of a functional interface (Runnable.run, Comparator.compare, ...), or null
    static Method samMethod(Class<?> c) {
        if (!c.isInterface()) return null;
        Set<String> objectMethods = new HashSet<>();
        for (Method m : Object.class.getMethods()) objectMethods.add(m.getName() + descriptorParams(m.getParameterTypes()));
        Map<String, Method> abstracts = new LinkedHashMap<>();
        for (Method m : c.getMethods()) {
            String key = m.getName() + descriptorParams(m.getParameterTypes());
            if (Modifier.isAbstract(m.getModifiers()) && !objectMethods.contains(key)) abstracts.putIfAbsent(key, m);
        }
        return abstracts.size() == 1 ? abstracts.values().iterator().next() : null;
    }

    static String method(Method m) {
        Json j = new Json();
        j.field("name", str(m.getName()));
        j.field("static", Modifier.isStatic(m.getModifiers()));
        j.field("abstract", Modifier.isAbstract(m.getModifiers()));
        j.field("final", Modifier.isFinal(m.getModifiers()));
        j.field("public", Modifier.isPublic(m.getModifiers()));
        j.field("protected", Modifier.isProtected(m.getModifiers()));
        j.field("varargs", m.isVarArgs());
        j.field("declaring", str(m.getDeclaringClass().getName()));
        j.field("declaringInterface", m.getDeclaringClass().isInterface());
        j.field("typeParams", names(m.getTypeParameters()));
        j.field("params", params(m));
        j.field("returns", type(m.getGenericReturnType()));
        j.field("rawReturns", rawName(m.getReturnType()));
        j.field("nullable", nullableResult(m));
        j.field("descriptor", str(descriptor(m)));
        return j.done();
    }

    static String constructor(Constructor<?> k) {
        Json j = new Json();
        j.field("protected", Modifier.isProtected(k.getModifiers()));
        j.field("varargs", k.isVarArgs());
        j.field("typeParams", names(k.getTypeParameters()));
        j.field("params", params(k));
        j.field("descriptor", str(descriptorParams(k.getParameterTypes()) + "V"));
        return j.done();
    }

    static String params(Executable e) {
        List<String> out = new ArrayList<>();
        Type[] generic = e.getGenericParameterTypes();
        Class<?>[] raw = e.getParameterTypes();
        // Inner classes' constructors have the outer object first, which isn't in the generic types
        int skip = raw.length - generic.length;
        java.lang.reflect.Parameter[] named = e.getParameters();
        for (int i = 0; i < raw.length; i++) {
            Json p = new Json();
            // Only there if the class was compiled with -parameters
            p.field("name", i < named.length && named[i].isNamePresent() ? str(named[i].getName()) : "null");
            p.field("type", i >= skip ? type(generic[i - skip]) : type(raw[i]));
            p.field("raw", rawName(raw[i]));
            p.field("notNull", notNullParam(e, i));
            out.add(p.done());
        }
        return list(out);
    }

    static String field(Field f) {
        Json j = new Json();
        j.field("name", str(f.getName()));
        j.field("static", Modifier.isStatic(f.getModifiers()));
        j.field("final", Modifier.isFinal(f.getModifiers()));
        j.field("public", Modifier.isPublic(f.getModifiers()));
        j.field("declaring", str(f.getDeclaringClass().getName()));
        j.field("type", type(f.getGenericType()));
        j.field("raw", rawName(f.getType()));
        j.field("nullable", nullableField(f));
        return j.done();
    }

    // ---- Types ----

    static String type(Type t) {
        if (t instanceof Class<?> c) {
            if (c.isArray()) return "{\"arr\":" + type(c.getComponentType()) + "}";
            return "{\"c\":" + str(c.getName()) + ",\"n\":" + c.getTypeParameters().length + "}";
        }
        if (t instanceof ParameterizedType p) {
            Class<?> raw = (Class<?>) p.getRawType();
            List<String> args = new ArrayList<>();
            for (Type a : p.getActualTypeArguments()) args.add(type(a));
            return "{\"c\":" + str(raw.getName()) + ",\"n\":" + raw.getTypeParameters().length + ",\"a\":" + list(args) + "}";
        }
        if (t instanceof TypeVariable<?> v) return "{\"v\":" + str(v.getName()) + "}";
        if (t instanceof WildcardType w) {
            Type[] lower = w.getLowerBounds();
            return type(lower.length > 0 ? lower[0] : w.getUpperBounds()[0]);
        }
        if (t instanceof GenericArrayType g) return "{\"arr\":" + type(g.getGenericComponentType()) + "}";
        return "{\"c\":\"java.lang.Object\",\"n\":0}";
    }

    // A class's name as Java writes it, with JVM names for nested classes: "int", "java.util.Map$Entry", "int[][]"
    static String rawName(Class<?> c) {
        return str(rawText(c));
    }

    static String rawText(Class<?> c) {
        return c.isArray() ? rawText(c.getComponentType()) + "[]" : c.getName();
    }

    static String descriptor(Method m) {
        return descriptorParams(m.getParameterTypes()) + descriptorOf(m.getReturnType());
    }

    static String descriptorParams(Class<?>[] params) {
        StringBuilder b = new StringBuilder("(");
        for (Class<?> p : params) b.append(descriptorOf(p));
        return b.append(')').toString();
    }

    static String descriptorOf(Class<?> c) {
        if (c == int.class) return "I";
        if (c == long.class) return "J";
        if (c == short.class) return "S";
        if (c == byte.class) return "B";
        if (c == char.class) return "C";
        if (c == boolean.class) return "Z";
        if (c == float.class) return "F";
        if (c == double.class) return "D";
        if (c == void.class) return "V";
        if (c.isArray()) return "[" + descriptorOf(c.getComponentType());
        return "L" + c.getName().replace('.', '/') + ";";
    }

    static String names(TypeVariable<?>[] vars) {
        List<String> out = new ArrayList<>();
        for (TypeVariable<?> v : vars) out.add(str(v.getName()));
        return list(out);
    }

    // ---- Nullability ----

    static final Set<String> NULLABLE = Set.of("Nullable", "CheckForNull");
    static final Set<String> NOT_NULL = Set.of("NotNull", "NonNull", "Nonnull");

    static boolean named(Annotation[] annotations, Set<String> names) {
        for (Annotation a : annotations) {
            if (names.contains(a.annotationType().getSimpleName())) return true;
        }
        return false;
    }

    // JDK methods that return null for "nothing", which the JDK doesn't annotate: class → "name/parameter count".
    // They count for the classes that inherit them too (HashMap.get is Map.get)
    static final Map<String, Set<String>> JDK_NULLABLE = Map.ofEntries(
        Map.entry("java.util.Map", Set.of("get/1", "remove/1", "put/2", "putIfAbsent/2", "replace/2")),
        Map.entry("java.util.Queue", Set.of("poll/0", "peek/0")),
        Map.entry("java.util.Deque", Set.of("pollFirst/0", "pollLast/0", "peekFirst/0", "peekLast/0")),
        Map.entry("java.util.NavigableSet", Set.of("lower/1", "floor/1", "ceiling/1", "higher/1", "pollFirst/0", "pollLast/0")),
        Map.entry("java.util.NavigableMap", Set.of(
            "lowerKey/1", "floorKey/1", "ceilingKey/1", "higherKey/1", "lowerEntry/1", "floorEntry/1", "ceilingEntry/1",
            "higherEntry/1", "firstEntry/0", "lastEntry/0", "pollFirstEntry/0", "pollLastEntry/0")),
        Map.entry("java.util.concurrent.BlockingQueue", Set.of("poll/2")),
        Map.entry("java.io.BufferedReader", Set.of("readLine/0")),
        Map.entry("java.lang.System", Set.of("getenv/1", "getProperty/1")),
        Map.entry("java.util.Properties", Set.of("getProperty/1")),
        Map.entry("java.lang.Class", Set.of("getResource/1", "getResourceAsStream/1")),
        Map.entry("java.lang.ClassLoader", Set.of("getResource/1", "getResourceAsStream/1")),
        Map.entry("java.lang.Throwable", Set.of("getMessage/0", "getLocalizedMessage/0", "getCause/0")),
        Map.entry("java.lang.ref.Reference", Set.of("get/0"))
    );

    static boolean jdkNullable(Method m) {
        if (m.getReturnType().isPrimitive()) return false;
        String key = m.getName() + "/" + m.getParameterCount();
        Set<Class<?>> seen = new HashSet<>();
        ArrayDeque<Class<?>> todo = new ArrayDeque<>();
        todo.add(m.getDeclaringClass());
        while (!todo.isEmpty()) {
            Class<?> c = todo.removeFirst();
            if (!seen.add(c)) continue;
            Set<String> names = JDK_NULLABLE.get(c.getName());
            if (names != null && names.contains(key)) return true;
            if (c.getSuperclass() != null) todo.add(c.getSuperclass());
            todo.addAll(List.of(c.getInterfaces()));
        }
        return false;
    }

    static boolean nullableResult(Method m) {
        return named(m.getAnnotations(), NULLABLE) || named(m.getAnnotatedReturnType().getAnnotations(), NULLABLE)
            || ClassFile.of(m.getDeclaringClass()).nullableResults.contains(m.getName() + descriptor(m))
            || jdkNullable(m);
    }

    static boolean nullableField(Field f) {
        return named(f.getAnnotations(), NULLABLE) || named(f.getAnnotatedType().getAnnotations(), NULLABLE)
            || ClassFile.of(f.getDeclaringClass()).nullableFields.contains(f.getName());
    }

    static boolean notNullParam(Executable e, int i) {
        Annotation[][] byParam = e.getParameterAnnotations();
        AnnotatedType[] types = e.getAnnotatedParameterTypes();
        if (i < byParam.length && named(byParam[i], NOT_NULL)) return true;
        if (i < types.length && named(types[i].getAnnotations(), NOT_NULL)) return true;
        String key = (e instanceof Method m ? m.getName() + descriptor(m) : "<init>" + descriptorParams(e.getParameterTypes()) + "V");
        Set<Integer> marked = ClassFile.of(e.getDeclaringClass()).notNullParams.get(key);
        return marked != null && marked.contains(i);
    }

    // Nullability annotations that reflection can't see: many libraries (JetBrains' @Nullable, used by Paper, for
    // example) keep them only in the class file. Read once per class, from its bytes.
    static class ClassFile {
        Set<String> nullableResults = new HashSet<>(); // name + descriptor
        Set<String> nullableFields = new HashSet<>();
        Map<String, Set<Integer>> notNullParams = new HashMap<>();

        static Map<Class<?>, ClassFile> cache = new HashMap<>();

        static ClassFile of(Class<?> c) {
            ClassFile info = cache.get(c);
            if (info != null) return info;
            info = new ClassFile();
            cache.put(c, info);
            // The JDK's own classes don't use these annotations
            ClassLoader l = c.getClassLoader();
            if (l == null || l == ClassLoader.getPlatformClassLoader()) return info;
            try (InputStream s = l.getResourceAsStream(c.getName().replace('.', '/') + ".class")) {
                if (s != null) info.read(new DataInputStream(s));
            } catch (Exception e) {
                // A damaged class file: go without its annotations (results are then checked when they arrive)
            }
            return info;
        }

        Object[] pool;

        void read(DataInputStream in) throws Exception {
            in.readInt(); // magic
            in.readUnsignedShort();
            in.readUnsignedShort();
            int count = in.readUnsignedShort();
            pool = new Object[count];
            for (int i = 1; i < count; i++) {
                int tag = in.readUnsignedByte();
                switch (tag) {
                    case 1 -> pool[i] = in.readUTF();
                    case 3, 4 -> in.readInt();
                    case 5, 6 -> { in.readLong(); i++; }
                    case 7, 8, 16, 19, 20 -> in.readUnsignedShort();
                    case 9, 10, 11, 12, 17, 18 -> in.readInt();
                    case 15 -> { in.readUnsignedByte(); in.readUnsignedShort(); }
                    default -> throw new IllegalStateException("constant pool tag " + tag);
                }
            }
            in.readUnsignedShort(); // access
            in.readUnsignedShort(); // this
            in.readUnsignedShort(); // super
            int interfaces = in.readUnsignedShort();
            for (int i = 0; i < interfaces; i++) in.readUnsignedShort();
            int fields = in.readUnsignedShort();
            for (int i = 0; i < fields; i++) member(in, false);
            int methods = in.readUnsignedShort();
            for (int i = 0; i < methods; i++) member(in, true);
        }

        void member(DataInputStream in, boolean method) throws Exception {
            in.readUnsignedShort(); // access
            String name = (String) pool[in.readUnsignedShort()];
            String desc = (String) pool[in.readUnsignedShort()];
            String key = name + desc;
            int attributes = in.readUnsignedShort();
            for (int a = 0; a < attributes; a++) {
                String attr = (String) pool[in.readUnsignedShort()];
                int length = in.readInt();
                byte[] body = in.readNBytes(length);
                DataInputStream b = new DataInputStream(new java.io.ByteArrayInputStream(body));
                switch (attr) {
                    case "RuntimeVisibleAnnotations", "RuntimeInvisibleAnnotations" -> {
                        for (String t : annotations(b)) {
                            if (!NULLABLE.contains(simple(t))) continue;
                            if (method) nullableResults.add(key); else nullableFields.add(name);
                        }
                    }
                    case "RuntimeVisibleParameterAnnotations", "RuntimeInvisibleParameterAnnotations" -> {
                        if (!method) break;
                        int params = b.readUnsignedByte();
                        for (int p = 0; p < params; p++) {
                            for (String t : annotations(b)) {
                                if (NOT_NULL.contains(simple(t))) notNullParams.computeIfAbsent(key, k -> new HashSet<>()).add(p);
                            }
                        }
                    }
                    case "RuntimeVisibleTypeAnnotations", "RuntimeInvisibleTypeAnnotations" -> typeAnnotations(b, method, name, key);
                    default -> {}
                }
            }
        }

        // The types of the annotations in an annotations table
        List<String> annotations(DataInputStream b) throws Exception {
            List<String> out = new ArrayList<>();
            int n = b.readUnsignedShort();
            for (int i = 0; i < n; i++) out.add(annotation(b));
            return out;
        }

        String annotation(DataInputStream b) throws Exception {
            String type = (String) pool[b.readUnsignedShort()];
            int pairs = b.readUnsignedShort();
            for (int i = 0; i < pairs; i++) {
                b.readUnsignedShort();
                elementValue(b);
            }
            return type;
        }

        void elementValue(DataInputStream b) throws Exception {
            int tag = b.readUnsignedByte();
            switch (tag) {
                case 'e' -> { b.readUnsignedShort(); b.readUnsignedShort(); }
                case '@' -> annotation(b);
                case '[' -> {
                    int n = b.readUnsignedShort();
                    for (int i = 0; i < n; i++) elementValue(b);
                }
                default -> b.readUnsignedShort();
            }
        }

        void typeAnnotations(DataInputStream b, boolean method, String name, String key) throws Exception {
            int n = b.readUnsignedShort();
            for (int i = 0; i < n; i++) {
                int target = b.readUnsignedByte();
                int parameter = -1;
                switch (target) {
                    case 0x00, 0x01, 0x16 -> parameter = b.readUnsignedByte();
                    case 0x10, 0x11, 0x12, 0x17 -> b.readUnsignedShort();
                    case 0x13, 0x14, 0x15 -> {}
                    default -> throw new IllegalStateException("type annotation target " + target);
                }
                if (target == 0x11 || target == 0x12) b.readUnsignedByte();
                int pathLength = b.readUnsignedByte();
                for (int p = 0; p < pathLength; p++) { b.readUnsignedByte(); b.readUnsignedByte(); }
                String type = simple(annotation(b));
                // An annotation inside the type, like List<@Nullable T>, isn't about the value itself
                if (pathLength != 0) continue;
                if (target == 0x13 && !method && NULLABLE.contains(type)) nullableFields.add(name);
                if (target == 0x14 && method && NULLABLE.contains(type)) nullableResults.add(key);
                if (target == 0x16 && method && NOT_NULL.contains(type)) notNullParams.computeIfAbsent(key, k -> new HashSet<>()).add(parameter);
            }
        }

        static String simple(String desc) {
            String s = desc.endsWith(";") ? desc.substring(0, desc.length() - 1) : desc;
            s = s.substring(s.lastIndexOf('/') + 1);
            return s.substring(s.lastIndexOf('$') + 1);
        }
    }

    // ---- Every class there is (for editors' completion and auto-imports) ----

    // The JDK's internals, never offered
    static boolean hidden(String pkg) {
        return pkg.startsWith("sun.") || pkg.startsWith("com.sun.") || pkg.startsWith("jdk.") || pkg.equals("sun") || pkg.contains(".internal");
    }

    static String classes() throws Exception {
        List<String> out = new ArrayList<>();
        try {
            FileSystem fs = FileSystems.getFileSystem(URI.create("jrt:/"));
            for (Module module : ModuleLayer.boot().modules()) {
                if (module.getDescriptor() == null) continue;
                for (var export : module.getDescriptor().exports()) {
                    if (export.isQualified() || hidden(export.source())) continue;
                    Path dir = fs.getPath("/modules", module.getName(), export.source().replace('.', '/'));
                    if (!Files.isDirectory(dir)) continue;
                    try (Stream<Path> files = Files.list(dir)) {
                        files.forEach(f -> {
                            String n = f.getFileName().toString();
                            if (n.endsWith(".class") && !n.contains("$") && !n.equals("module-info.class") && !n.equals("package-info.class")) {
                                out.add(str(export.source() + "." + n.substring(0, n.length() - 6)));
                            }
                        });
                    }
                }
            }
        } catch (Exception e) {
            // No jrt file system (an unusual Java): no JDK classes to offer
        }
        for (File f : classpath) {
            List<String> paths = new ArrayList<>();
            try {
                if (f.isDirectory()) {
                    try (Stream<Path> walk = Files.walk(f.toPath())) {
                        walk.filter(Files::isRegularFile).forEach(p -> paths.add(f.toPath().relativize(p).toString().replace(File.separatorChar, '/')));
                    }
                } else {
                    try (ZipFile z = new ZipFile(f)) {
                        Enumeration<? extends ZipEntry> entries = z.entries();
                        while (entries.hasMoreElements()) paths.add(entries.nextElement().getName());
                    }
                }
            } catch (Exception e) {
                // Not a readable jar: nothing from it
            }
            for (String p : paths) {
                if (!p.endsWith(".class") || p.contains("$") || p.endsWith("module-info.class") || p.endsWith("package-info.class") || p.startsWith("META-INF/")) continue;
                String name = p.substring(0, p.length() - 6).replace('/', '.');
                int dot = name.lastIndexOf('.');
                if (dot < 0 || hidden(name.substring(0, dot))) continue;
                out.add(str(name));
            }
        }
        return list(out);
    }

    // ---- JSON ----

    static class Json {
        StringBuilder b = new StringBuilder("{");

        void field(String name, String json) {
            if (b.length() > 1) b.append(',');
            b.append('"').append(name).append("\":").append(json);
        }

        void field(String name, boolean value) {
            field(name, value ? "true" : "false");
        }

        void field(String name, int value) {
            field(name, Integer.toString(value));
        }

        String done() {
            return b.append('}').toString();
        }
    }

    static String list(List<String> items) {
        return "[" + String.join(",", items) + "]";
    }

    static String str(String s) {
        if (s == null) return "null";
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
                }
            }
        }
        return b.append('"').toString();
    }
}
