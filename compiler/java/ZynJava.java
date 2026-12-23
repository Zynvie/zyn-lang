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
import java.util.Collections;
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
 * Zyn's view of Java classes. Zyn's compiler is a native program, so it can't look inside Java classes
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
 *     compile <out>\t<classpath>\t<release>\t<file.java>...
 *                               compiles Java files (Zyn's JVM backend writes them) into the folder <out>,
 *                               with javac, here in this JVM (for the Java <release>, unless it's empty). A file's
 *                               <file.java>.lines says where its code came from: the .zyn file on the first line,
 *                               then the .zyn line of each line of the Java file. The class files then say that
 *                               instead, so errors point at the .zyn file. Answers {"ok": true}, or {"ok": false,
 *                               "errors": "..."} with javac's messages
 *     jar <out>\t<main class>\t<created by>\t<item>...
 *                               writes a jar (see Jar), runnable unless the main class is empty. Each item is a
 *                               source: D:<folder>, whose files go in as they are, R:<folder>, the same but with
 *                               placeholders filled in, or L:<jar or folder>, a library's (without what only fits
 *                               that library); or an option: P:<key>=<value>, what ${key} becomes in R: folders' text
 *                               files, X:<glob>, paths to leave out, M:<name>=<value>, a manifest entry, or
 *                               S:<package>=<package>, a package moved to another (see Relocation)
 *     fetch <url>\t<file>       downloads a file (http, https or file URLs): {"ok": true, "size": n}, or
 *                               {"missing": true} when the server doesn't have it
 *     source <class>\t<kind>\t<member>\t<descriptor>\t<cache folder>
 *                               where a class (kind "class"), or its "method", "constructor" or "field", is
 *                               declared in Java source: {"file": ..., "line": n, "col": n}, from the JDK's src.zip
 *                               or the -sources.jar next to the library's jar, extracted into the cache folder. Without
 *                               sources it's a stub of the class's signatures ("stub": true), and "jar" says which
 *                               jar's sources were missing
 *     sha256 <file>             the file's SHA-256, in hex, and its size
 *     copy <from>\t<to>          copies a file
 *     unzip <zip>\t<folder>     extracts a zip (or jar) into the folder: {"ok": true, "files": n}
 *     properties                the JVM's system properties (java.version, os.name, ...)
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
                else if (line.startsWith("public ")) answer = publicClasses(line.substring(7));
                else if (line.startsWith("compile ")) answer = Compile.run(line.substring(8));
                else if (line.startsWith("layouts ")) answer = Layouts.run(line.substring(8));
                else if (line.startsWith("jar ")) answer = Jar.run(line.substring(4));
                else if (line.startsWith("fetch ")) answer = Fetch.run(line.substring(6));
                else if (line.startsWith("put ")) answer = Fetch.put(line.substring(4));
                else if (line.startsWith("digest ")) answer = Fetch.digests(new File(line.substring(7)));
                else if (line.equals("time")) answer = "{\"time\":" + str(java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmss")
                    .withZone(java.time.ZoneOffset.UTC).format(java.time.Instant.now())) + "}";
                else if (line.startsWith("source ")) answer = Sources.run(line.substring(7));
                else if (line.startsWith("sha256 ")) {
                    File f = new File(line.substring(7));
                    answer = "{\"ok\":true,\"sha256\":" + str(Fetch.sha256(f)) + ",\"size\":" + f.length() + "}";
                }
                else if (line.startsWith("unzip ")) {
                    String[] p = line.substring(6).split("\t", -1);
                    answer = "{\"ok\":true,\"files\":" + unzip(new File(p[0]), new File(p[1])) + "}";
                }
                else if (line.startsWith("copy ")) {
                    String[] p = line.substring(5).split("\t", -1);
                    Files.copy(Path.of(p[0]), Path.of(p[1]), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    answer = "{\"ok\":true}";
                }
                else if (line.equals("properties")) {
                    StringBuilder b = new StringBuilder("{");
                    for (String name : new TreeSet<>(System.getProperties().stringPropertyNames())) {
                        if (b.length() > 1) b.append(",");
                        b.append(str(name)).append(":").append(str(System.getProperty(name)));
                    }
                    answer = b.append("}").toString();
                }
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
        j.field("checked", throwsChecked(m));
        return j.done();
    }

    static String constructor(Constructor<?> k) {
        Json j = new Json();
        j.field("protected", Modifier.isProtected(k.getModifiers()));
        j.field("varargs", k.isVarArgs());
        j.field("typeParams", names(k.getTypeParameters()));
        j.field("params", params(k));
        j.field("descriptor", str(descriptorParams(k.getParameterTypes()) + "V"));
        j.field("checked", throwsChecked(k));
        return j.done();
    }

    // True if it declares exceptions Java makes callers catch (javac wants them caught; Zyn doesn't)
    static boolean throwsChecked(Executable e) {
        for (Class<?> t : e.getExceptionTypes()) {
            if (!RuntimeException.class.isAssignableFrom(t) && !Error.class.isAssignableFrom(t)) return true;
        }
        return false;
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
        // Sorted, so editors list packages and classes the same way every time
        Collections.sort(out);
        return list(out);
    }

    // Which of these classes (full names, tab-separated) are public: the ones editors offer
    static String publicClasses(String names) {
        List<String> out = new ArrayList<>();
        for (String name : names.split("\t")) {
            if (name.isEmpty()) continue;
            try {
                Class<?> c = Class.forName(name, false, loader);
                if (java.lang.reflect.Modifier.isPublic(c.getModifiers())) out.add(str(name));
            } catch (Throwable e) {
                // Not loadable here (missing dependencies, a newer Java): not offered
            }
        }
        return list(out);
    }

    // ---- Compiling ----

    static class Compile {
        static String run(String request) throws Exception {
            String[] parts = request.split("\t", -1);
            String out = parts[0];
            String cp = parts.length > 1 ? parts[1] : "";
            String release = parts.length > 2 ? parts[2] : "";
            // Where the class files also go as javac wrote them: code compiled later can use those ("" for nowhere)
            String raw = parts.length > 3 ? parts[3] : "";
            List<File> files = new ArrayList<>();
            for (int i = 4; i < parts.length; i++) if (!parts[i].isEmpty()) files.add(new File(parts[i]));
            javax.tools.JavaCompiler javac = javax.tools.ToolProvider.getSystemJavaCompiler();
            if (javac == null) {
                return "{\"ok\":false,\"errors\":" + str("This Java has no compiler (javac): install a JDK, not just a JRE") + "}";
            }
            javax.tools.DiagnosticCollector<javax.tools.JavaFileObject> diagnostics = new javax.tools.DiagnosticCollector<>();
            javax.tools.StandardJavaFileManager standard = javac.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8);
            List<File> written = new ArrayList<>();
            javax.tools.JavaFileManager manager = new javax.tools.ForwardingJavaFileManager<>(standard) {
                @Override
                public javax.tools.JavaFileObject getJavaFileForOutput(Location location, String className, javax.tools.JavaFileObject.Kind kind, javax.tools.FileObject sibling) throws java.io.IOException {
                    javax.tools.JavaFileObject f = super.getJavaFileForOutput(location, className, kind, sibling);
                    if (kind == javax.tools.JavaFileObject.Kind.CLASS) written.add(new File(f.toUri()));
                    return f;
                }
            };
            List<String> options = new ArrayList<>(List.of("-d", out, "-encoding", "UTF-8", "-nowarn", "-Xlint:none", "-proc:none", "-g"));
            if (!cp.isEmpty()) {
                options.add("-cp");
                options.add(cp);
            }
            if (!release.isEmpty()) {
                options.add("--release");
                options.add(release);
            }
            StringBuilder errors = new StringBuilder();
            boolean ok = javac.getTask(null, manager, diagnostics, options, null, standard.getJavaFileObjectsFromFiles(files)).call();
            for (javax.tools.Diagnostic<? extends javax.tools.JavaFileObject> d : diagnostics.getDiagnostics()) {
                if (d.getKind() != javax.tools.Diagnostic.Kind.ERROR) continue;
                String where = d.getSource() == null ? "" : new File(d.getSource().toUri()).getPath() + ":" + d.getLineNumber() + ": ";
                errors.append(where).append(d.getMessage(null)).append("\n");
            }
            manager.close();
            if (!ok) return "{\"ok\":false,\"errors\":" + str(errors.toString()) + "}";
            // Where each Java file's code came from
            Map<String, LineMap> maps = new HashMap<>();
            for (File f : files) {
                File lines = new File(f.getPath() + ".lines");
                if (lines.isFile()) maps.put(f.getPath(), LineMap.read(lines));
            }
            String moved = File.separator + ClassRewriter.DEFAULT_PACKAGE.replace('/', File.separatorChar);
            for (File c : written) {
                byte[] bytes = Files.readAllBytes(c.toPath());
                byte[] changed = ClassRewriter.rewrite(bytes, maps);
                if (!raw.isEmpty()) {
                    java.nio.file.Path copy = java.nio.file.Path.of(raw).resolve(java.nio.file.Path.of(out).toAbsolutePath().relativize(c.toPath().toAbsolutePath()));
                    Files.createDirectories(copy.getParent());
                    Files.write(copy, bytes);
                }
                // A class of the default package goes in the output folder itself
                File to = c;
                int marker = c.getPath().lastIndexOf(moved);
                if (marker >= 0) {
                    to = new File(c.getPath().substring(0, marker) + File.separator + c.getPath().substring(marker + moved.length()));
                    Files.delete(c.toPath());
                }
                Files.write(to.toPath(), changed);
            }
            return "{\"ok\":true}";
        }
    }

    // What a JVM doesn't let new code of a loaded class change: what the class is, its fields in their order, and its methods.
    // "layouts NEW OLD..." (folders of class files) gives the names of the classes in NEW whose first version in the OLD ones
    // differs in that
    static class Layouts {
        static String run(String request) throws Exception {
            String[] folders = request.split("\t");
            java.nio.file.Path now = java.nio.file.Path.of(folders[0]);
            List<String> different = new ArrayList<>();
            List<java.nio.file.Path> classes;
            try (java.util.stream.Stream<java.nio.file.Path> all = Files.walk(now)) {
                classes = all.filter(p -> p.toString().endsWith(".class")).sorted().toList();
            }
            for (java.nio.file.Path p : classes) {
                java.nio.file.Path name = now.relativize(p);
                for (int i = 1; i < folders.length; i++) {
                    java.nio.file.Path before = java.nio.file.Path.of(folders[i]).resolve(name);
                    if (!Files.exists(before)) continue;
                    if (!of(Files.readAllBytes(p)).equals(of(Files.readAllBytes(before)))) {
                        String text = name.toString().replace(File.separatorChar, '.');
                        different.add(str(text.substring(0, text.length() - 6)));
                    }
                    break;
                }
            }
            return list(different);
        }

        static String of(byte[] b) throws java.io.IOException {
            java.io.DataInputStream in = new java.io.DataInputStream(new java.io.ByteArrayInputStream(b));
            in.skipBytes(8);
            int count = in.readUnsignedShort();
            Object[] pool = new Object[count];
            for (int i = 1; i < count; i++) {
                int tag = in.readUnsignedByte();
                switch (tag) {
                    case 1 -> pool[i] = in.readUTF();
                    case 7 -> pool[i] = in.readUnsignedShort();
                    case 8, 16, 19, 20 -> in.skipBytes(2);
                    case 15 -> in.skipBytes(3);
                    case 5, 6 -> {
                        in.skipBytes(8);
                        i++;
                    }
                    default -> in.skipBytes(4);
                }
            }
            StringBuilder text = new StringBuilder();
            text.append(in.readUnsignedShort());
            int interfaces = 2;
            for (int i = 0; i < interfaces; i++) {
                int at = in.readUnsignedShort();
                text.append(' ').append(at == 0 ? "" : pool[(Integer) pool[at]]);
            }
            interfaces = in.readUnsignedShort();
            for (int i = 0; i < interfaces; i++) text.append(' ').append(pool[(Integer) pool[in.readUnsignedShort()]]);
            for (int kind = 0; kind < 2; kind++) {
                List<String> members = new ArrayList<>();
                int size = in.readUnsignedShort();
                for (int i = 0; i < size; i++) {
                    members.add(in.readUnsignedShort() + " " + pool[in.readUnsignedShort()] + " " + pool[in.readUnsignedShort()]);
                    int attributes = in.readUnsignedShort();
                    for (int a = 0; a < attributes; a++) {
                        in.skipBytes(2);
                        in.skipBytes(in.readInt());
                    }
                }
                if (kind == 1) Collections.sort(members);
                text.append('\n').append(members);
            }
            return text.toString();
        }
    }

    // A .java file's .lines: the .zyn file it came from, and the .zyn line of each of its lines
    static class LineMap {
        String source;
        int[] lines;

        static LineMap read(File f) throws java.io.IOException {
            List<String> text = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8);
            LineMap m = new LineMap();
            m.source = text.isEmpty() ? "" : text.get(0);
            m.lines = new int[Math.max(0, text.size() - 1)];
            for (int i = 1; i < text.size(); i++) {
                String t = text.get(i).trim();
                m.lines[i - 1] = t.isEmpty() ? 0 : Integer.parseInt(t);
            }
            return m;
        }

        int zynLine(int javaLine) {
            if (javaLine < 1 || javaLine > lines.length) return javaLine;
            return lines[javaLine - 1];
        }
    }

    // Changes a class file's SourceFile (to the .zyn file) and its line numbers (to the .zyn lines). Classes that
    // belong in the default package are compiled in the package zyn_default_ (Java code in a package can't use
    // classes in the default package, but the JVM can): that package is taken out of every name. Zyn's classes also lose
    // their NestMembers and NestHost, which only let nested classes use each other's private members: without the list, the
    // debugger can swap in a class with another lambda in it
    static class ClassRewriter {
        static final String DEFAULT_PACKAGE = "zyn_default_/";

        byte[] b;

        int u2(int at) { return ((b[at] & 0xff) << 8) | (b[at + 1] & 0xff); }

        int u4(int at) { return (u2(at) << 16) | u2(at + 2); }

        void put2(int at, int v) {
            b[at] = (byte) (v >> 8);
            b[at + 1] = (byte) v;
        }

        static byte[] rewrite(byte[] original, Map<String, LineMap> maps) throws java.io.IOException {
            ClassRewriter r = new ClassRewriter();
            r.b = original.clone();
            return r.run(maps);
        }

        static LineMap find(Map<String, LineMap> maps, String className, String source) {
            int slash = className.lastIndexOf('/');
            String end = "/" + (slash < 0 ? "" : className.substring(0, slash + 1)) + source;
            for (Map.Entry<String, LineMap> e : maps.entrySet()) {
                if (e.getKey().replace(File.separatorChar, '/').endsWith(end)) return e.getValue();
            }
            return null;
        }

        byte[] run(Map<String, LineMap> maps) throws java.io.IOException {
            int count = u2(8);
            String[] utf8 = new String[count];
            int[] utf8At = new int[count];
            int[] classNameIndex = new int[count];
            int at = 10;
            for (int i = 1; i < count; i++) {
                int tag = b[at] & 0xff;
                switch (tag) {
                    case 1 -> {
                        int len = u2(at + 1);
                        utf8[i] = new String(b, at + 3, len, StandardCharsets.UTF_8);
                        utf8At[i] = at;
                        at += 3 + len;
                    }
                    case 3, 4 -> at += 5;
                    case 5, 6 -> {
                        at += 9;
                        i++;
                    }
                    case 7 -> {
                        classNameIndex[i] = u2(at + 1);
                        at += 3;
                    }
                    case 8, 16, 19, 20 -> at += 3;
                    case 15 -> at += 4;
                    default -> at += 5; // 9, 10, 11, 12, 17, 18
                }
            }
            int poolEnd = at;
            String className = utf8[classNameIndex[u2(poolEnd + 2)]];
            at += 6;
            at += 2 + 2 * u2(at);
            // Fields, then methods: the line numbers are in the methods' Code
            List<int[]> lineTables = new ArrayList<>(); // offset of each LineNumberTable's entry count
            for (int kind = 0; kind < 2; kind++) {
                int n = u2(at);
                at += 2;
                for (int i = 0; i < n; i++) {
                    at += 6;
                    int attrs = u2(at);
                    at += 2;
                    for (int a = 0; a < attrs; a++) {
                        String name = utf8[u2(at)];
                        int len = u4(at + 2);
                        if ("Code".equals(name)) {
                            int c = at + 6;
                            int codeLength = u4(c + 4);
                            c += 8 + codeLength;
                            c += 2 + 8 * u2(c);
                            int codeAttrs = u2(c);
                            c += 2;
                            for (int k = 0; k < codeAttrs; k++) {
                                if ("LineNumberTable".equals(utf8[u2(c)])) lineTables.add(new int[]{c + 6});
                                c += 6 + u4(c + 2);
                            }
                        }
                        at += 6 + len;
                    }
                }
            }
            int sourceIndexAt = -1;
            int attrsAt = at;
            int attrs = u2(at);
            at += 2;
            List<int[]> nests = new ArrayList<>(); // where each NestMembers and NestHost starts and ends
            for (int a = 0; a < attrs; a++) {
                String name = utf8[u2(at)];
                if ("SourceFile".equals(name)) sourceIndexAt = at + 6;
                int end = at + 6 + u4(at + 2);
                if ("NestMembers".equals(name) || "NestHost".equals(name)) nests.add(new int[]{at, end});
                at = end;
            }
            LineMap map = sourceIndexAt < 0 ? null : find(maps, className, utf8[u2(sourceIndexAt)]);
            boolean moved = false;
            for (int i = 1; i < count; i++) if (utf8[i] != null && utf8[i].contains(DEFAULT_PACKAGE)) moved = true;
            if (map == null && !moved) return b;
            ByteArrayOutputStream pool = new ByteArrayOutputStream(poolEnd);
            java.io.DataOutputStream d = new java.io.DataOutputStream(pool);
            if (map != null) {
                for (int[] t : lineTables) {
                    int n = u2(t[0]);
                    for (int e = 0; e < n; e++) {
                        int lineAt = t[0] + 2 + 4 * e + 2;
                        put2(lineAt, map.zynLine(u2(lineAt)));
                    }
                }
                // The .zyn file's name goes in a new constant at the end of the pool
                put2(sourceIndexAt, count);
                put2(8, count + 1);
                put2(attrsAt, attrs - nests.size());
            }
            // The constants, with the default package's names changed
            int copied = 10;
            pool.write(b, 0, 10);
            for (int i = 1; i < count; i++) {
                if (utf8[i] == null || !utf8[i].contains(DEFAULT_PACKAGE)) continue;
                pool.write(b, copied, utf8At[i] - copied);
                d.writeByte(1);
                d.writeUTF(utf8[i].replace(DEFAULT_PACKAGE, ""));
                d.flush();
                copied = utf8At[i] + 3 + u2(utf8At[i] + 1);
            }
            pool.write(b, copied, poolEnd - copied);
            if (map != null) {
                d.writeByte(1);
                d.writeUTF(map.source);
                d.flush();
            }
            copied = poolEnd;
            for (int[] nest : map == null ? List.<int[]>of() : nests) {
                pool.write(b, copied, nest[0] - copied);
                copied = nest[1];
            }
            pool.write(b, copied, b.length - copied);
            return pool.toByteArray();
        }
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

    // ---- Jars ----

    static class Jar {
        // Every entry's time, so the same files always make the same jar (the date Gradle and Paper use too)
        static final java.time.LocalDateTime TIME = java.time.LocalDateTime.of(1980, 2, 1, 0, 0);

        /*
         * Writes a jar, the same bytes for the same files: its entries are sorted and all have the same time. Where
         * two sources give the same file, the first wins. Libraries' service files (META-INF/services) are merged,
         * and their signatures and module-info dropped, since those only fit the original jar. Answers with the
         * classes that were given more than once.
         */
        static String run(String request) throws Exception {
            String[] parts = request.split("\t", -1);
            File out = new File(parts[0]);
            Map<String, byte[]> entries = new LinkedHashMap<>();
            Map<String, java.util.LinkedHashSet<String>> services = new LinkedHashMap<>();
            List<String> duplicates = new ArrayList<>();
            Map<String, String> placeholders = new HashMap<>();
            List<java.util.regex.Pattern> excludes = new ArrayList<>();
            List<String[]> manifestEntries = new ArrayList<>();
            List<String[]> relocations = new ArrayList<>();
            boolean multiRelease = false;
            for (int i = 3; i < parts.length; i++) {
                String item = parts[i];
                if (item.length() < 2) continue;
                String value = item.substring(2);
                int eq = value.indexOf('=');
                if (item.startsWith("P:") && eq > 0) placeholders.put(value.substring(0, eq), value.substring(eq + 1));
                else if (item.startsWith("X:")) excludes.add(glob(value));
                else if (item.startsWith("M:") && eq > 0) manifestEntries.add(new String[] { value.substring(0, eq), value.substring(eq + 1) });
                else if (item.startsWith("S:") && eq > 0) relocations.add(new String[] { value.substring(0, eq), value.substring(eq + 1) });
            }
            for (int i = 3; i < parts.length; i++) {
                if (parts[i].length() < 2) continue;
                String kind = parts[i].substring(0, 2);
                if (!kind.equals("D:") && !kind.equals("R:") && !kind.equals("L:")) continue;
                boolean library = kind.equals("L:");
                File source = new File(parts[i].substring(2));
                if (source.isDirectory()) {
                    List<Path> files;
                    try (Stream<Path> walk = Files.walk(source.toPath())) {
                        files = walk.filter(Files::isRegularFile).sorted().toList();
                    }
                    for (Path f : files) {
                        String path = source.toPath().relativize(f).toString().replace(File.separatorChar, '/');
                        if (library && libraryOnly(path)) continue;
                        byte[] bytes = Files.readAllBytes(f);
                        if (kind.equals("R:")) bytes = fillIn(bytes, placeholders);
                        add(entries, services, duplicates, path, bytes, library);
                    }
                } else if (source.isFile()) {
                    try (java.util.jar.JarFile jar = new java.util.jar.JarFile(source)) {
                        java.util.jar.Manifest m = jar.getManifest();
                        if (m != null && "true".equalsIgnoreCase(m.getMainAttributes().getValue("Multi-Release"))) multiRelease = true;
                        Enumeration<java.util.jar.JarEntry> all = jar.entries();
                        while (all.hasMoreElements()) {
                            java.util.jar.JarEntry e = all.nextElement();
                            if (e.isDirectory() || libraryOnly(e.getName())) continue;
                            try (InputStream in = jar.getInputStream(e)) {
                                add(entries, services, duplicates, e.getName(), in.readAllBytes(), true);
                            }
                        }
                    }
                }
            }
            for (Map.Entry<String, java.util.LinkedHashSet<String>> e : services.entrySet()) {
                entries.put(e.getKey(), (String.join("\n", e.getValue()) + "\n").getBytes(StandardCharsets.UTF_8));
            }
            entries.keySet().removeIf(path -> excludes.stream().anyMatch(p -> p.matcher(path).matches()));
            if (!relocations.isEmpty()) entries = new Relocation(relocations).apply(entries);
            java.util.jar.Manifest manifest = new java.util.jar.Manifest();
            java.util.jar.Attributes main = manifest.getMainAttributes();
            main.put(java.util.jar.Attributes.Name.MANIFEST_VERSION, "1.0");
            if (!parts[1].isEmpty()) main.put(java.util.jar.Attributes.Name.MAIN_CLASS, parts[1]);
            main.put(new java.util.jar.Attributes.Name("Created-By"), parts[2]);
            if (multiRelease) main.put(java.util.jar.Attributes.Name.MULTI_RELEASE, "true");
            for (String[] m : manifestEntries) main.put(new java.util.jar.Attributes.Name(m[0]), m[1]);
            java.io.ByteArrayOutputStream manifestBytes = new java.io.ByteArrayOutputStream();
            manifest.write(manifestBytes);
            File parent = out.getAbsoluteFile().getParentFile();
            if (parent != null) parent.mkdirs();
            try (java.util.jar.JarOutputStream jar = new java.util.jar.JarOutputStream(new java.io.FileOutputStream(out))) {
                // The manifest first, as jar tools expect
                Set<String> written = new HashSet<>();
                written.add("META-INF/");
                put(jar, "META-INF/", null);
                put(jar, "META-INF/MANIFEST.MF", manifestBytes.toByteArray());
                for (Map.Entry<String, byte[]> e : new java.util.TreeMap<>(entries).entrySet()) {
                    if (e.getKey().equalsIgnoreCase("META-INF/MANIFEST.MF")) continue;
                    // Folders before what's in them
                    String[] names = e.getKey().split("/");
                    StringBuilder dir = new StringBuilder();
                    for (int n = 0; n < names.length - 1; n++) {
                        dir.append(names[n]).append('/');
                        if (written.add(dir.toString())) put(jar, dir.toString(), null);
                    }
                    put(jar, e.getKey(), e.getValue());
                }
            }
            StringBuilder answer = new StringBuilder("{\"ok\":true,\"duplicates\":[");
            for (int i = 0; i < duplicates.size(); i++) answer.append(i > 0 ? "," : "").append(str(duplicates.get(i)));
            return answer.append("]}").toString();
        }

        /*
         * Moves packages to others (relocate("com.google.gson", "dev.emir.libs.gson") in build.zyn): their files are
         * renamed, and the class names in every class file's constant pool rewritten (in class references,
         * descriptors and signatures), and in service files. Class names in plain strings, as for reflection, aren't.
         */
        static class Relocation {
            // "com/google/gson/" → "dev/emir/libs/gson/", and the same with dots
            final List<String[]> slashed = new ArrayList<>();
            final List<String[]> dotted = new ArrayList<>();

            Relocation(List<String[]> pairs) {
                for (String[] p : pairs) {
                    slashed.add(new String[] { p[0].replace('.', '/') + "/", p[1].replace('.', '/') + "/" });
                    dotted.add(new String[] { p[0] + ".", p[1] + "." });
                }
            }

            Map<String, byte[]> apply(Map<String, byte[]> entries) throws java.io.IOException {
                Map<String, byte[]> result = new LinkedHashMap<>();
                for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                    String path = e.getKey();
                    byte[] bytes = e.getValue();
                    if (path.endsWith(".class")) bytes = classFile(bytes);
                    else if (path.startsWith("META-INF/services/")) bytes = services(bytes);
                    result.putIfAbsent(path(path), bytes);
                }
                return result;
            }

            // Where a file goes (in a multi-release jar's META-INF/versions/<n>/ too)
            String path(String path) {
                if (path.startsWith("META-INF/services/")) return "META-INF/services/" + dottedName(path.substring(18));
                String prefix = "";
                if (path.startsWith("META-INF/versions/")) {
                    int slash = path.indexOf('/', 18);
                    if (slash > 0) {
                        prefix = path.substring(0, slash + 1);
                        path = path.substring(slash + 1);
                    }
                }
                for (String[] r : slashed) {
                    if (path.startsWith(r[0])) return prefix + r[1] + path.substring(r[0].length());
                }
                return prefix + path;
            }

            String dottedName(String name) {
                for (String[] r : dotted) {
                    if (name.startsWith(r[0])) return r[1] + name.substring(r[0].length());
                }
                return name;
            }

            // A service file: each class name in it
            byte[] services(byte[] bytes) {
                String[] lines = new String(bytes, StandardCharsets.UTF_8).split("\n", -1);
                for (int i = 0; i < lines.length; i++) {
                    String name = lines[i].trim();
                    if (!name.isEmpty() && !name.startsWith("#")) lines[i] = dottedName(name);
                }
                return String.join("\n", lines).getBytes(StandardCharsets.UTF_8);
            }

            // A class file with its constant pool's text rewritten (the rest stays byte for byte)
            byte[] classFile(byte[] bytes) throws java.io.IOException {
                DataInputStream in = new DataInputStream(new java.io.ByteArrayInputStream(bytes));
                if (bytes.length < 10 || in.readInt() != 0xCAFEBABE) return bytes;
                ByteArrayOutputStream buffer = new ByteArrayOutputStream(bytes.length + 256);
                java.io.DataOutputStream out = new java.io.DataOutputStream(buffer);
                out.writeInt(0xCAFEBABE);
                out.writeShort(in.readUnsignedShort());
                out.writeShort(in.readUnsignedShort());
                int count = in.readUnsignedShort();
                out.writeShort(count);
                for (int i = 1; i < count; i++) {
                    int tag = in.readUnsignedByte();
                    out.writeByte(tag);
                    switch (tag) {
                        case 1 -> out.writeUTF(names(in.readUTF()));
                        case 3, 4, 9, 10, 11, 12, 17, 18 -> out.writeInt(in.readInt());
                        case 5, 6 -> {
                            out.writeLong(in.readLong());
                            i++;
                        }
                        case 7, 8, 16, 19, 20 -> out.writeShort(in.readUnsignedShort());
                        case 15 -> {
                            out.writeByte(in.readUnsignedByte());
                            out.writeShort(in.readUnsignedShort());
                        }
                        default -> {
                            return bytes;
                        }
                    }
                }
                in.transferTo(out);
                out.flush();
                return buffer.toByteArray();
            }

            // [text] with the relocated packages' names replaced where they start a class name ("com/google/gson/Gson",
            // "Lcom/google/gson/Gson;", "Ljava/util/List<Lcom/google/gson/Gson;>;")
            String names(String text) {
                for (String[] r : slashed) {
                    int i = text.indexOf(r[0]);
                    if (i < 0) continue;
                    StringBuilder sb = new StringBuilder();
                    int from = 0;
                    while (i >= 0) {
                        if (startsName(text, i)) {
                            sb.append(text, from, i).append(r[1]);
                            from = i + r[0].length();
                            i = text.indexOf(r[0], from);
                        } else {
                            i = text.indexOf(r[0], i + 1);
                        }
                    }
                    text = sb.append(text.substring(from)).toString();
                }
                return text;
            }

            static boolean startsName(String text, int i) {
                if (i == 0) return true;
                char before = text.charAt(i - 1);
                if (before == 'L') return i == 1 || "[();<>:^+-*".indexOf(text.charAt(i - 2)) >= 0;
                return !(Character.isLetterOrDigit(before) || before == '_' || before == '$' || before == '/');
            }
        }

        // An entry (a folder without [bytes]), with the same time as every other
        static void put(java.util.jar.JarOutputStream jar, String name, byte[] bytes) throws java.io.IOException {
            java.util.jar.JarEntry entry = new java.util.jar.JarEntry(name);
            entry.setTimeLocal(TIME);
            jar.putNextEntry(entry);
            if (bytes != null) jar.write(bytes);
            jar.closeEntry();
        }

        // A path pattern: * is any part of a name, ** any number of folders, ? one character
        static java.util.regex.Pattern glob(String glob) {
            StringBuilder regex = new StringBuilder();
            for (int i = 0; i < glob.length(); i++) {
                char c = glob.charAt(i);
                if (c == '*' && glob.startsWith("**/", i)) {
                    regex.append("(?:.*/)?");
                    i += 2;
                } else if (c == '*' && glob.startsWith("**", i)) {
                    regex.append(".*");
                    i += 1;
                } else if (c == '*') {
                    regex.append("[^/]*");
                } else if (c == '?') {
                    regex.append("[^/]");
                } else {
                    regex.append(java.util.regex.Pattern.quote(String.valueOf(c)));
                }
            }
            // A folder's name is everything in it
            if (glob.endsWith("/")) regex.append(".*");
            return java.util.regex.Pattern.compile(regex.toString());
        }

        // A text file (UTF-8, without NUL characters) with each ${key} of [placeholders] replaced by its value. Other
        // files, and text without those keys, stay as they are
        static byte[] fillIn(byte[] bytes, Map<String, String> placeholders) {
            if (placeholders.isEmpty()) return bytes;
            for (byte b : bytes) if (b == 0) return bytes;
            String text;
            try {
                text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString();
            } catch (java.nio.charset.CharacterCodingException e) {
                return bytes;
            }
            StringBuilder filled = new StringBuilder();
            boolean changed = false;
            int at = 0;
            while (true) {
                int start = text.indexOf("${", at);
                int end = start < 0 ? -1 : text.indexOf('}', start + 2);
                if (end < 0) break;
                String value = placeholders.get(text.substring(start + 2, end));
                if (value == null) {
                    filled.append(text, at, start + 2);
                    at = start + 2;
                    continue;
                }
                filled.append(text, at, start).append(value);
                at = end + 1;
                changed = true;
            }
            if (!changed) return bytes;
            filled.append(text.substring(at));
            return filled.toString().getBytes(StandardCharsets.UTF_8);
        }

        static void add(Map<String, byte[]> entries, Map<String, java.util.LinkedHashSet<String>> services, List<String> duplicates, String path, byte[] bytes, boolean library) {
            if (path.startsWith("META-INF/services/") && !path.endsWith("/")) {
                for (String line : new String(bytes, StandardCharsets.UTF_8).split("\\R")) {
                    int hash = line.indexOf('#');
                    String name = (hash >= 0 ? line.substring(0, hash) : line).trim();
                    if (!name.isEmpty()) services.computeIfAbsent(path, k -> new java.util.LinkedHashSet<>()).add(name);
                }
                return;
            }
            if (entries.containsKey(path)) {
                if (path.endsWith(".class")) duplicates.add(path);
                return;
            }
            entries.put(path, bytes);
        }

        // Files of a library jar that only make sense in that jar
        static boolean libraryOnly(String path) {
            String upper = path.toUpperCase(java.util.Locale.ROOT);
            return upper.equals("META-INF/MANIFEST.MF") || upper.equals("META-INF/INDEX.LIST")
                || (upper.startsWith("META-INF/") && upper.chars().filter(c -> c == '/').count() == 1
                    && (upper.endsWith(".SF") || upper.endsWith(".RSA") || upper.endsWith(".DSA") || upper.endsWith(".EC")))
                || path.equals("module-info.class") || (path.startsWith("META-INF/versions/") && path.endsWith("/module-info.class"));
        }
    }

    // A zip's files, extracted into [to]. Entries that would land outside it are refused
    static int unzip(File zip, File to) throws Exception {
        Path base = to.toPath().toAbsolutePath().normalize();
        int count = 0;
        try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(zip)) {
            Enumeration<? extends java.util.zip.ZipEntry> entries = z.entries();
            while (entries.hasMoreElements()) {
                java.util.zip.ZipEntry e = entries.nextElement();
                Path target = base.resolve(e.getName()).normalize();
                if (!target.startsWith(base)) throw new java.io.IOException(zip.getName() + " has a file outside its folder: " + e.getName());
                if (e.isDirectory()) {
                    Files.createDirectories(target);
                    continue;
                }
                Files.createDirectories(target.getParent());
                try (InputStream in = z.getInputStream(e)) {
                    Files.copy(in, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                count++;
            }
        }
        return count;
    }

    // ---- Downloads ----

    static class Fetch {
        // Request: url, file, user agent and the credentials ("", "basic:user:password" or "bearer:token")
        static String run(String request) throws Exception {
            String[] parts = request.split("\t", -1);
            File out = new File(parts[1]);
            String agent = parts.length > 2 ? parts[2] : "Zyn";
            String auth = parts.length > 3 ? parts[3] : "";
            java.net.URLConnection connection = open(parts[0], agent, auth, "GET");
            if (connection instanceof java.net.HttpURLConnection http) {
                int status = http.getResponseCode();
                if (status == 404 || status == 410) return "{\"missing\":true}";
                if (status != 200) return "{\"error\":" + str(statusMessage(status, parts[0], auth)) + "}";
            }
            File parent = out.getAbsoluteFile().getParentFile();
            if (parent != null) parent.mkdirs();
            // Written beside it first, so a file that's there is always whole
            File part = new File(out.getPath() + ".part");
            try (InputStream in = connection.getInputStream()) {
                Files.copy(in, part.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (java.io.FileNotFoundException | java.nio.file.NoSuchFileException e) {
                part.delete();
                return "{\"missing\":true}";
            }
            Files.move(part.toPath(), out.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return "{\"ok\":true,\"size\":" + out.length() + "}";
        }

        // Uploads a file. Request: url, file, user agent and credentials, as for run. A file: URL is a folder: the
        // file is copied there
        static String put(String request) throws Exception {
            String[] parts = request.split("\t", -1);
            File file = new File(parts[1]);
            String agent = parts.length > 2 ? parts[2] : "Zyn";
            String auth = parts.length > 3 ? parts[3] : "";
            URL url = new URI(parts[0]).toURL();
            if (url.getProtocol().equals("file")) {
                File to = new File(new URI(parts[0]));
                File parent = to.getAbsoluteFile().getParentFile();
                if (parent != null) parent.mkdirs();
                File part = new File(to.getPath() + ".part");
                Files.copy(file.toPath(), part.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                Files.move(part.toPath(), to.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                return "{\"ok\":true}";
            }
            java.net.HttpURLConnection http = (java.net.HttpURLConnection) url.openConnection();
            http.setConnectTimeout(30000);
            http.setReadTimeout(120000);
            http.setRequestMethod("PUT");
            http.setDoOutput(true);
            http.setFixedLengthStreamingMode(file.length());
            http.setRequestProperty("User-Agent", agent);
            http.setRequestProperty("Content-Type", "application/octet-stream");
            authorize(http, auth);
            try (java.io.OutputStream o = http.getOutputStream()) {
                Files.copy(file.toPath(), o);
            }
            int status = http.getResponseCode();
            if (status < 200 || status > 299) return "{\"error\":" + str(statusMessage(status, parts[0], auth)) + "}";
            return "{\"ok\":true}";
        }

        // Opens url, sending the credentials only to its own host: redirects elsewhere get none
        static java.net.URLConnection open(String address, String agent, String auth, String method) throws Exception {
            URL url = new URI(address).toURL();
            for (int hops = 0; ; hops++) {
                java.net.URLConnection connection = url.openConnection();
                connection.setConnectTimeout(30000);
                connection.setReadTimeout(60000);
                connection.setRequestProperty("User-Agent", agent);
                if (!(connection instanceof java.net.HttpURLConnection http) || auth.isEmpty()) return connection;
                http.setInstanceFollowRedirects(false);
                http.setRequestMethod(method);
                authorize(http, auth);
                int status = http.getResponseCode();
                String location = http.getHeaderField("Location");
                if (status < 300 || status > 399 || location == null || hops >= 5) return http;
                URL next = url.toURI().resolve(location).toURL();
                if (!next.getHost().equalsIgnoreCase(url.getHost())) auth = "";
                url = next;
            }
        }

        static void authorize(java.net.URLConnection connection, String auth) {
            if (auth.startsWith("basic:")) {
                String pair = auth.substring(6);
                connection.setRequestProperty("Authorization", "Basic " + java.util.Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.UTF_8)));
            } else if (auth.startsWith("bearer:")) {
                connection.setRequestProperty("Authorization", "Bearer " + auth.substring(7));
            }
        }

        static String statusMessage(int status, String url, String auth) {
            String text = "HTTP " + status + " from " + url;
            if (status == 401) return text + (auth.isEmpty() ? ": the repository needs a username and password, or a token" : ": the repository didn't accept the username and password (or token)");
            if (status == 403) return text + (auth.isEmpty() ? ": the repository needs a username and password, or a token" : ": the credentials aren't allowed to do this");
            return text;
        }

        // The MD5, SHA-1, SHA-256 and SHA-512 of a file, in hex
        static String digests(File file) throws Exception {
            String[] names = { "MD5", "SHA-1", "SHA-256", "SHA-512" };
            java.security.MessageDigest[] mds = new java.security.MessageDigest[names.length];
            for (int i = 0; i < names.length; i++) mds[i] = java.security.MessageDigest.getInstance(names[i]);
            try (InputStream in = new java.io.FileInputStream(file)) {
                byte[] buffer = new byte[1 << 16];
                int n;
                while ((n = in.read(buffer)) >= 0) for (java.security.MessageDigest md : mds) md.update(buffer, 0, n);
            }
            StringBuilder out = new StringBuilder("{\"ok\":true");
            String[] keys = { "md5", "sha1", "sha256", "sha512" };
            for (int i = 0; i < names.length; i++) {
                StringBuilder hex = new StringBuilder();
                for (byte b : mds[i].digest()) hex.append(String.format("%02x", b));
                out.append(",\"").append(keys[i]).append("\":").append(str(hex.toString()));
            }
            return out.append("}").toString();
        }

        static String sha256(File file) throws Exception {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            try (InputStream in = new java.io.FileInputStream(file)) {
                byte[] buffer = new byte[1 << 16];
                int n;
                while ((n = in.read(buffer)) >= 0) md.update(buffer, 0, n);
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : md.digest()) hex.append(String.format("%02x", b));
            return hex.toString();
        }
    }

    // ---- Finding Java sources (for the language server's "go to definition") ----

    static class Sources {
        static String run(String request) throws Exception {
            String[] p = request.split("\t", -1);
            Class<?> c = load(p[0]);
            if (c == null) return "{\"missing\":true}";
            String kind = p[1], member = p[2], descriptor = p[3];
            Path cache = Path.of(p[4]);
            Executable target = kind.equals("method") || kind.equals("constructor") ? executable(c, kind, member, descriptor) : null;
            Class<?> top = c;
            while (top.getEnclosingClass() != null) top = top.getEnclosingClass();
            String relative = top.getName().replace('.', '/') + ".java";
            String missingJar = null;
            Path file = null;
            // Stubs are kept by where the class came from, as versions differ
            String key = "classes";
            URL origin = top.getClassLoader() == null ? ClassLoader.getSystemResource(top.getName().replace('.', '/') + ".class")
                : top.getClassLoader().getResource(top.getName().replace('.', '/') + ".class");
            if (origin == null) origin = loader.getResource(top.getName().replace('.', '/') + ".class");
            String where = origin == null ? "" : origin.toString();
            if (where.startsWith("jrt:/")) {
                // jrt:/java.base/java/util/UUID.class: in the JDK's lib/src.zip as java.base/java/util/UUID.java
                String module = where.substring(5, where.indexOf('/', 5));
                key = "jdk-" + System.getProperty("java.version");
                Path zip = Path.of(System.getProperty("java.home"), "lib", "src.zip");
                file = extract(zip, new String[] { module + "/" + relative, relative },
                    cache.resolve("jdk-" + System.getProperty("java.version")).resolve(relative));
            } else if (where.startsWith("jar:file:")) {
                String jar = new File(new URI(where.substring(4, where.indexOf("!/"))).getPath()).getPath();
                if (jar.endsWith(".jar")) {
                    Path sources = Path.of(jar.substring(0, jar.length() - 4) + "-sources.jar");
                    String name = sources.getFileName().toString();
                    key = new File(jar).getName();
                    // Kept by what's in it, as different jars can have the same name
                    if (Files.exists(sources)) {
                        String folder = name.substring(0, name.length() - 4) + "-" + hash(sources.toFile());
                        file = extract(sources, new String[] { relative }, cache.resolve(folder).resolve(relative));
                    }
                    if (file == null && !Files.exists(sources)) missingJar = jar;
                }
            }
            boolean stub = file == null;
            if (stub) {
                file = cache.resolve("stubs").resolve(key).resolve(relative);
                Files.createDirectories(file.getParent());
                Files.writeString(file, Stub.of(top));
            }
            int[] at = Locate.find(Files.readString(file), c, top, kind, member, target);
            return "{\"file\":" + str(file.toString().replace('\\', '/')) + ",\"line\":" + at[0] + ",\"col\":" + at[1] + ",\"stub\":" + stub +
                (missingJar != null ? ",\"jar\":" + str(missingJar) : "") + "}";
        }

        static Map<String, String> hashes = new HashMap<>();

        // The start of a file's SHA-256
        static String hash(File f) throws Exception {
            String key = f.getPath() + "\t" + f.length() + "\t" + f.lastModified();
            String known = hashes.get(key);
            if (known == null) {
                known = Fetch.sha256(f).substring(0, 12);
                hashes.put(key, known);
            }
            return known;
        }

        static Class<?> load(String name) {
            try {
                return Class.forName(name, false, loader);
            } catch (ClassNotFoundException | LinkageError e) {
                return find(name);
            }
        }

        // The method or constructor with this JVM descriptor
        static Executable executable(Class<?> c, String kind, String name, String descriptor) {
            try {
                if (kind.equals("constructor")) {
                    for (Constructor<?> k : c.getDeclaredConstructors()) {
                        if ((descriptorParams(k.getParameterTypes()) + "V").equals(descriptor)) return k;
                    }
                    return null;
                }
                for (Method m : c.getDeclaredMethods()) {
                    if (m.getName().equals(name) && descriptor(m).equals(descriptor)) return m;
                }
                for (Method m : c.getMethods()) {
                    if (m.getName().equals(name) && descriptor(m).equals(descriptor)) return m;
                }
            } catch (LinkageError | TypeNotPresentException e) {
                // only the name, then
            }
            return null;
        }

        // Copies [entry] (the first of them that's there) out of the zip into [to], unless it's there already
        static Path extract(Path zip, String[] entries, Path to) throws Exception {
            if (Files.exists(to)) return to;
            if (!Files.exists(zip)) return null;
            try (ZipFile z = new ZipFile(zip.toFile())) {
                for (String e : entries) {
                    ZipEntry entry = z.getEntry(e);
                    if (entry == null) continue;
                    Files.createDirectories(to.getParent());
                    Path temporary = to.resolveSibling(to.getFileName() + ".part");
                    try (InputStream in = z.getInputStream(entry)) {
                        Files.copy(in, temporary, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                    Files.move(temporary, to, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    to.toFile().setReadOnly();
                    return to;
                }
            }
            return null;
        }
    }

    // Finds a class's or member's declaration in Java source: its line and column (1-based)
    static class Locate {
        static int[] find(String source, Class<?> c, Class<?> top, String kind, String member, Executable target) {
            String code = blank(source);
            int[] depth = depths(code);
            // The class, inside the classes it's nested in
            int from = 0, to = code.length(), at = -1;
            List<Class<?>> chain = new ArrayList<>();
            for (Class<?> k = c; k != null; k = k.getEnclosingClass()) chain.add(0, k);
            int bodyDepth = 0;
            for (Class<?> k : chain) {
                int found = declaration(code, depth, from, to, bodyDepth, k.getSimpleName());
                if (found < 0) break;
                at = found;
                int open = code.indexOf('{', found);
                if (open < 0) break;
                bodyDepth = depth[open] + 1;
                from = open + 1;
                to = close(code, depth, open);
            }
            if (at < 0) return position(source, 0);
            if (kind.equals("class") || chain.isEmpty()) return position(source, at);
            int index = -1;
            if (kind.equals("field")) index = field(code, depth, from, to, bodyDepth, member);
            else {
                String name = kind.equals("constructor") ? c.getSimpleName() : member;
                index = executable(code, depth, from, to, bodyDepth, name, target);
            }
            return position(source, index >= 0 ? index : at);
        }

        // The source with comments, strings and chars made spaces (lines kept)
        static String blank(String s) {
            StringBuilder b = new StringBuilder(s);
            int i = 0, n = s.length();
            while (i < n) {
                char ch = s.charAt(i);
                if (ch == '/' && i + 1 < n && s.charAt(i + 1) == '/') {
                    while (i < n && s.charAt(i) != '\n') b.setCharAt(i++, ' ');
                } else if (ch == '/' && i + 1 < n && s.charAt(i + 1) == '*') {
                    int end = s.indexOf("*/", i + 2);
                    end = end < 0 ? n : end + 2;
                    for (; i < end; i++) if (s.charAt(i) != '\n') b.setCharAt(i, ' ');
                } else if (ch == '"' && s.startsWith("\"\"\"", i)) {
                    int end = s.indexOf("\"\"\"", i + 3);
                    end = end < 0 ? n : end + 3;
                    for (; i < end; i++) if (s.charAt(i) != '\n') b.setCharAt(i, ' ');
                } else if (ch == '"' || ch == '\'') {
                    b.setCharAt(i++, ' ');
                    while (i < n && s.charAt(i) != ch && s.charAt(i) != '\n') {
                        if (s.charAt(i) == '\\' && i + 1 < n) b.setCharAt(i++, ' ');
                        b.setCharAt(i++, ' ');
                    }
                    if (i < n && s.charAt(i) == ch) b.setCharAt(i++, ' ');
                } else i++;
            }
            return b.toString();
        }

        // How many braces are open at each character
        static int[] depths(String code) {
            int[] d = new int[code.length() + 1];
            int depth = 0;
            for (int i = 0; i < code.length(); i++) {
                char ch = code.charAt(i);
                if (ch == '}') depth--;
                d[i] = depth;
                if (ch == '{') depth++;
            }
            d[code.length()] = depth;
            return d;
        }

        static int close(String code, int[] depth, int open) {
            for (int i = open + 1; i < code.length(); i++) {
                if (code.charAt(i) == '}' && depth[i] == depth[open]) return i;
            }
            return code.length();
        }

        static boolean word(char ch) {
            return Character.isJavaIdentifierPart(ch);
        }

        // Where the word [name] is, as a whole word at [d] braces deep, from [i] on: or -1
        static int next(String code, int[] depth, int i, int to, int d, String name) {
            while (true) {
                i = code.indexOf(name, i);
                if (i < 0 || i >= to) return -1;
                boolean whole = (i == 0 || !word(code.charAt(i - 1))) && (i + name.length() >= code.length() || !word(code.charAt(i + name.length())));
                if (whole && depth[i] == d) return i;
                i += name.length();
            }
        }

        static char before(String code, int i) {
            i--;
            while (i >= 0 && Character.isWhitespace(code.charAt(i))) i--;
            return i < 0 ? '\n' : code.charAt(i);
        }

        static String wordBefore(String code, int i) {
            i--;
            while (i >= 0 && Character.isWhitespace(code.charAt(i))) i--;
            int end = i + 1;
            while (i >= 0 && word(code.charAt(i))) i--;
            return code.substring(i + 1, end);
        }

        static int after(String code, int i) {
            while (i < code.length() && Character.isWhitespace(code.charAt(i))) i++;
            return i;
        }

        static int declaration(String code, int[] depth, int from, int to, int d, String name) {
            for (int i = next(code, depth, from, to, d, name); i >= 0; i = next(code, depth, i + 1, to, d, name)) {
                String w = wordBefore(code, i);
                if (w.equals("class") || w.equals("interface") || w.equals("enum") || w.equals("record")) return i;
            }
            return -1;
        }

        static int field(String code, int[] depth, int from, int to, int d, String name) {
            for (int i = next(code, depth, from, to, d, name); i >= 0; i = next(code, depth, i + 1, to, d, name)) {
                char b = before(code, i);
                int a = after(code, i + name.length());
                char n = a < code.length() ? code.charAt(a) : ';';
                // A field: String name = ...; or an enum's constant: { RED, GREEN(...), ... }
                if ((word(b) || b == '>' || b == ']') && (n == '=' || n == ';' || n == ',') && !wordBefore(code, i).equals("return")) return i;
                if ((b == '{' || b == ',' || b == ')' || b == ';') && (n == '(' || n == ',' || n == ';' || n == '{' || n == '}')) return i;
            }
            return -1;
        }

        // A method or constructor: the one whose parameters fit [target] best
        static int executable(String code, int[] depth, int from, int to, int d, String name, Executable target) {
            int best = -1, bestScore = -1;
            for (int i = next(code, depth, from, to, d, name); i >= 0; i = next(code, depth, i + 1, to, d, name)) {
                int open = after(code, i + name.length());
                if (open >= code.length() || code.charAt(open) != '(') continue;
                char b = before(code, i);
                String w = wordBefore(code, i);
                if (b == '.' || b == '=' || b == '(' || b == ',' || b == '?' || b == ':' || b == '!' || b == '+' || b == '-' ||
                    b == '*' || b == '/' || b == '&' || b == '|' || w.equals("new") || w.equals("return") || w.equals("throw")) continue;
                int end = open + 1, parens = 1;
                while (end < code.length() && parens > 0) {
                    char ch = code.charAt(end++);
                    if (ch == '(') parens++;
                    else if (ch == ')') parens--;
                }
                int score = 0;
                if (target != null) {
                    List<String> types = paramTypes(code.substring(open + 1, Math.max(open + 1, end - 1)));
                    Class<?>[] wanted = target.getParameterTypes();
                    if (types.size() != wanted.length) score = 0;
                    else {
                        score = 1;
                        for (int k = 0; k < wanted.length; k++) if (types.get(k).equals(simple(wanted[k]))) score++;
                    }
                }
                if (score > bestScore) {
                    best = i;
                    bestScore = score;
                }
            }
            return best;
        }

        static String simple(Class<?> c) {
            return c.isArray() ? simple(c.getComponentType()) + "[]" : c.getSimpleName();
        }

        // The simple names of a parameter list's types: (final Map<K, V> m, String... names) → [Map, String[]]
        static List<String> paramTypes(String list) {
            List<String> result = new ArrayList<>();
            if (list.isBlank()) return result;
            int angles = 0, start = 0;
            List<String> params = new ArrayList<>();
            for (int i = 0; i <= list.length(); i++) {
                char ch = i < list.length() ? list.charAt(i) : ',';
                if (ch == '<' || ch == '(') angles++;
                else if (ch == '>' || ch == ')') angles--;
                else if (ch == ',' && angles == 0) {
                    params.add(list.substring(start, i));
                    start = i + 1;
                }
            }
            for (String p : params) {
                String t = p.replaceAll("@[\\w.]+(\\([^)]*\\))?", " ").replaceAll("\\bfinal\\b", " ");
                StringBuilder b = new StringBuilder();
                int depth = 0;
                for (char ch : t.toCharArray()) {
                    if (ch == '<') depth++;
                    else if (ch == '>') depth--;
                    else if (depth == 0) b.append(ch);
                }
                t = b.toString().trim().replace("...", "[]").replaceAll("\\s*\\[\\s*]", "[]");
                // the type is what's before the name
                int space = t.lastIndexOf(' ');
                if (space >= 0) t = t.substring(0, space).trim();
                int dot = t.lastIndexOf('.');
                result.add((dot >= 0 ? t.substring(dot + 1) : t).replace(" ", ""));
            }
            return result;
        }

        static int[] position(String source, int index) {
            int line = 1, col = 1;
            for (int i = 0; i < index && i < source.length(); i++) {
                if (source.charAt(i) == '\n') {
                    line++;
                    col = 1;
                } else col++;
            }
            return new int[] { line, col };
        }
    }

    // A class's signatures as Java source, for classes without sources: like an IDE's decompiled view
    static class Stub {
        static String of(Class<?> c) {
            StringBuilder b = new StringBuilder();
            b.append("// Zyn couldn't find the source of ").append(c.getName()).append(", so these are its signatures\n\n");
            if (c.getPackageName().length() > 0) b.append("package ").append(c.getPackageName()).append(";\n\n");
            write(b, c, "");
            return b.toString();
        }

        static void write(StringBuilder b, Class<?> c, String indent) {
            String kind = c.isAnnotation() ? "@interface" : c.isInterface() ? "interface" : c.isEnum() ? "enum" : c.isRecord() ? "record" : "class";
            int mods = c.getModifiers() & (c.isInterface() ? ~(Modifier.ABSTRACT | Modifier.INTERFACE) : ~0);
            if (c.isEnum()) mods &= ~Modifier.FINAL;
            b.append(indent).append(modifiers(mods)).append(kind).append(' ').append(c.getSimpleName()).append(typeParams(c.getTypeParameters()));
            try {
                Type sup = c.getGenericSuperclass();
                if (sup != null && sup != Object.class && !c.isEnum() && !c.isRecord()) b.append(" extends ").append(name(sup));
                Type[] ifaces = c.getGenericInterfaces();
                if (ifaces.length > 0 && !c.isAnnotation()) {
                    b.append(c.isInterface() ? " extends " : " implements ");
                    for (int i = 0; i < ifaces.length; i++) b.append(i > 0 ? ", " : "").append(name(ifaces[i]));
                }
            } catch (LinkageError | TypeNotPresentException e) {
                // without its supertypes
            }
            b.append(" {\n");
            String in = indent + "    ";
            try {
                if (c.isEnum()) {
                    Object[] constants = c.getEnumConstants();
                    StringBuilder list = new StringBuilder();
                    for (Object o : constants == null ? new Object[0] : constants) list.append(list.length() > 0 ? ", " : "").append(((Enum<?>) o).name());
                    b.append(in).append(list).append(";\n\n");
                }
                for (Field f : c.getDeclaredFields()) {
                    if (!shown(f.getModifiers()) || f.isEnumConstant() || f.isSynthetic()) continue;
                    b.append(in).append(modifiers(f.getModifiers())).append(name(f.getGenericType())).append(' ').append(f.getName()).append(";\n");
                }
                // Reflection's order isn't the source's (or always the same): by name, then parameters
                List<Constructor<?>> constructors = new ArrayList<>(List.of(c.getDeclaredConstructors()));
                constructors.sort((x, y) -> descriptorParams(x.getParameterTypes()).compareTo(descriptorParams(y.getParameterTypes())));
                List<Method> methods = new ArrayList<>(List.of(c.getDeclaredMethods()));
                methods.sort((x, y) -> x.getName().equals(y.getName()) ? descriptor(x).compareTo(descriptor(y)) : x.getName().compareTo(y.getName()));
                for (Constructor<?> k : constructors) {
                    if (!shown(k.getModifiers()) || k.isSynthetic() || c.isEnum()) continue;
                    b.append('\n').append(in).append(modifiers(k.getModifiers())).append(typeParams(k.getTypeParameters()));
                    b.append(c.getSimpleName()).append(params(k)).append(" { /* compiled code */ }\n");
                }
                for (Method m : methods) {
                    if (!shown(m.getModifiers()) || m.isSynthetic() || m.isBridge()) continue;
                    int mm = m.getModifiers() & (c.isInterface() ? ~Modifier.ABSTRACT : ~0);
                    b.append('\n').append(in).append(modifiers(mm & ~Modifier.TRANSIENT)).append(m.isDefault() ? "default " : "");
                    String tp = typeParams(m.getTypeParameters());
                    b.append(tp.isEmpty() ? "" : tp + " ").append(name(m.getGenericReturnType())).append(' ').append(m.getName()).append(params(m));
                    b.append(Modifier.isAbstract(m.getModifiers()) || Modifier.isNative(m.getModifiers()) ? ";\n" : " { /* compiled code */ }\n");
                }
                List<Class<?>> nestedClasses = new ArrayList<>(List.of(c.getDeclaredClasses()));
                nestedClasses.sort((x, y) -> x.getName().compareTo(y.getName()));
                for (Class<?> nested : nestedClasses) {
                    if (!shown(nested.getModifiers())) continue;
                    b.append('\n');
                    write(b, nested, in);
                }
            } catch (LinkageError | TypeNotPresentException e) {
                b.append(in).append("// (some of it uses classes that aren't on the classpath)\n");
            }
            b.append(indent).append("}\n");
        }

        static boolean shown(int mods) {
            return Modifier.isPublic(mods) || Modifier.isProtected(mods);
        }

        static String modifiers(int mods) {
            String s = Modifier.toString(mods & ~Modifier.SYNCHRONIZED & ~Modifier.VOLATILE & ~Modifier.TRANSIENT & ~Modifier.NATIVE & ~Modifier.STRICT);
            return s.isEmpty() ? "" : s + " ";
        }

        static String typeParams(TypeVariable<?>[] vars) {
            if (vars.length == 0) return "";
            StringBuilder b = new StringBuilder("<");
            for (int i = 0; i < vars.length; i++) {
                b.append(i > 0 ? ", " : "").append(vars[i].getName());
                Type[] bounds = vars[i].getBounds();
                if (bounds.length > 0 && bounds[0] != Object.class) {
                    b.append(" extends ");
                    for (int k = 0; k < bounds.length; k++) b.append(k > 0 ? " & " : "").append(name(bounds[k]));
                }
            }
            return b.append("> ").toString();
        }

        static String params(Executable e) {
            Type[] types = e.getGenericParameterTypes();
            java.lang.reflect.Parameter[] ps = e.getParameters();
            // An inner class's constructor also takes its outer object first
            int skip = ps.length - types.length;
            StringBuilder b = new StringBuilder("(");
            for (int i = 0; i < types.length; i++) {
                String t = name(types[i]);
                if (e.isVarArgs() && i == types.length - 1 && t.endsWith("[]")) t = t.substring(0, t.length() - 2) + "...";
                b.append(i > 0 ? ", " : "").append(t).append(' ').append(ps[i + skip].getName());
            }
            return b.append(')').toString();
        }

        static String name(Type t) {
            if (t instanceof Class<?> k) return k.isArray() ? name(k.getComponentType()) + "[]" : k.getName().replace('$', '.').replaceFirst("^java\\.lang\\.(?=[A-Z][^.]*$)", "");
            if (t instanceof ParameterizedType p) {
                StringBuilder b = new StringBuilder(name(p.getRawType())).append('<');
                Type[] args = p.getActualTypeArguments();
                for (int i = 0; i < args.length; i++) b.append(i > 0 ? ", " : "").append(name(args[i]));
                return b.append('>').toString();
            }
            if (t instanceof GenericArrayType g) return name(g.getGenericComponentType()) + "[]";
            if (t instanceof WildcardType w) {
                if (w.getLowerBounds().length > 0) return "? super " + name(w.getLowerBounds()[0]);
                Type[] upper = w.getUpperBounds();
                return upper.length == 0 || upper[0] == Object.class ? "?" : "? extends " + name(upper[0]);
            }
            return t.getTypeName();
        }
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
