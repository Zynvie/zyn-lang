package zyn.runtime;

import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/**
 * The runtime support for compiled Zyn programs: printing, arithmetic with Zyn's rules, and
 * starting a program. Written in plain Java so compiled programs need nothing else.
 */
public final class Zyn {
    private Zyn() {}

    private static final PrintStream STDOUT = new PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true, StandardCharsets.UTF_8);

    /** Where print and println write. Tests replace it to capture the output. */
    public static Consumer<String> output = text -> {
        STDOUT.print(text);
        STDOUT.flush();
    };

    /** Where readLine and readInput read. Tests replace it to give a program input. */
    public static java.io.InputStream input = System.in;

    // ---- Printing ----------------------------------------------------------

    public static void print(String text) { output.accept(text); }
    /** Shows what was printed so far, before the program stops. */
    public static void flush() { STDOUT.flush(); }
    public static void println(String text) { output.accept(text + "\n"); }
    public static void println() { output.accept("\n"); }

    /** How values print, matching the interpreter: lists as [1, 2], maps as [a: 1] (or [:] when empty). */
    public static String str(Object value) {
        if (value == null) return "null";
        if (value instanceof java.util.List<?> list) {
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(str(list.get(i)));
            }
            return sb.append("]").toString();
        }
        if (value instanceof java.util.Set<?> set) {
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            for (Object x : set) {
                if (!first) sb.append(", ");
                first = false;
                sb.append(str(x));
            }
            return sb.append("]").toString();
        }
        if (value instanceof java.util.Map<?, ?> map) {
            if (map.isEmpty()) return "[:]";
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            for (var e : map.entrySet()) {
                if (!first) sb.append(", ");
                first = false;
                sb.append(str(e.getKey())).append(": ").append(str(e.getValue()));
            }
            return sb.append("]").toString();
        }
        if (value.getClass().isArray()) {
            // A Java array (Array<T>, ByteArray, ...): like a list
            int n = java.lang.reflect.Array.getLength(value);
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < n; i++) {
                if (i > 0) sb.append(", ");
                sb.append(str(javaValue(java.lang.reflect.Array.get(value, i))));
            }
            return sb.append("]").toString();
        }
        return value.toString();
    }
    public static String str(long value) { return Long.toString(value); }
    public static String str(double value) { return Double.toString(value); }
    public static String str(boolean value) { return Boolean.toString(value); }
    public static String str(char value) { return Character.toString(value); }

    // ---- Int arithmetic: overflow and division by zero are errors -----------

    public static long add(long a, long b) {
        try { return Math.addExact(a, b); } catch (ArithmeticException e) { throw overflow(); }
    }
    public static long sub(long a, long b) {
        try { return Math.subtractExact(a, b); } catch (ArithmeticException e) { throw overflow(); }
    }
    public static long mul(long a, long b) {
        try { return Math.multiplyExact(a, b); } catch (ArithmeticException e) { throw overflow(); }
    }
    public static long div(long a, long b) {
        if (b == 0) throw new ZynException("Division by zero");
        return a / b;
    }
    public static long rem(long a, long b) {
        if (b == 0) throw new ZynException("Division by zero");
        return a % b;
    }
    public static long neg(long a) {
        try { return Math.negateExact(a); } catch (ArithmeticException e) { throw overflow(); }
    }
    // Shifts: by 64 or more gives 0 (-1 for shr of a negative number), the same on every backend
    public static long shl(long a, long n) { return n >= 64 ? 0 : a << shift(n); }
    public static long shr(long a, long n) { return n >= 64 ? (a < 0 ? -1 : 0) : a >> shift(n); }
    public static long ushr(long a, long n) { return n >= 64 ? 0 : a >>> shift(n); }
    private static int shift(long n) {
        if (n < 0) throw new ZynException("Can't shift by a negative number of bits (" + n + ")");
        return (int) n;
    }
    private static ZynException overflow() { return new ZynException("Int overflow: the result is too large"); }

    // ---- Comparing ----------------------------------------------------------

    /** == for any two values. Numbers compare by value, so 1 == 1.0, like the interpreter. */
    public static boolean eq(Object a, Object b) {
        if (a instanceof Number x && b instanceof Number y && (a instanceof Double || b instanceof Double)) {
            return x.doubleValue() == y.doubleValue();
        }
        return java.util.Objects.equals(a, b);
    }

    /** Compares numbers, strings, chars and bools: used by sorting, min and max. */
    @SuppressWarnings("unchecked")
    public static int compare(Object a, Object b) {
        if (a instanceof Long x && b instanceof Long y) return Long.compare(x, y);
        if (a instanceof Number x && b instanceof Number y) return Double.compare(x.doubleValue(), y.doubleValue());
        if (a instanceof Comparable && a.getClass() == b.getClass()) return ((Comparable<Object>) a).compareTo(b);
        throw new ZynException("Cannot compare " + typeName(a) + " and " + typeName(b));
    }

    public static String typeName(Object v) {
        if (v == null) return "Null";
        if (v instanceof Long) return "Int";
        if (v instanceof Double) return "Float";
        if (v instanceof Boolean) return "Bool";
        if (v instanceof String) return "String";
        if (v instanceof Character) return "Char";
        if (v instanceof java.util.List) return "List";
        if (v instanceof java.util.Map) return "Map";
        if (v instanceof java.util.Set) return "Set";
        if (v instanceof Range) return "Range";
        if (v instanceof Bytes) return "Bytes";
        // Point, also for the Point another file declares (its name is Point@grid)
        if (v instanceof Record r) return r.shape.typeName.split("@")[0];
        return v.getClass().getSimpleName();
    }

    // ---- match and is ----------------------------------------------------------

    /** For range patterns like 0..<13 or 'a'..'z': false (not an error) when the value isn't comparable. */
    public static boolean inRange(Object v, Object start, Object end, boolean inclusive) {
        boolean comparable = (v instanceof Number && start instanceof Number) || (v instanceof Character && start instanceof Character);
        if (!comparable) return false;
        if (compare(v, start) < 0) return false;
        int c = compare(v, end);
        return inclusive ? c <= 0 : c < 0;
    }

    /** `value is Int`, `value is String?`, `value is User`, ... by Zyn type name. */
    // `value as T`: the value if it's a T; otherwise null for `as?`, or an error
    public static Object castType(Object v, String type, boolean nullable, boolean safe, String shown) {
        if (isType(v, type, nullable)) return v;
        return castFailed(v, safe, shown);
    }

    public static Object castClass(Object v, Class<?> c, boolean nullable, boolean safe, String shown) {
        if (v == null ? nullable : c.isInstance(v)) return v;
        return castFailed(v, safe, shown);
    }

    private static Object castFailed(Object v, boolean safe, String shown) {
        if (safe) return null;
        throw new ZynException("Can't cast " + (v == null ? "null" : typeName(v)) + " to " + shown);
    }

    public static boolean isType(Object v, String type, boolean nullable) {
        if (v == null) return nullable;
        return switch (type) {
            case "Any" -> true;
            case "Int" -> v instanceof Long;
            case "Float" -> v instanceof Double;
            case "Bool" -> v instanceof Boolean;
            case "Char" -> v instanceof Character;
            case "String" -> v instanceof String;
            case "Unit" -> v == Unit.INSTANCE;
            case "List" -> v instanceof java.util.List;
            case "MutableList" -> v instanceof java.util.ArrayList;
            case "Map" -> v instanceof java.util.Map;
            case "MutableMap" -> v instanceof java.util.LinkedHashMap;
            case "Set" -> v instanceof java.util.Set;
            case "MutableSet" -> v instanceof java.util.LinkedHashSet;
            case "Range" -> v instanceof Range;
            case "Bytes" -> v instanceof Bytes;
            default -> v instanceof Record r && r.shape.typeName.equals(type);
        };
    }

    public static boolean hasShape(Object v, RecordShape shape) {
        return v instanceof Record r && r.shape == shape;
    }

    // ---- Creating collections and ranges --------------------------------------

    /** A read-only list, for list literals like [1, 2, 3]. */
    public static java.util.List<Object> list(Object[] items) {
        return java.util.Collections.unmodifiableList(new java.util.ArrayList<>(java.util.Arrays.asList(items)));
    }

    /** A read-only map, for map literals. [keysAndValues] alternates key, value, key, value... */
    public static java.util.Map<Object, Object> map(Object[] keysAndValues) {
        var map = new java.util.LinkedHashMap<Object, Object>();
        for (int i = 0; i < keysAndValues.length; i += 2) map.put(keysAndValues[i], keysAndValues[i + 1]);
        return java.util.Collections.unmodifiableMap(map);
    }

    /** [1, 2] + [3] */
    public static java.util.List<Object> concat(Object a, Object b) {
        var result = new java.util.ArrayList<Object>((java.util.List<?>) a);
        result.addAll((java.util.List<?>) b);
        return java.util.Collections.unmodifiableList(result);
    }

    public static Range range(long start, long end, boolean inclusive) {
        return new Range(start, inclusive ? end : sub(end, 1), 1);
    }

    // ---- Indexing ---------------------------------------------------------

    public static Object listGet(Object list, long index) {
        var l = (java.util.List<?>) list;
        return l.get(checkIndex(l, index));
    }

    @SuppressWarnings("unchecked")
    public static void listSet(Object list, long index, Object value) {
        var l = (java.util.List<Object>) list;
        l.set(checkIndex(l, index), value);
    }

    public static int checkIndex(java.util.List<?> list, long index) {
        if (index < 0 || index >= list.size()) {
            throw new ZynException("Index " + index + " is out of bounds for a List of size " + list.size());
        }
        return (int) index;
    }

    public static char charAt(String s, long index) {
        if (index < 0 || index >= s.length()) {
            throw new ZynException("Index " + index + " is out of bounds for a String of length " + s.length());
        }
        return s.charAt((int) index);
    }

    /** A missing key gives null. */
    public static Object mapGet(Object map, Object key) { return ((java.util.Map<?, ?>) map).get(key); }

    @SuppressWarnings("unchecked")
    public static void mapPut(Object map, Object key, Object value) { ((java.util.Map<Object, Object>) map).put(key, value); }

    /** For `map[key] += 1`: the current value, which must exist. */
    public static Object mapGetExisting(Object map, Object key) {
        Object v = ((java.util.Map<?, ?>) map).get(key);
        if (v == null) throw new ZynException("Key " + str(key) + " is not in the map");
        return v;
    }

    // ---- Properties ---------------------------------------------------------

    public static long size(Object collection) {
        if (collection instanceof java.util.Map<?, ?> m) return m.size();
        return ((java.util.Collection<?>) collection).size();
    }

    public static Range indices(Object listOrString) {
        long n = listOrString instanceof String s ? s.length() : ((java.util.List<?>) listOrString).size();
        return new Range(0, n - 1, 1);
    }

    public static java.util.List<Object> keys(Object map) {
        return java.util.Collections.unmodifiableList(new java.util.ArrayList<>(((java.util.Map<?, ?>) map).keySet()));
    }

    public static java.util.List<Object> values(Object map) {
        return java.util.Collections.unmodifiableList(new java.util.ArrayList<>(((java.util.Map<?, ?>) map).values()));
    }

    // ---- Loops ----------------------------------------------------------------

    /**
     * What a for loop goes through: list items (a copy, so changing the list in the loop is safe),
     * range numbers, string characters, or map entries.
     */
    public static java.util.Iterator<?> iterator(Object value) {
        if (value instanceof java.util.List<?> l) return new java.util.ArrayList<>(l).iterator();
        if (value instanceof Range r) return r.iterator();
        if (value instanceof String s) return s.chars().mapToObj(c -> (Object) (char) c).iterator();
        if (value instanceof java.util.Map<?, ?> m) return new java.util.ArrayList<>(m.entrySet()).iterator();
        if (value instanceof java.util.Set<?> s) return new java.util.ArrayList<>(s).iterator();
        if (value != null && value.getClass().isArray()) return ((java.util.List<?>) arrayToList(value)).iterator();
        throw new ZynException("Cannot loop over a " + typeName(value));
    }

    // ---- Java interop ----------------------------------------------------------

    /** Zyn's 64-bit Int, passed where Java wants an int. */
    public static int javaInt(long n) {
        if (n < Integer.MIN_VALUE || n > Integer.MAX_VALUE) throw new ZynException(n + " is too big for a Java int");
        return (int) n;
    }

    public static short javaShort(long n) {
        if (n < Short.MIN_VALUE || n > Short.MAX_VALUE) throw new ZynException(n + " is too big for a Java short");
        return (short) n;
    }

    public static byte javaByte(long n) {
        if (n < Byte.MIN_VALUE || n > Byte.MAX_VALUE) throw new ZynException(n + " is too big for a Java byte");
        return (byte) n;
    }

    /** A value from Java, as Zyn sees it: Integer → Long, Float → Double, arrays → lists. */
    public static Object fromJava(Object value) {
        if (value instanceof Integer || value instanceof Short || value instanceof Byte) return ((Number) value).longValue();
        if (value instanceof Float f) return f.doubleValue();
        if (value != null && value.getClass().isArray()) {
            int n = java.lang.reflect.Array.getLength(value);
            java.util.ArrayList<Object> list = new java.util.ArrayList<>(n);
            for (int i = 0; i < n; i++) list.add(fromJava(java.lang.reflect.Array.get(value, i)));
            return list;
        }
        return value;
    }

    /** A Zyn value, as Java wants it for [type]: Long → Integer for an Integer, a list → an array, ... */
    public static Object toJava(Object value, Class<?> type) {
        if (value == null) return null;
        if (type == int.class || type == Integer.class) return javaInt(((Number) value).longValue());
        if (type == long.class || type == Long.class) return ((Number) value).longValue();
        if (type == short.class || type == Short.class) return javaShort(((Number) value).longValue());
        if (type == byte.class || type == Byte.class) return javaByte(((Number) value).longValue());
        if (type == double.class || type == Double.class) return ((Number) value).doubleValue();
        if (type == float.class || type == Float.class) return ((Number) value).floatValue();
        if (type.isArray() && value instanceof java.util.List<?> list) {
            Class<?> component = type.getComponentType();
            Object array = java.lang.reflect.Array.newInstance(component, list.size());
            for (int i = 0; i < list.size(); i++) java.lang.reflect.Array.set(array, i, toJava(list.get(i), component));
            return array;
        }
        return value;
    }

    // ---- Java arrays, which compiled programs use as they are: Array<T>, ByteArray, ... ----

    /** A Java value as a Zyn value, like fromJava, but arrays stay arrays. */
    public static Object javaValue(Object value) {
        if (value instanceof Integer || value instanceof Short || value instanceof Byte) return ((Number) value).longValue();
        if (value instanceof Float f) return f.doubleValue();
        return value;
    }

    public static long arraySize(Object array) {
        return java.lang.reflect.Array.getLength(array);
    }

    private static int checkArrayIndex(Object array, long index) {
        int n = java.lang.reflect.Array.getLength(array);
        if (index < 0 || index >= n) {
            throw new ZynException("Index " + index + " is out of bounds for an array of size " + n);
        }
        return (int) index;
    }

    /** array[index]. [nullable]: the item's Zyn type allows null (else a null item is an error). */
    public static Object arrayGet(Object array, long index, boolean nullable) {
        Object item = javaValue(java.lang.reflect.Array.get(array, checkArrayIndex(array, index)));
        if (item == null && !nullable) {
            throw new ZynException("Item " + index + " of the array is null. If it can be, use it where null is allowed, like: let x: Thing? = items[i]");
        }
        return item;
    }

    /** array[index] = value: an Int is checked to fit a byte[], int[], ... */
    public static void arraySet(Object array, long index, Object value) {
        int i = checkArrayIndex(array, index);
        java.lang.reflect.Array.set(array, i, toJava(value, array.getClass().getComponentType()));
    }

    /** A new array of [size] zeros (or nulls) of the class [component]. */
    public static Object newArray(Class<?> component, long size) {
        if (size < 0 || size > Integer.MAX_VALUE - 8) {
            throw new ZynException("An array can't have " + size + " items");
        }
        return java.lang.reflect.Array.newInstance(component, (int) size);
    }

    /** array.toList(): a new Zyn list with the array's items. */
    public static Object arrayToList(Object array) {
        int n = java.lang.reflect.Array.getLength(array);
        java.util.ArrayList<Object> list = new java.util.ArrayList<>(n);
        for (int i = 0; i < n; i++) list.add(javaValue(java.lang.reflect.Array.get(array, i)));
        return list;
    }

    /** list.toArray(): a new array of the class [component] with the list's items. */
    public static Object listToArray(Object list, Class<?> component) {
        java.util.List<?> l = (java.util.List<?>) list;
        Object array = java.lang.reflect.Array.newInstance(component, l.size());
        for (int i = 0; i < l.size(); i++) java.lang.reflect.Array.set(array, i, toJava(l.get(i), component));
        return array;
    }

    /** Java results aren't null unless Java says so (@Nullable): checked as they arrive. */
    public static Object notNull(Object value, String what) {
        if (value == null) throw new ZynException(what + " returned null. If it can, use it where null is allowed, like: let x: Thing? = ...");
        return value;
    }

    /**
     * A Zyn function where Java wants an interface with one method, like Runnable or Comparator:
     * an object of that interface whose method calls the function.
     */
    public static Object sam(Class<?> iface, Fn fn) {
        return sam(iface, fn, false);
    }

    /** The same, where [keepArrays] says arrays Java passes stay arrays (for compiled programs). */
    public static Object sam(Class<?> iface, Fn fn, boolean keepArrays) {
        return java.lang.reflect.Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface}, (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) {
                switch (method.getName()) {
                    case "equals": return proxy == args[0];
                    case "hashCode": return System.identityHashCode(proxy);
                    default: return fn.toString();
                }
            }
            if (method.isDefault()) return java.lang.reflect.InvocationHandler.invokeDefault(proxy, method, args);
            Object[] in = args == null ? new Object[0] : args;
            for (int i = 0; i < in.length; i++) in[i] = keepArrays ? javaValue(in[i]) : fromJava(in[i]);
            Object result = switch (in.length) {
                case 0 -> fn.call0();
                case 1 -> fn.call1(in[0]);
                case 2 -> fn.call2(in[0], in[1]);
                case 3 -> fn.call3(in[0], in[1], in[2]);
                default -> fn.callN(in);
            };
            Class<?> ret = method.getReturnType();
            if (ret == void.class) return null;
            if (ret == boolean.class || ret == char.class) return result;
            return toJava(result, ret);
        });
    }

    // ---- Starting a program --------------------------------------------------

    /**
     * Runs a compiled program's `zyn$run` method on a thread with a big stack, and turns errors
     * into Zyn-style messages and exit codes. Used by the generated `main(String[])`.
     */
    /** The program's command-line arguments, for args() and fn main(args: List<String>). */
    public static String[] args = new String[0];

    /** The arguments as a Zyn list (read-only). */
    public static java.util.List<Object> argsList() {
        return list(args.clone());
    }

    /** Like start(Class), with the command-line arguments: the generated main(String[]) calls this. */
    public static void start(Class<?> program, String[] commandLine) {
        args = commandLine;
        start(program);
    }

    public static void start(Class<?> program) {
        int[] exitCode = {0};
        Thread thread = new Thread(null, () -> exitCode[0] = run(program, System.err), "zyn-main", 1L << 30);
        thread.start();
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        STDOUT.flush();
        if (exitCode[0] != 0) System.exit(exitCode[0]);
    }

    /** Runs a program and returns its exit code: 0, or 70 for a runtime error. */
    public static int run(Class<?> program, PrintStream errors) {
        try {
            program.getMethod("zyn$run").invoke(null);
            return Std.waitForTasks(0, errors);
        } catch (InvocationTargetException wrapped) {
            Throwable e = wrapped.getCause();
            if (e instanceof ZynExit exit) return exit.code;
            errors.println(describe(e));
            return 70;
        } catch (ReflectiveOperationException e) {
            errors.println("Internal error in Zyn: " + e);
            return 71;
        }
    }

    /**
     * Runs a compiled program's tests (for `zyn test`) and returns the exit code: 0 if they all pass,
     * 1 if any fail, 70 if setting up fails. Prints like the interpreter's test runner.
     */
    public static int runTests(Class<?> program, String file, PrintStream errors) {
        String[] names;
        try {
            program.getMethod("zyn$testInit").invoke(null);
            names = (String[]) program.getMethod("zyn$testNames").invoke(null);
        } catch (InvocationTargetException wrapped) {
            errors.println(describe(wrapped.getCause()));
            return 70;
        } catch (ReflectiveOperationException e) {
            errors.println("Internal error in Zyn: " + e);
            return 71;
        }
        String[] failures = new String[names.length];
        // beforeEach runs as part of each test; afterEach runs after it whatever happened
        java.lang.reflect.Method before = hook(program, "zyn$beforeEach");
        java.lang.reflect.Method after = hook(program, "zyn$afterEach");
        for (int i = 0; i < names.length; i++) {
            try {
                if (before != null) before.invoke(null);
                program.getMethod("test$" + i).invoke(null);
            } catch (InvocationTargetException wrapped) {
                failures[i] = describe(wrapped.getCause());
            } catch (ReflectiveOperationException e) {
                errors.println("Internal error in Zyn: " + e);
                return 71;
            }
            if (after != null) {
                try {
                    after.invoke(null);
                } catch (InvocationTargetException wrapped) {
                    if (failures[i] == null) failures[i] = describe(wrapped.getCause());
                } catch (ReflectiveOperationException e) {
                    errors.println("Internal error in Zyn: " + e);
                    return 71;
                }
            }
        }
        if (names.length == 0) {
            print("No tests in " + file + ". Add some with: test \"name\" { ... }\n");
            return 0;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("Running ").append(names.length).append(names.length == 1 ? " test" : " tests").append(" in ").append(file).append("\n");
        int failed = 0;
        for (int i = 0; i < names.length; i++) {
            if (failures[i] == null) {
                sb.append("  \u2713 ").append(names[i]).append("\n");
            } else {
                failed++;
                sb.append("  \u2717 ").append(names[i]).append("\n");
                for (String line : failures[i].split("\n")) sb.append("      ").append(line).append("\n");
            }
        }
        sb.append("\n").append(names.length - failed).append(" passed, ").append(failed).append(" failed\n");
        print(sb.toString());
        return Std.waitForTasks(failed == 0 ? 0 : 1, errors);
    }

    private static java.lang.reflect.Method hook(Class<?> program, String name) {
        try {
            return program.getMethod(name);
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    /** Runs a compiled program's tests: java zyn.runtime.Zyn --test HelloZyn hello.zyn (zyn test --jvm). */
    public static void main(String[] commandLine) throws InterruptedException {
        if (commandLine.length != 3 || !commandLine[0].equals("--test")) {
            System.err.println("Usage: java zyn.runtime.Zyn --test CLASS FILE");
            System.exit(64);
        }
        Class<?> program;
        try {
            program = Class.forName(commandLine[1]);
        } catch (ClassNotFoundException e) {
            System.err.println("Internal error in Zyn: no class " + commandLine[1]);
            System.exit(71);
            return;
        }
        int[] exitCode = {0};
        Thread thread = new Thread(null, () -> exitCode[0] = runTests(program, commandLine[2], System.err), "zyn-main", 1L << 30);
        thread.start();
        thread.join();
        STDOUT.flush();
        System.exit(exitCode[0]);
    }

    /**
     * Throws [e] on unchanged. Generated Java calls Java methods that declare checked exceptions in a try that
     * does this, since Zyn doesn't make callers catch them: throw zyn.runtime.Zyn.sneaky(e).
     */
    public static RuntimeException sneaky(Throwable e) {
        throw Zyn.<RuntimeException>rethrow(e);
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> T rethrow(Throwable e) throws T {
        throw (T) e;
    }

    /** "Runtime error: Division by zero\n  --> bench.zyn:5" using the Zyn line from the stack trace. */
    public static String describe(Throwable e) {
        String message;
        if (e instanceof ZynException z) message = z.kind + ": " + z.getMessage();
        else if (e instanceof ZynExit x) message = "Runtime error: exit(" + x.code + ") was called in a test";
        else if (e instanceof StackOverflowError) message = "Runtime error: Stack overflow. Is there a recursion without an end?";
        else message = "Runtime error: " + e;
        if (e instanceof ZynException z && z.location != null) {
            int colon = z.location.lastIndexOf(':');
            String code = colon < 0 ? null : codeLine(z.location.substring(0, colon), Integer.parseInt(z.location.substring(colon + 1)));
            return message + "\n  --> " + z.location + (code == null ? "" : "\n" + code);
        }
        for (StackTraceElement frame : e.getStackTrace()) {
            String file = frame.getFileName();
            if (file != null && file.endsWith(".zyn") && frame.getLineNumber() > 0) {
                String location = message + "\n  --> " + file + ":" + frame.getLineNumber();
                String code = codeLine(file, frame.getLineNumber());
                return code == null ? location : location + "\n" + code;
            }
        }
        return message;
    }

    /**
     * The line of code at a location, as zyn shows it under the location, when the sources are known: zyn runs
     * programs with zyn.sources (where imports start), zyn.mainName and zyn.mainPath (the main file).
     */
    private static String codeLine(String file, int line) {
        String root = System.getProperty("zyn.sources");
        String path = file.equals(System.getProperty("zyn.mainName")) ? System.getProperty("zyn.mainPath") : root == null ? null : root + "/" + file;
        // A Zyn library's file, like "textutils/strings.zyn", is in that library's folder (zyn.libraries:
        // name=folder entries, separated by |)
        String libraries = System.getProperty("zyn.libraries");
        int slash = file.indexOf('/');
        if (libraries != null && slash > 0) {
            for (String entry : libraries.split("\\|")) {
                int equals = entry.indexOf('=');
                if (equals > 0 && entry.substring(0, equals).equals(file.substring(0, slash))) path = entry.substring(equals + 1) + file.substring(slash);
            }
        }
        if (path == null) return null;
        try {
            java.util.List<String> lines = java.nio.file.Files.readAllLines(java.nio.file.Path.of(path), StandardCharsets.UTF_8);
            if (line > lines.size()) return null;
            String n = String.valueOf(line);
            return "  " + " ".repeat(n.length()) + " |\n  " + n + " | " + lines.get(line - 1);
        } catch (Exception e) {
            return null;
        }
    }
}
