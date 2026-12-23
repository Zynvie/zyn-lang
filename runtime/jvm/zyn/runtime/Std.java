package zyn.runtime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * The standard library for compiled programs. It mirrors the interpreter (compiler/src/interp/), and
 * must give the same results and error messages.
 *
 * Names follow a pattern the compiler works out from each built-in signature:
 *   fn_NAME       a plain function, like listOf
 *   seq_NAME      on Iterable (List or Range), like take
 *   list_NAME     on List / MutableList
 *   map_NAME      on Map / MutableMap
 *   range_, string_, char_, int_, float_, bool_   on those types
 * Generic values are Objects; Int, Float, Bool and Char are long, double, boolean and char.
 */
@SuppressWarnings({"unchecked", "unused"})
public final class Std {
    private Std() {}

    // ---- Helpers ----------------------------------------------------------------

    private static List<Object> items(Object seq) {
        if (seq instanceof List<?> l) return (List<Object>) l;
        List<Object> result = new ArrayList<>();
        for (Object x : (Iterable<?>) seq) result.add(x);
        return result;
    }

    private static List<Object> readOnly(List<Object> items) { return Collections.unmodifiableList(items); }

    private static void requireNotEmpty(List<?> items, String name) {
        if (items.isEmpty()) throw new ZynException("'" + name + "' was called on an empty list");
    }

    private static int count(long n, String name) {
        if (n < 0) throw new ZynException("'" + name + "' needs a count of 0 or more, but got " + n);
        return (int) Math.min(n, Integer.MAX_VALUE);
    }

    private static double num(Object v) { return ((Number) v).doubleValue(); }

    // ---- Plain functions --------------------------------------------------------------

    public static void fn_panic(String message) { throw new ZynException("Panic", message); }

    /** A where condition failed: [at] ("file.zyn:12:5") is where the value came from, which is where the error is. */
    public static void fn___whereFailed(String message, String at) {
        ZynException e = new ZynException("Runtime error", message);
        int colon = at.lastIndexOf(':');
        e.location = colon < 0 ? at : at.substring(0, colon);
        throw e;
    }

    public static void fn_assert(boolean condition) {
        if (!condition) throw new ZynException("Assertion failed", "the condition was false");
    }

    public static void fn_assert(boolean condition, String message) {
        if (!condition) throw new ZynException("Assertion failed", message);
    }

    public static void fn_assertEq(Object actual, Object expected) {
        if (!Zyn.eq(actual, expected)) {
            throw new ZynException("Assertion failed", "expected " + quoted(expected) + ", but got " + quoted(actual));
        }
    }

    private static String quoted(Object v) { return v instanceof String s ? "\"" + s + "\"" : Zyn.str(v); }

    public static Object fn_listOf(Object[] items) { return Zyn.list(items); }
    public static Object fn_args() { return Zyn.argsList(); }
    public static Object fn_mutableListOf(Object[] items) { return new ArrayList<>(java.util.Arrays.asList(items)); }
    public static Object fn_mutableMapOf() { return new LinkedHashMap<>(); }
    public static Object fn_setOf(Object[] items) { return Collections.unmodifiableSet(new LinkedHashSet<>(java.util.Arrays.asList(items))); }
    public static Object fn_mutableSetOf(Object[] items) { return new LinkedHashSet<>(java.util.Arrays.asList(items)); }

    public static double fn_sqrt(Object x) { return Math.sqrt(num(x)); }
    public static double fn_pow(Object base, Object exponent) { return Math.pow(num(base), num(exponent)); }
    public static double fn_sin(Object x) { return Math.sin(num(x)); }
    public static double fn_cos(Object x) { return Math.cos(num(x)); }
    public static double fn_tan(Object x) { return Math.tan(num(x)); }
    public static double fn_asin(Object x) { return Math.asin(num(x)); }
    public static double fn_acos(Object x) { return Math.acos(num(x)); }
    public static double fn_atan(Object x) { return Math.atan(num(x)); }
    public static double fn_log(Object x) { return Math.log(num(x)); }
    public static double fn_log10(Object x) { return Math.log10(num(x)); }
    public static double fn_exp(Object x) { return Math.exp(num(x)); }
    public static double fn_atan2(Object y, Object x) { return Math.atan2(num(y), num(x)); }

    public static Object fn_abs(Object x) {
        if (x instanceof Long n) {
            if (n == Long.MIN_VALUE) throw new ZynException("Int overflow");
            return Math.abs(n);
        }
        return Math.abs(num(x));
    }

    public static long fn_floor(Object x) { return (long) Math.floor(num(x)); }
    public static long fn_ceil(Object x) { return (long) Math.ceil(num(x)); }
    public static long fn_round(Object x) { return Math.round(num(x)); }
    public static Object fn_minOf(Object a, Object b) { return Zyn.compare(b, a) < 0 ? b : a; }
    public static Object fn_maxOf(Object a, Object b) { return Zyn.compare(b, a) > 0 ? b : a; }

    // ---- Lists and ranges (Iterable) ----------------------------------------------------

    public static long seq_count(Object seq) { return items(seq).size(); }
    public static boolean seq_any(Object seq) { return !items(seq).isEmpty(); }
    public static boolean seq_none(Object seq) { return items(seq).isEmpty(); }
    public static boolean seq_isEmpty(Object seq) { return items(seq).isEmpty(); }
    public static boolean seq_isNotEmpty(Object seq) { return !items(seq).isEmpty(); }

    public static Object seq_first(Object seq) {
        List<Object> l = items(seq);
        requireNotEmpty(l, "first");
        return l.get(0);
    }

    public static Object seq_last(Object seq) {
        List<Object> l = items(seq);
        requireNotEmpty(l, "last");
        return l.get(l.size() - 1);
    }

    public static Object seq_firstOrNull(Object seq) {
        List<Object> l = items(seq);
        return l.isEmpty() ? null : l.get(0);
    }

    public static Object seq_lastOrNull(Object seq) {
        List<Object> l = items(seq);
        return l.isEmpty() ? null : l.get(l.size() - 1);
    }

    public static Object seq_sum(Object seq) {
        List<Object> l = items(seq);
        boolean allInts = l.stream().allMatch(x -> x instanceof Long);
        if (allInts) {
            long total = 0;
            for (Object x : l) {
                try {
                    total = Math.addExact(total, (Long) x);
                } catch (ArithmeticException e) {
                    throw new ZynException("Int overflow in sum");
                }
            }
            return total;
        }
        double total = 0;
        for (Object x : l) total += num(x);
        return total;
    }

    public static double seq_average(Object seq) {
        List<Object> l = items(seq);
        requireNotEmpty(l, "average");
        double total = 0;
        for (Object x : l) total += num(x);
        return total / l.size();
    }

    public static Object seq_min(Object seq) {
        List<Object> l = items(seq);
        requireNotEmpty(l, "min");
        return seq_minOrNull(l);
    }

    public static Object seq_max(Object seq) {
        List<Object> l = items(seq);
        requireNotEmpty(l, "max");
        return seq_maxOrNull(l);
    }

    public static Object seq_minOrNull(Object seq) {
        Object best = null;
        boolean first = true;
        for (Object x : items(seq)) {
            if (first || Zyn.compare(x, best) < 0) best = x;
            first = false;
        }
        return best;
    }

    public static Object seq_maxOrNull(Object seq) {
        Object best = null;
        boolean first = true;
        for (Object x : items(seq)) {
            if (first || Zyn.compare(x, best) > 0) best = x;
            first = false;
        }
        return best;
    }

    public static Object seq_sorted(Object seq) {
        List<Object> copy = new ArrayList<>(items(seq));
        copy.sort(Zyn::compare);
        return readOnly(copy);
    }

    public static Object seq_sortedDescending(Object seq) {
        List<Object> copy = new ArrayList<>(items(seq));
        copy.sort((a, b) -> Zyn.compare(b, a));
        return readOnly(copy);
    }

    public static Object seq_take(Object seq, long n) {
        List<Object> l = items(seq);
        return readOnly(new ArrayList<>(l.subList(0, Math.min(count(n, "take"), l.size()))));
    }

    public static Object seq_drop(Object seq, long n) {
        List<Object> l = items(seq);
        return readOnly(new ArrayList<>(l.subList(Math.min(count(n, "drop"), l.size()), l.size())));
    }

    public static Object seq_chunked(Object seq, long size) {
        if (size <= 0) throw new ZynException("chunked needs a size above 0");
        List<Object> l = items(seq);
        List<Object> result = new ArrayList<>();
        for (int i = 0; i < l.size(); i += (int) size) {
            result.add(readOnly(new ArrayList<>(l.subList(i, (int) Math.min(l.size(), i + size)))));
        }
        return readOnly(result);
    }

    public static Object seq_distinct(Object seq) { return readOnly(new ArrayList<>(new LinkedHashSet<>(items(seq)))); }

    public static String seq_joinToString(Object seq) { return seq_joinToString(seq, ", "); }

    public static String seq_joinToString(Object seq, String separator) {
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (Object x : items(seq)) {
            if (!first) sb.append(separator);
            first = false;
            sb.append(Zyn.str(x));
        }
        return sb.toString();
    }

    public static Object seq_toList(Object seq) { return readOnly(new ArrayList<>(items(seq))); }
    public static Object seq_toMutableList(Object seq) { return new ArrayList<>(items(seq)); }
    public static Object seq_toSet(Object seq) { return Collections.unmodifiableSet(new LinkedHashSet<>(items(seq))); }
    public static Object seq_toMutableSet(Object seq) { return new LinkedHashSet<>(items(seq)); }

    // ---- Sets ----------------------------------------------------------------

    public static boolean set_contains(Object set, Object item) { return ((java.util.Set<?>) set).contains(item); }
    public static Object set_union(Object set, Object other) {
        var result = new LinkedHashSet<Object>((java.util.Set<?>) set);
        result.addAll(items(other));
        return Collections.unmodifiableSet(result);
    }
    public static Object set_intersect(Object set, Object other) {
        var result = new LinkedHashSet<Object>((java.util.Set<?>) set);
        result.retainAll(new java.util.HashSet<>(items(other)));
        return Collections.unmodifiableSet(result);
    }
    public static Object set_subtract(Object set, Object other) {
        var result = new LinkedHashSet<Object>((java.util.Set<?>) set);
        result.removeAll(new java.util.HashSet<>(items(other)));
        return Collections.unmodifiableSet(result);
    }
    public static boolean set_add(Object set, Object item) { return ((java.util.Set<Object>) set).add(item); }
    public static void set_addAll(Object set, Object items) { ((java.util.Set<Object>) set).addAll(items(items)); }
    public static boolean set_remove(Object set, Object item) { return ((java.util.Set<?>) set).remove(item); }
    public static void set_clear(Object set) { ((java.util.Set<?>) set).clear(); }

    public static long list_indexOf(Object list, Object item) { return ((List<?>) list).indexOf(item); }
    public static boolean list_contains(Object list, Object item) { return ((List<?>) list).contains(item); }

    public static Object list_reversed(Object list) {
        List<Object> copy = new ArrayList<>((List<Object>) list);
        Collections.reverse(copy);
        return readOnly(copy);
    }

    public static Object list_flatten(Object list) {
        List<Object> result = new ArrayList<>();
        for (Object inner : (List<?>) list) result.addAll((List<?>) inner);
        return readOnly(result);
    }

    // ---- Functions that take functions ---------------------------------------------

    private static Fn fn(Object f) { return (Fn) f; }
    private static boolean test(Object f, Object x) { return (Boolean) fn(f).call1(x); }
    private static boolean test2(Object f, Object a, Object b) { return (Boolean) fn(f).call2(a, b); }

    public static Object seq_map(Object seq, Object f) {
        List<Object> result = new ArrayList<>();
        for (Object x : items(seq)) result.add(fn(f).call1(x));
        return readOnly(result);
    }

    public static Object seq_mapIndexed(Object seq, Object f) {
        List<Object> result = new ArrayList<>();
        long i = 0;
        for (Object x : items(seq)) result.add(fn(f).call2(i++, x));
        return readOnly(result);
    }

    public static Object seq_flatMap(Object seq, Object f) {
        List<Object> result = new ArrayList<>();
        for (Object x : items(seq)) result.addAll((List<?>) fn(f).call1(x));
        return readOnly(result);
    }

    public static Object seq_filter(Object seq, Object f) {
        List<Object> result = new ArrayList<>();
        for (Object x : items(seq)) if (test(f, x)) result.add(x);
        return readOnly(result);
    }

    public static void seq_forEach(Object seq, Object f) {
        for (Object x : items(seq)) fn(f).call1(x);
    }

    public static long seq_count(Object seq, Object f) {
        long n = 0;
        for (Object x : items(seq)) if (test(f, x)) n++;
        return n;
    }

    public static boolean seq_any(Object seq, Object f) {
        for (Object x : items(seq)) if (test(f, x)) return true;
        return false;
    }

    public static boolean seq_all(Object seq, Object f) {
        for (Object x : items(seq)) if (!test(f, x)) return false;
        return true;
    }

    public static boolean seq_none(Object seq, Object f) { return !seq_any(seq, f); }

    public static Object seq_find(Object seq, Object f) {
        for (Object x : items(seq)) if (test(f, x)) return x;
        return null;
    }

    public static Object seq_first(Object seq, Object f) {
        for (Object x : items(seq)) if (test(f, x)) return x;
        throw new ZynException("'first' found no matching item");
    }

    public static Object seq_last(Object seq, Object f) {
        List<Object> l = items(seq);
        for (int i = l.size() - 1; i >= 0; i--) if (test(f, l.get(i))) return l.get(i);
        throw new ZynException("'last' found no matching item");
    }

    public static Object seq_sumOf(Object seq, Object f) {
        List<Object> values = new ArrayList<>();
        for (Object x : items(seq)) values.add(fn(f).call1(x));
        return seq_sum(values);
    }

    private static Object best(Object seq, Object f, String name, boolean max, boolean orNull) {
        List<Object> l = items(seq);
        if (l.isEmpty()) {
            if (orNull) return null;
            requireNotEmpty(l, name);
        }
        Object best = l.get(0);
        Object bestKey = fn(f).call1(best);
        for (int i = 1; i < l.size(); i++) {
            Object key = fn(f).call1(l.get(i));
            int c = Zyn.compare(key, bestKey);
            if (max ? c > 0 : c < 0) {
                best = l.get(i);
                bestKey = key;
            }
        }
        return best;
    }

    public static Object seq_minBy(Object seq, Object f) { return best(seq, f, "minBy", false, false); }
    public static Object seq_maxBy(Object seq, Object f) { return best(seq, f, "maxBy", true, false); }
    public static Object seq_minByOrNull(Object seq, Object f) { return best(seq, f, "minByOrNull", false, true); }
    public static Object seq_maxByOrNull(Object seq, Object f) { return best(seq, f, "maxByOrNull", true, true); }

    private static Object sortedBy(Object seq, Object f, boolean descending) {
        List<Object[]> pairs = new ArrayList<>();
        for (Object x : items(seq)) pairs.add(new Object[]{x, fn(f).call1(x)});
        pairs.sort((a, b) -> descending ? Zyn.compare(b[1], a[1]) : Zyn.compare(a[1], b[1]));
        List<Object> result = new ArrayList<>();
        for (Object[] p : pairs) result.add(p[0]);
        return readOnly(result);
    }

    public static Object seq_sortedBy(Object seq, Object f) { return sortedBy(seq, f, false); }
    public static Object seq_sortedByDescending(Object seq, Object f) { return sortedBy(seq, f, true); }

    public static String seq_joinToString(Object seq, String separator, Object transform) {
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (Object x : items(seq)) {
            if (!first) sb.append(separator);
            first = false;
            sb.append(Zyn.str(fn(transform).call1(x)));
        }
        return sb.toString();
    }

    public static Object seq_fold(Object seq, Object initial, Object f) {
        Object acc = initial;
        for (Object x : items(seq)) acc = fn(f).call2(acc, x);
        return acc;
    }

    public static Object seq_reduce(Object seq, Object f) {
        List<Object> l = items(seq);
        requireNotEmpty(l, "reduce");
        Object acc = l.get(0);
        for (int i = 1; i < l.size(); i++) acc = fn(f).call2(acc, l.get(i));
        return acc;
    }

    public static Object seq_groupBy(Object seq, Object f) {
        Map<Object, Object> groups = new LinkedHashMap<>();
        for (Object x : items(seq)) {
            Object key = fn(f).call1(x);
            ((List<Object>) groups.computeIfAbsent(key, k -> new ArrayList<>())).add(x);
        }
        for (var e : groups.entrySet()) e.setValue(readOnly((List<Object>) e.getValue()));
        return Collections.unmodifiableMap(groups);
    }

    public static void map_forEach(Object map, Object f) {
        for (var e : new ArrayList<>(((Map<?, ?>) map).entrySet())) fn(f).call2(e.getKey(), e.getValue());
    }

    public static Object map_map(Object map, Object f) {
        List<Object> result = new ArrayList<>();
        for (var e : ((Map<?, ?>) map).entrySet()) result.add(fn(f).call2(e.getKey(), e.getValue()));
        return readOnly(result);
    }

    public static Object map_filter(Object map, Object f) {
        Map<Object, Object> result = new LinkedHashMap<>();
        for (var e : ((Map<?, ?>) map).entrySet()) if (test2(f, e.getKey(), e.getValue())) result.put(e.getKey(), e.getValue());
        return Collections.unmodifiableMap(result);
    }

    public static long map_count(Object map, Object f) {
        long n = 0;
        for (var e : ((Map<?, ?>) map).entrySet()) if (test2(f, e.getKey(), e.getValue())) n++;
        return n;
    }

    public static boolean map_any(Object map, Object f) {
        for (var e : ((Map<?, ?>) map).entrySet()) if (test2(f, e.getKey(), e.getValue())) return true;
        return false;
    }

    public static boolean map_all(Object map, Object f) {
        for (var e : ((Map<?, ?>) map).entrySet()) if (!test2(f, e.getKey(), e.getValue())) return false;
        return true;
    }

    /** repeat(3) { i -> ... } */
    public static void int_repeat(long times, Object f) {
        for (long i = 0; i < times; i++) fn(f).call1(i);
    }

    // ---- Mutable lists ----------------------------------------------------------------

    public static void list_add(Object list, Object item) { ((List<Object>) list).add(item); }
    public static void list_addAll(Object list, Object items) { ((List<Object>) list).addAll((List<?>) items); }

    public static void list_insert(Object list, long index, Object item) {
        List<Object> l = (List<Object>) list;
        if (index < 0 || index > l.size()) {
            throw new ZynException("Index " + index + " is out of bounds for inserting into a List of size " + l.size());
        }
        l.add((int) index, item);
    }

    public static Object list_removeAt(Object list, long index) {
        List<Object> l = (List<Object>) list;
        return l.remove(Zyn.checkIndex(l, index));
    }

    public static boolean list_remove(Object list, Object item) { return ((List<Object>) list).remove(item); }
    public static void list_clear(Object list) { ((List<Object>) list).clear(); }

    // ---- Ranges -----------------------------------------------------------------------

    public static boolean range_contains(Object range, long value) { return ((Range) range).contains(value); }

    public static Object range_reversed(Object range) {
        Range r = (Range) range;
        return new Range(r.last, r.first, -r.step);
    }

    public static Object range_step(Object range, long n) {
        Range r = (Range) range;
        if (n <= 0) throw new ZynException("step must be positive, but got " + n);
        return new Range(r.first, r.last, r.step > 0 ? n : -n);
    }

    // ---- Maps ---------------------------------------------------------------------------

    public static boolean map_containsKey(Object map, Object key) { return ((Map<?, ?>) map).containsKey(key); }
    public static boolean map_contains(Object map, Object key) { return ((Map<?, ?>) map).containsKey(key); }

    public static Object map_getOrDefault(Object map, Object key, Object fallback) {
        Object v = ((Map<?, ?>) map).get(key);
        return v == null ? fallback : v;
    }

    public static boolean map_isEmpty(Object map) { return ((Map<?, ?>) map).isEmpty(); }
    public static boolean map_isNotEmpty(Object map) { return !((Map<?, ?>) map).isEmpty(); }
    public static Object map_toMutableMap(Object map) { return new LinkedHashMap<>((Map<?, ?>) map); }
    public static long map_count(Object map) { return ((Map<?, ?>) map).size(); }
    public static Object map_remove(Object map, Object key) { return ((Map<?, ?>) map).remove(key); }
    public static void map_clear(Object map) { ((Map<?, ?>) map).clear(); }

    // ---- Strings --------------------------------------------------------------------------

    public static Object string_toList(String s) {
        List<Object> chars = new ArrayList<>();
        for (char c : s.toCharArray()) chars.add(c);
        return readOnly(chars);
    }

    public static Object string_toMutableList(String s) { return new ArrayList<>((List<Object>) string_toList(s)); }
    public static String string_uppercase(String s) { return s.toUpperCase(java.util.Locale.ROOT); }
    public static String string_lowercase(String s) { return s.toLowerCase(java.util.Locale.ROOT); }
    public static String string_trim(String s) { return s.trim(); }
    public static String string_trimStart(String s) {
        int a = 0;
        while (a < s.length() && s.charAt(a) <= ' ') a++;
        return s.substring(a);
    }
    public static String string_trimEnd(String s) {
        int b = s.length();
        while (b > 0 && s.charAt(b - 1) <= ' ') b--;
        return s.substring(0, b);
    }
    public static boolean string_isEmpty(String s) { return s.isEmpty(); }
    public static boolean string_isNotEmpty(String s) { return !s.isEmpty(); }
    public static boolean string_isBlank(String s) { return s.isBlank(); }
    public static long string_utf8Size(String s) { return s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length; }
    public static boolean string_contains(String s, String text) { return s.contains(text); }
    public static boolean string_contains(String s, char c) { return s.indexOf(c) >= 0; }
    public static boolean string_startsWith(String s, String prefix) { return s.startsWith(prefix); }
    public static boolean string_endsWith(String s, String suffix) { return s.endsWith(suffix); }
    public static long string_indexOf(String s, String text) { return s.indexOf(text); }
    public static long string_indexOf(String s, String text, long from) { return s.indexOf(text, (int) Math.max(0, Math.min(from, s.length()))); }
    public static long string_lastIndexOf(String s, String text) { return s.lastIndexOf(text); }

    public static Object string_split(String s, String separator) {
        List<Object> parts = new ArrayList<>();
        if (separator.isEmpty()) {
            // Like Kotlin: an empty separator splits between every character, with empty ends
            parts.add("");
            for (char c : s.toCharArray()) parts.add(String.valueOf(c));
            parts.add("");
        } else {
            int start = 0;
            int i;
            while ((i = s.indexOf(separator, start)) >= 0) {
                parts.add(s.substring(start, i));
                start = i + separator.length();
            }
            parts.add(s.substring(start));
        }
        return readOnly(parts);
    }

    public static Object string_lines(String s) { return readOnly(new ArrayList<>(List.of(s.split("\r\n|\n|\r", -1)))); }
    public static String string_replace(String s, String old, String replacement) { return s.replace(old, replacement); }
    public static String string_reversed(String s) { return new StringBuilder(s).reverse().toString(); }
    public static String string_repeat(String s, long times) { return s.repeat(count(times, "repeat")); }

    public static String string_substring(String s, long start) { return string_substring(s, start, s.length()); }

    public static String string_substring(String s, long start, long end) {
        if (start < 0 || end > s.length() || start > end) {
            throw new ZynException("substring(" + start + ", " + end + ") is out of bounds for a String of length " + s.length());
        }
        return s.substring((int) start, (int) end);
    }

    public static Object string_toIntOrNull(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static Object string_toIntOrNull(String s, long radix) {
        checkRadix(radix);
        try {
            return Long.parseLong(s.trim(), (int) radix);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static void checkRadix(long radix) {
        if (radix < 2 || radix > 36) throw new ZynException("The radix must be from 2 to 36, but got " + radix);
    }

    public static Object string_toFloatOrNull(String s) {
        try {
            String t = s.trim();
            // Java accepts "1f" and "1d"; Zyn (like Kotlin's toDoubleOrNull) doesn't
            if (t.isEmpty() || Character.isLetter(t.charAt(t.length() - 1)) && !t.endsWith("Infinity") && !t.equals("NaN")) return null;
            return Double.parseDouble(t);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ---- Characters and numbers --------------------------------------------------------------

    public static boolean char_isDigit(char c) { return Character.isDigit(c); }
    public static boolean char_isLetter(char c) { return Character.isLetter(c); }
    public static boolean char_isWhitespace(char c) { return Character.isWhitespace(c); }
    public static char char_uppercase(char c) { return Character.toUpperCase(c); }
    public static char char_lowercase(char c) { return Character.toLowerCase(c); }
    public static String char_toString(char c) { return String.valueOf(c); }

    public static double int_toFloat(long n) { return n; }
    public static String int_toString(long n) { return Long.toString(n); }
    public static String int_toString(long n, long radix) { checkRadix(radix); return Long.toString(n, (int) radix); }
    public static long int_inv(long n) { return ~n; }
    public static long int_countOneBits(long n) { return Long.bitCount(n); }
    public static long int_countLeadingZeroBits(long n) { return Long.numberOfLeadingZeros(n); }
    public static long int_countTrailingZeroBits(long n) { return Long.numberOfTrailingZeros(n); }
    public static long int_wrappingAdd(long a, long b) { return a + b; }
    public static long int_wrappingSub(long a, long b) { return a - b; }
    public static long int_wrappingMul(long a, long b) { return a * b; }
    public static long float_toInt(double x) { return (long) x; }
    public static String float_toString(double x) { return Double.toString(x); }
    public static String bool_toString(boolean b) { return Boolean.toString(b); }

    public static char int_toChar(long n) {
        if (n < 0 || n > 0x10FFFF || (n >= 0xD800 && n <= 0xDFFF)) throw new ZynException(n + " isn't a character code");
        if (n > 0xFFFF) throw new ZynException(n + " is a character the JVM can't hold in one Char (only up to 65535)");
        return (char) n;
    }

    // Past 65535, the two UTF-16 halves a JVM string holds such a character as
    public static String int_toCharString(long n) {
        if (n < 0 || n > 0x10FFFF || (n >= 0xD800 && n <= 0xDFFF)) throw new ZynException(n + " isn't a character code");
        return Character.toString((int) n);
    }

    // ---- The system: files, other programs, the environment, exit ----
    // The interpreter uses these too. Failures are a message, the same on every backend (zyn_system.c natively).

    public static void fn_exit(long code) {
        Zyn.traceSoFar(Zyn.traced());
        throw new ZynExit((int) code);
    }
    public static void fn___exit(long code) { fn_exit(code); }

    private static final java.io.PrintStream STDERR = new java.io.PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.err), true, java.nio.charset.StandardCharsets.UTF_8);

    /** Writes to stderr, after what was printed to stdout so far. */
    public static void fn___eprint(String text) {
        Zyn.traceSoFar(Zyn.traced());
        System.out.flush();
        STDERR.print(text);
        STDERR.flush();
    }

    public static Object fn_env(String name) { return System.getenv(name); }

    /** The program file this process runs (on the JVM: java), or null. */
    public static Object fn_executablePath() { return ProcessHandle.current().info().command().orElse(null); }

    // ---- Reading the input (zyn_system.c natively) ----
    // Bytes, decoded as UTF-8, so readInput(n) reads exactly n bytes, as the native runtime does.

    private static java.io.InputStream inputSource;
    private static java.io.BufferedInputStream inputBuffer;

    /** The input, buffered, after what was printed so far is shown (a prompt, say). */
    private static java.io.InputStream input() {
        System.out.flush();
        if (Zyn.input != inputSource) {
            inputSource = Zyn.input;
            inputBuffer = new java.io.BufferedInputStream(inputSource);
        }
        return inputBuffer;
    }

    private static ZynException cantRead(java.io.IOException e) {
        return new ZynException("Can't read the input: " + reason(e));
    }

    private static String utf8(byte[] bytes, int length) {
        return new String(bytes, 0, length, java.nio.charset.StandardCharsets.UTF_8);
    }

    /** True if the output goes to a terminal. Console.isTerminal() is Java 22's: before it, a console means one. */
    public static boolean fn_isTerminal() {
        java.io.Console c = System.console();
        if (c == null) return false;
        try {
            return (Boolean) java.io.Console.class.getMethod("isTerminal").invoke(c);
        } catch (ReflectiveOperationException e) {
            return true;
        }
    }

    /** The terminal's columns and rows (from COLUMNS and LINES, or stty), or an empty list. */
    public static Object fn___terminalSize() {
        java.util.ArrayList<Object> size = new java.util.ArrayList<>();
        try {
            String columns = System.getenv("COLUMNS"), lines = System.getenv("LINES");
            if (columns != null && lines != null) {
                size.add(Long.parseLong(columns.trim()));
                size.add(Long.parseLong(lines.trim()));
                return size;
            }
            if (!fn_isTerminal() || System.getProperty("os.name").startsWith("Windows")) return size;
            Process p = new ProcessBuilder("stty", "size").redirectInput(new java.io.File("/dev/tty")).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            String[] parts = new String(p.getInputStream().readAllBytes()).trim().split("\\s+");
            if (p.waitFor() == 0 && parts.length == 2) {
                size.add(Long.parseLong(parts[1]));
                size.add(Long.parseLong(parts[0]));
            }
        } catch (Exception e) {
            size.clear();
        }
        return size;
    }

    public static boolean fn_inputReady() {
        try {
            return input().available() > 0;
        } catch (java.io.IOException e) {
            return true;
        }
    }

    /** Reads a line like readLine, without showing what's typed when there's a terminal to type in (passwords). */
    // Before a program waits for input, the calls it made so far are shown (zyn run --trace)
    private static <T> T reading(java.util.function.Supplier<T> work) {
        Zyn.traceSoFar(Zyn.traced());
        return Profile.waiting(work);
    }

    public static Object fn___readHiddenLine() { return reading(() -> readHiddenLineNow()); }

    private static Object readHiddenLineNow() {
        java.io.Console c = System.console();
        if (c != null && fn_isTerminal()) {
            System.out.flush();
            char[] typed = c.readPassword();
            return typed == null ? null : new String(typed);
        }
        return fn_readLine();
    }

    public static Object fn_readLine() { return reading(() -> readLineNow()); }

    private static Object readLineNow() {
        try {
            java.io.InputStream in = input();
            java.io.ByteArrayOutputStream line = new java.io.ByteArrayOutputStream();
            int b = in.read();
            if (b < 0) return null;
            while (b >= 0 && b != '\n') {
                line.write(b);
                b = in.read();
            }
            byte[] bytes = line.toByteArray();
            int n = bytes.length;
            if (n > 0 && bytes[n - 1] == '\r') n--;
            return utf8(bytes, n);
        } catch (java.io.IOException e) {
            throw cantRead(e);
        }
    }

    public static String fn_readInput() { return reading(() -> readInputNow()); }

    private static String readInputNow() {
        try {
            byte[] bytes = input().readAllBytes();
            return utf8(bytes, bytes.length);
        } catch (java.io.IOException e) {
            throw cantRead(e);
        }
    }

    public static Object fn_readInput(long byteCount) { return reading(() -> readInputNow(byteCount)); }

    private static Object readInputNow(long byteCount) {
        if (byteCount < 0) throw new ZynException("readInput can't read " + byteCount + " bytes");
        if (byteCount > Integer.MAX_VALUE - 8) throw new ZynException("readInput can't read " + byteCount + " bytes at once");
        try {
            byte[] bytes = input().readNBytes((int) byteCount);
            return bytes.length < byteCount ? null : utf8(bytes, bytes.length);
        } catch (java.io.IOException e) {
            throw cantRead(e);
        }
    }

    private static java.nio.file.Path path(String p) { return java.nio.file.Paths.get(p); }

    public static boolean fn_fileExists(String p) { return java.nio.file.Files.exists(path(p)); }

    public static boolean fn_isDirectory(String p) { return java.nio.file.Files.isDirectory(path(p)); }

    private static String reason(Exception e) {
        if (e instanceof java.nio.file.AccessDeniedException) return "permission denied";
        String m = e.getMessage();
        return m == null ? e.getClass().getSimpleName() : m;
    }

    private static Object okOr(String... items) { return Zyn.list(items); }

    /** ["ok", text] or ["err", message]. */
    public static Object fn___readFile(String p) {
        java.nio.file.Path f = path(p);
        if (!java.nio.file.Files.exists(f)) return okOr("err", "'" + p + "' doesn't exist");
        if (java.nio.file.Files.isDirectory(f)) return okOr("err", "'" + p + "' is a folder, not a file");
        try {
            byte[] bytes = java.nio.file.Files.readAllBytes(f);
            return okOr("ok", new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) {
            return okOr("err", "Can't read '" + p + "': " + reason(e));
        }
    }

    /** null, or what went wrong. */
    public static Object fn___writeFile(String p, String text) {
        return writeText(p, text, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING);
    }

    public static Object fn___appendFile(String p, String text) {
        return writeText(p, text, java.nio.file.StandardOpenOption.APPEND);
    }

    private static Object writeText(String p, String text, java.nio.file.OpenOption how) {
        java.nio.file.Path f = path(p);
        if (java.nio.file.Files.isDirectory(f)) return "'" + p + "' is a folder, not a file";
        java.nio.file.Path parent = f.toAbsolutePath().getParent();
        if (parent != null && !java.nio.file.Files.isDirectory(parent)) return "Can't write '" + p + "': the folder it's in doesn't exist";
        try {
            java.nio.file.Files.write(f, text.getBytes(java.nio.charset.StandardCharsets.UTF_8), java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE, how);
            return null;
        } catch (Exception e) {
            return "Can't write '" + p + "': " + reason(e);
        }
    }

    /** ["ok", bytes] or ["err", message]. */
    public static Object fn___readBytes(String p) {
        java.nio.file.Path f = path(p);
        if (!java.nio.file.Files.exists(f)) return okOr("err", "'" + p + "' doesn't exist");
        if (java.nio.file.Files.isDirectory(f)) return okOr("err", "'" + p + "' is a folder, not a file");
        try {
            return Zyn.list(new Object[] {"ok", new Bytes(java.nio.file.Files.readAllBytes(f))});
        } catch (Exception e) {
            return okOr("err", "Can't read '" + p + "': " + reason(e));
        }
    }

    /** null, or what went wrong. */
    public static Object fn___writeBytes(String p, Object bytes) {
        java.nio.file.Path f = path(p);
        if (java.nio.file.Files.isDirectory(f)) return "'" + p + "' is a folder, not a file";
        java.nio.file.Path parent = f.toAbsolutePath().getParent();
        if (parent != null && !java.nio.file.Files.isDirectory(parent)) return "Can't write '" + p + "': the folder it's in doesn't exist";
        try {
            java.nio.file.Files.write(f, ((Bytes) bytes).data);
            return null;
        } catch (Exception e) {
            return "Can't write '" + p + "': " + reason(e);
        }
    }

    // ---- Bytes ----

    public static Object fn___bytesOf(Object values) {
        java.util.List<?> l = (java.util.List<?>) values;
        byte[] data = new byte[l.size()];
        for (int i = 0; i < data.length; i++) {
            long x = (Long) l.get(i);
            if (x < -128 || x > 255) throw new ZynException(x + " doesn't fit in a byte (0 to 255, or -128 to 127)");
            data[i] = (byte) x;
        }
        return new Bytes(data);
    }

    public static Object fn___bytesFromString(String text) {
        return new Bytes(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public static long fn___bytesSize(Object bytes) {
        return ((Bytes) bytes).data.length;
    }

    public static long fn___bytesGet(Object bytes, long index) {
        byte[] data = ((Bytes) bytes).data;
        if (index < 0 || index >= data.length) throw new ZynException("Index " + index + " is out of bounds for Bytes of size " + data.length);
        return data[(int) index] & 0xFF;
    }

    /** Only zyn run has regexes built in: see lib/std/regex.zyn. */
    public static Object fn___hostRegex(String pattern, boolean ignoreCase, boolean multiline) { return null; }

    public static Object fn___hostRegexFind(String pattern, boolean ignoreCase, boolean multiline, String text, long start, boolean whole) { return null; }

    public static long fn___crc32(Object bytes) {
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(((Bytes) bytes).data);
        return crc.getValue();
    }

    public static Object fn___deflate(Object bytes) {
        java.util.zip.Deflater deflater = new java.util.zip.Deflater(java.util.zip.Deflater.DEFAULT_COMPRESSION, true);
        try {
            deflater.setInput(((Bytes) bytes).data);
            deflater.finish();
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] part = new byte[8192];
            while (!deflater.finished()) out.write(part, 0, deflater.deflate(part));
            return new Bytes(out.toByteArray());
        } finally {
            deflater.end();
        }
    }

    /** [the bytes, where the deflated data ended], nothing if it's damaged, or [0] if it's more than [most] bytes (-1: no limit). */
    public static Object fn___inflate(Object bytes, long from, long most) {
        byte[] data = ((Bytes) bytes).data;
        List<Object> result = new ArrayList<>();
        if (from < 0 || from > data.length) return result;
        java.util.zip.Inflater inflater = new java.util.zip.Inflater(true);
        try {
            inflater.setInput(data, (int) from, data.length - (int) from);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] part = new byte[8192];
            while (!inflater.finished()) {
                int n = inflater.inflate(part);
                if (n == 0 && !inflater.finished()) return result;
                if (most >= 0 && out.size() + n > most) {
                    result.add(0L);
                    return result;
                }
                out.write(part, 0, n);
            }
            result.add(new Bytes(out.toByteArray()));
            result.add(from + inflater.getBytesRead());
            return result;
        } catch (java.util.zip.DataFormatException e) {
            return result;
        } finally {
            inflater.end();
        }
    }

    public static Object fn___bytesSlice(Object bytes, long from, long to) {
        byte[] data = ((Bytes) bytes).data;
        if (from < 0 || to > data.length || from > to) {
            throw new ZynException("slice(" + from + ", " + to + ") is out of bounds for Bytes of size " + data.length);
        }
        return new Bytes(java.util.Arrays.copyOfRange(data, (int) from, (int) to));
    }

    public static Object fn___bytesJoin(Object parts) {
        java.util.List<?> l = (java.util.List<?>) parts;
        int total = 0;
        for (Object part : l) total += ((Bytes) part).data.length;
        byte[] out = new byte[total];
        int at = 0;
        for (Object part : l) {
            byte[] d = ((Bytes) part).data;
            System.arraycopy(d, 0, out, at, d.length);
            at += d.length;
        }
        return new Bytes(out);
    }

    public static Object fn___bytesMask(Object bytes, Object key) {
        byte[] from = ((Bytes) bytes).data;
        byte[] k = ((Bytes) key).data;
        byte[] out = new byte[from.length];
        for (int i = 0; i < from.length; i++) out[i] = (byte) (from[i] ^ (k.length == 0 ? 0 : k[i % k.length]));
        return new Bytes(out);
    }

    /** UTF-8 text. A byte that isn't part of valid UTF-8 becomes U+FFFD, as in the other runtimes. */
    public static String fn___bytesToString(Object bytes) {
        return new String(((Bytes) bytes).data, java.nio.charset.StandardCharsets.UTF_8);
    }

    public static Object fn___bytesToList(Object bytes) {
        byte[] d = ((Bytes) bytes).data;
        java.util.ArrayList<Object> out = new java.util.ArrayList<>(d.length);
        for (byte b : d) out.add((long) (b & 0xFF));
        return out;
    }

    /** ["ok", names...] (sorted) or ["err", message]. */
    public static Object fn___listFiles(String p) {
        java.nio.file.Path d = path(p);
        if (!java.nio.file.Files.exists(d)) return okOr("err", "'" + p + "' doesn't exist");
        if (!java.nio.file.Files.isDirectory(d)) return okOr("err", "'" + p + "' isn't a folder");
        try (java.util.stream.Stream<java.nio.file.Path> s = java.nio.file.Files.list(d)) {
            List<String> names = new ArrayList<>();
            s.forEach(x -> names.add(x.getFileName().toString()));
            // Sorted by their UTF-8 bytes, as natively
            names.sort((a, b) -> java.util.Arrays.compareUnsigned(a.getBytes(java.nio.charset.StandardCharsets.UTF_8), b.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            names.add(0, "ok");
            return Zyn.list(names.toArray());
        } catch (Exception e) {
            return okOr("err", "Can't list '" + p + "': " + reason(e));
        }
    }

    public static Object fn___makeDirectory(String p) {
        java.nio.file.Path d = path(p);
        if (java.nio.file.Files.exists(d) && !java.nio.file.Files.isDirectory(d)) return "'" + p + "' is a file, not a folder";
        try {
            java.nio.file.Files.createDirectories(d);
            return null;
        } catch (Exception e) {
            return "Can't make the folder '" + p + "': " + reason(e);
        }
    }

    public static Object fn___deleteFile(String p) {
        java.nio.file.Path f = path(p);
        if (!java.nio.file.Files.exists(f, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return "'" + p + "' doesn't exist";
        try {
            java.nio.file.Files.delete(f);
            return null;
        } catch (java.nio.file.DirectoryNotEmptyException e) {
            return "'" + p + "' is a folder that isn't empty";
        } catch (Exception e) {
            return "Can't delete '" + p + "': " + reason(e);
        }
    }

    public static Object fn___moveFile(String from, String to) {
        try {
            java.nio.file.Files.move(path(from), path(to), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return null;
        } catch (Exception e) {
            return "Can't move '" + from + "' to '" + to + "': " + reason(e);
        }
    }

    /** The copy can be run if the file can: a new file gets its permissions */
    public static Object fn___copyFile(String from, String to) {
        java.nio.file.Path a = path(from), b = path(to);
        try (java.io.InputStream in = java.nio.file.Files.newInputStream(a)) {
            if (java.nio.file.Files.exists(b)) {
                if (java.nio.file.Files.isSameFile(a, b)) return null; // onto itself: there's nothing to do
                try (java.io.OutputStream out = java.nio.file.Files.newOutputStream(b)) { in.transferTo(out); }
            } else {
                java.nio.file.Files.copy(a, b);
            }
            return null;
        } catch (Exception e) {
            return "Can't copy '" + from + "' to '" + to + "': " + reason(e);
        }
    }

    /* What zyn run does with a program's native build: zyn itself is a native program */
    public static boolean fn___startBackground(Object command) { return false; }
    public static boolean fn___takeoverNote(String name, Object args, Object result) { return false; }
    public static boolean fn___takeoverStart(Object command, Object env) { return false; }
    public static long fn___takeoverStep() { return -1; }
    public static long fn___takeoverFinish() { return 70; }
    public static void fn___takeoverStop() {}

    /** PWD if it's that folder (with the links that led to it, as shells show it) */
    public static Object fn___currentFolder() {
        java.nio.file.Path here = java.nio.file.Path.of("").toAbsolutePath();
        String given = System.getenv("PWD");
        try {
            if (given != null && java.nio.file.Files.isSameFile(java.nio.file.Path.of(given), here)) return given;
        } catch (java.io.IOException | RuntimeException ignored) {
        }
        return here.toString();
    }

    /** Where [path] really is, with every link followed, or null if there's nothing there */
    public static Object fn___realPath(String path) {
        try {
            java.nio.file.Path real = java.nio.file.Path.of(path).toRealPath();
            // (Java leaves out a "/" at the end, which only a folder may have)
            return path.endsWith("/") && !java.nio.file.Files.isDirectory(real) ? null : real.toString();
        } catch (java.io.IOException | RuntimeException e) {
            return null;
        }
    }

    /** The bytes this thread has allocated so far (0 where Java can't say) */
    public static long fn___allocatedBytes() {
        return java.lang.management.ManagementFactory.getThreadMXBean() instanceof com.sun.management.ThreadMXBean threads
            ? Math.max(threads.getThreadAllocatedBytes(Thread.currentThread().getId()), 0) : 0;
    }

    /** The bytes in use, after a collection; or with the garbage, if even that is at most [enough] */
    public static long fn___bytesInUse(long enough) {
        Runtime runtime = Runtime.getRuntime();
        long used = runtime.totalMemory() - runtime.freeMemory();
        if (used <= enough) return used;
        System.gc();
        return runtime.totalMemory() - runtime.freeMemory();
    }

    /** Zyn itself, in programs that run scripts (std.script): compiled from compiler/src/engine.zyn */
    private static final class Engine {
        static final java.lang.invoke.MethodHandle OPEN = find();

        private static java.lang.invoke.MethodHandle find() {
            try {
                Class<?> engine;
                try {
                    engine = Class.forName("zyn.engine.Engine");
                } catch (ClassNotFoundException e) {
                    // This runtime may be another one than the program's own: a server's, for its plugins
                    engine = Class.forName("zyn.engine.Engine", true, Thread.currentThread().getContextClassLoader());
                }
                return java.lang.invoke.MethodHandles.publicLookup().findStatic(engine, "open",
                    java.lang.invoke.MethodType.methodType(Object.class, Object.class));
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("This program was built without what runs scripts", e);
            }
        }
    }

    public static Object fn___openScript(Object given) {
        try {
            return Engine.OPEN.invokeExact(given);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException(e);
        }
    }

    /** The same for the same object, and nearly always another number for another */
    public static long fn___identity(Object value) {
        return value == null || value instanceof Number || value instanceof Boolean || value instanceof Character ? 0 : System.identityHashCode(value);
    }

    /** [size, when it last changed (ms), 1 for a link], or nothing if it isn't there */
    public static Object fn___fileInfo(String p) {
        List<Object> l = new ArrayList<>();
        try {
            java.nio.file.attribute.BasicFileAttributes a =
                java.nio.file.Files.readAttributes(path(p), java.nio.file.attribute.BasicFileAttributes.class);
            l.add(a.size());
            l.add(a.lastModifiedTime().toMillis());
            // (isOther: a folder's junction on Windows)
            java.nio.file.attribute.BasicFileAttributes own = java.nio.file.Files.readAttributes(path(p),
                java.nio.file.attribute.BasicFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            l.add(own.isSymbolicLink() || (own.isOther() && a.isDirectory()) ? 1L : 0L);
        } catch (Exception e) {
            // Not there (or it can't be read): an empty list
        }
        return l;
    }

    /** A program to start, in [folder] ("" for this one's), with [env]'s changes ("NAME=value", or "NAME" to leave it out). */
    private static ProcessBuilder builder(List<String> cmd, String folder, Object env) {
        ProcessBuilder b = new ProcessBuilder(forWindows(cmd));
        if (!folder.isEmpty()) b.directory(new java.io.File(folder));
        for (Object change : (List<?>) env) {
            String text = (String) change;
            int name = text.indexOf('=');
            if (name < 0) b.environment().remove(text);
            else b.environment().put(text.substring(0, name), text.substring(name + 1));
        }
        return b;
    }

    /** Waits for [thread] to end, until [until] (System.nanoTime()): false if it's still running. */
    private static boolean joined(Thread thread, long until) throws InterruptedException {
        long left = (until - System.nanoTime()) / 1_000_000;
        if (left > 0) thread.join(left);
        return !thread.isAlive();
    }

    /** ["ok", exit code, output, error output], ["err", message], or ["late"] if it took longer than [millis] (-1: no limit). */
    public static Object fn___runCommand(Object command, String folder, Object env, long millis) { return Profile.waiting(() -> runCommandNow(command, folder, env, millis)); }

    private static Object runCommandNow(Object command, String folder, Object env, long millis) {
        List<String> cmd = new ArrayList<>();
        for (Object x : (List<?>) command) cmd.add((String) x);
        if (cmd.isEmpty()) return okOr("err", "The command is empty: it needs at least the program to run");
        String name = cmd.get(0);
        if (!folder.isEmpty() && !new java.io.File(folder).isDirectory()) return okOr("err", "Can't run '" + name + "': there's no folder '" + folder + "'");
        Process process;
        try {
            process = builder(cmd, folder, env).redirectInput(ProcessBuilder.Redirect.from(new java.io.File(WINDOWS ? "NUL" : "/dev/null"))).start();
        } catch (java.io.IOException e) {
            return okOr("err", cantStart(name, e));
        }
        byte[][] out = { new byte[0], new byte[0] };
        Thread outReader = reader(process.getInputStream(), out, 0);
        Thread errReader = reader(process.getErrorStream(), out, 1);
        try {
            if (millis < 0) {
                outReader.join();
                errReader.join();
                process.waitFor();
            } else {
                long until = System.nanoTime() + Math.min(millis, 1L << 40) * 1_000_000;
                if (!process.waitFor(millis, java.util.concurrent.TimeUnit.MILLISECONDS) || !joined(outReader, until) || !joined(errReader, until)) {
                    process.destroyForcibly();
                    return okOr("late");
                }
            }
            return okOr("ok", Integer.toString(process.exitValue()), new String(out[0], java.nio.charset.StandardCharsets.UTF_8), new String(out[1], java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) {
            process.destroy();
            return okOr("err", "Can't run '" + name + "': " + reason(e));
        }
    }

    /** A thread that reads all of [from] into out[i]. */
    private static Thread reader(java.io.InputStream from, byte[][] out, int i) {
        Thread t = new Thread(() -> {
            try { out[i] = from.readAllBytes(); } catch (java.io.IOException e) { /* nothing more to read */ }
        });
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");

    /**
     * The command with its arguments quoted as Windows programs split their command line. Java's ProcessBuilder only
     * puts quotes around an argument with a space, so one with a quote in it comes apart; an argument that already
     * has quotes around it is passed as it is. Elsewhere, the command as it is.
     */
    private static List<String> forWindows(List<String> cmd) {
        if (!WINDOWS) return cmd;
        List<String> out = new ArrayList<>();
        out.add(cmd.get(0));
        for (String arg : cmd.subList(1, cmd.size())) {
            if (!arg.isEmpty() && arg.chars().noneMatch(c -> c == ' ' || c == '\t' || c == '"')) {
                out.add(arg);
                continue;
            }
            StringBuilder sb = new StringBuilder("\"");
            int slashes = 0;
            for (char c : arg.toCharArray()) {
                if (c == '\\') {
                    slashes++;
                    continue;
                }
                // Backslashes before a quote are doubled, and the quote escaped
                sb.append("\\".repeat(c == '"' ? slashes * 2 + 1 : slashes));
                slashes = 0;
                sb.append(c);
            }
            sb.append("\\".repeat(slashes * 2)).append('"');
            out.add(sb.toString());
        }
        return out;
    }

    /** Why a program couldn't be started, from the JDK's exception. */
    private static String cantStart(String name, java.io.IOException e) {
        // "error=2, No such file..." or "Exec failed, error: 2 (No such file...)", depending on the JDK
        String m = String.valueOf(e.getMessage());
        if (java.util.regex.Pattern.compile("error[=:] ?2\\b").matcher(m).find()) return "Can't run '" + name + "': it wasn't found";
        if (java.util.regex.Pattern.compile("error[=:] ?13\\b").matcher(m).find()) return "Can't run '" + name + "': permission denied";
        return "Can't run '" + name + "': " + m;
    }

    /** ["ok", exit code], ["err", message] or ["late"]. The program uses this one's input and outputs. */
    public static Object fn___runAttached(Object command, String folder, Object env, long millis) { return Profile.waiting(() -> runAttachedNow(command, folder, env, millis)); }

    private static Object runAttachedNow(Object command, String folder, Object env, long millis) {
        List<String> cmd = new ArrayList<>();
        for (Object x : (List<?>) command) cmd.add((String) x);
        if (cmd.isEmpty()) return okOr("err", "The command is empty: it needs at least the program to run");
        String name = cmd.get(0);
        if (!folder.isEmpty() && !new java.io.File(folder).isDirectory()) return okOr("err", "Can't run '" + name + "': there's no folder '" + folder + "'");
        System.out.flush();
        STDERR.flush();
        Process process;
        try {
            process = builder(cmd, folder, env).inheritIO().start();
        } catch (java.io.IOException e) {
            return okOr("err", cantStart(name, e));
        }
        try {
            if (millis >= 0 && !process.waitFor(millis, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                process.destroyForcibly().waitFor();
                return okOr("late");
            }
            return okOr("ok", Integer.toString(process.waitFor()));
        } catch (InterruptedException e) {
            process.destroy();
            return okOr("err", "Can't run '" + name + "': " + reason(e));
        }
    }

    // ---- Processes: programs started with startProcess, running alongside this one ----

    private static final class Proc {
        final String name;
        final Process process;
        final java.io.InputStream out;
        java.io.OutputStream in;
        // Held while its output is read, into [kept]: what readLine hasn't returned yet, from [start] to [end]
        final java.util.concurrent.locks.ReentrantLock reading = new java.util.concurrent.locks.ReentrantLock();
        byte[] kept = new byte[0];
        int start, end;
        boolean ended;
        // Its exit code after stop() on Windows, where it isn't a signal's
        volatile int stopped;

        Proc(String name, Process process) {
            this.name = name;
            this.process = process;
            this.out = process.getInputStream();
            this.in = process.getOutputStream();
        }

        /** Reads more of its output, or drops it unless [keep]. */
        void fill(boolean keep) {
            if (start > 0) {
                System.arraycopy(kept, start, kept, 0, end - start);
                end -= start;
                start = 0;
            }
            if (end + 8192 > kept.length) kept = java.util.Arrays.copyOf(kept, kept.length * 2 + 8192);
            int n;
            try {
                n = out.read(kept, end, 8192);
            } catch (java.io.IOException e) {
                n = -1;
            }
            if (n < 0) ended = true;
            else if (keep) end += n;
        }

        /** True if there's something to read right now. */
        boolean printed() {
            try {
                return !ended && out.available() > 0;
            } catch (java.io.IOException e) {
                return false;
            }
        }

        /** Waits for it to end, [millis] at most (-1: as long as it takes), reading what it prints so it isn't stuck printing. */
        boolean ends(long millis, boolean keep) {
            long until = System.nanoTime() + Math.min(millis, 1L << 40) * 1_000_000;
            long step = 0;
            try {
                while (!process.waitFor(step, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    long left = (until - System.nanoTime() + 999_999) / 1_000_000;
                    if (millis >= 0 && left <= 0) return false;
                    boolean read = false;
                    if (reading.tryLock()) {
                        try {
                            read = printed();
                            if (read) fill(keep);
                        } finally {
                            reading.unlock();
                        }
                    }
                    step = read ? 0 : Math.min(step + 1, 10);
                    if (millis >= 0) step = Math.min(step, left);
                }
                return true;
            } catch (InterruptedException e) {
                process.destroy();
                return true;
            }
        }

        long code() {
            if (process.isAlive()) return -1;
            return WINDOWS && stopped != 0 ? stopped : process.exitValue();
        }
    }

    // Each one started, by its number (from 1)
    private static final List<Proc> PROCS = Collections.synchronizedList(new ArrayList<>());

    private static Proc proc(long id) {
        if (id < 1 || id > PROCS.size()) throw new ZynException("Runtime error", "There's no process with that number");
        return PROCS.get((int) (id - 1));
    }

    /** ["ok", its number] or ["err", message]. Its error output is this one's. */
    public static Object fn___startProcess(Object command, String folder, Object env) {
        List<String> cmd = new ArrayList<>();
        for (Object x : (List<?>) command) cmd.add((String) x);
        if (cmd.isEmpty()) return okOr("err", "The command is empty: it needs at least the program to run");
        String name = cmd.get(0);
        if (!folder.isEmpty() && !new java.io.File(folder).isDirectory()) return okOr("err", "Can't run '" + name + "': there's no folder '" + folder + "'");
        System.out.flush();
        STDERR.flush();
        Process process;
        try {
            process = builder(cmd, folder, env).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        } catch (java.io.IOException e) {
            return okOr("err", cantStart(name, e));
        }
        synchronized (PROCS) {
            PROCS.add(new Proc(name, process));
            return okOr("ok", Integer.toString(PROCS.size()));
        }
    }

    public static Object fn___processWrite(long id, String text) { return Profile.waiting(() -> processWriteNow(id, text)); }

    private static Object processWriteNow(long id, String text) {
        Proc p = proc(id);
        if (p.in == null) return "Can't write to '" + p.name + "': its input is closed";
        try {
            p.in.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            p.in.flush();
            return null;
        } catch (java.io.IOException e) {
            return "Can't write to '" + p.name + "': " + (stoppedReading(p, e) ? "it has stopped reading its input" : reason(e));
        }
    }

    /** A broken pipe, or (as the JDK closes the input of a program that has ended) a closed stream. */
    private static boolean stoppedReading(Proc p, java.io.IOException e) {
        String m = String.valueOf(e.getMessage()).toLowerCase();
        return m.contains("pipe") || m.contains("stream closed") || !p.process.isAlive();
    }

    /** The next line of its output, without the line break ("\n" or "\r\n"); null at the end. */
    public static Object fn___processReadLine(long id) { return Profile.waiting(() -> processReadLineNow(id)); }

    private static Object processReadLineNow(long id) {
        Proc p = proc(id);
        System.out.flush();
        p.reading.lock();
        try {
            int at = p.start;
            for (;;) {
                while (at < p.end && p.kept[at] != '\n') at++;
                if (at < p.end || (p.ended && p.end > p.start)) {
                    boolean line = at < p.end;
                    int n = at - p.start;
                    if (line && n > 0 && p.kept[at - 1] == '\r') n--;
                    String text = new String(p.kept, p.start, n, java.nio.charset.StandardCharsets.UTF_8);
                    p.start = line ? at + 1 : at;
                    return text;
                }
                if (p.ended) return null;
                int read = at - p.start;
                p.fill(true);
                at = p.start + read;
            }
        } finally {
            p.reading.unlock();
        }
    }

    public static void fn___processCloseInput(long id) {
        Proc p = proc(id);
        if (p.in == null) return;
        try {
            p.in.close();
        } catch (java.io.IOException e) {
            // closed anyway
        }
        p.in = null;
    }

    /** Closes its input, skips the rest of its output, waits for it to end and gives its exit code. */
    public static long fn___processWait(long id) { return Profile.waiting(() -> processWaitNow(id)); }

    private static long processWaitNow(long id) {
        Proc p = proc(id);
        fn___processCloseInput(id);
        p.ends(-1, false);
        if (p.reading.tryLock()) {
            p.ended = true;
            p.kept = new byte[0];
            p.start = p.end = 0;
            p.reading.unlock();
        }
        return p.code();
    }

    /** Its exit code once it ended, or null if it's still running after [millis]. */
    public static Object fn___processWaitFor(long id, long millis) { return Profile.waiting(() -> processWaitForNow(id, millis)); }

    private static Object processWaitForNow(long id, long millis) {
        Proc p = proc(id);
        return p.ends(Math.max(millis, 0), true) ? (Object) p.code() : null;
    }

    public static void fn___processStop(long id, boolean force) {
        Proc p = proc(id);
        if (!p.process.isAlive()) return;
        p.stopped = force ? 137 : 143;
        if (force) p.process.destroyForcibly();
        else p.process.destroy();
    }

    public static boolean fn___processRunning(long id) { return proc(id).process.isAlive(); }

    /** runCatching: null if [action] went well, or the message of the runtime error that stopped it. exit() isn't caught. */
    public static long fn___epochMillis() { return System.currentTimeMillis(); }

    public static long fn___monotonicNanos() { return System.nanoTime(); }

    public static void fn___sleepMillis(long millis) {
        Profile.waiting(() -> {
            sleepMillisNow(millis);
            return null;
        });
    }

    private static void sleepMillisNow(long millis) {
        if (millis <= 0) return;
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public static long fn___utcOffsetSeconds(long epochSeconds) {
        return java.time.ZoneId.systemDefault().getRules().getOffset(java.time.Instant.ofEpochSecond(epochSeconds)).getTotalSeconds();
    }

    private static final java.security.SecureRandom SECURE = new java.security.SecureRandom();

    /** The bytes of the resource [p] ("config.yml", "images/logo.png"), from the classpath (the jar), or null. */
    public static Object fn___readResource(String p) {
        if (p.isEmpty() || p.startsWith("/") || p.endsWith("/") || p.contains("\\")) return null;
        for (String part : p.split("/")) if (part.isEmpty() || part.equals(".") || part.equals("..")) return null;
        ClassLoader[] loaders = {Std.class.getClassLoader(), Thread.currentThread().getContextClassLoader()};
        for (ClassLoader loader : loaders) {
            if (loader == null) continue;
            java.net.URL url = loader.getResource(p);
            if (url == null) continue;
            try {
                // A folder on the classpath isn't a resource
                if (url.getProtocol().equals("file") && java.nio.file.Files.isDirectory(java.nio.file.Paths.get(url.toURI()))) return null;
                try (java.io.InputStream in = url.openStream()) {
                    return new Bytes(in.readAllBytes());
                }
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    public static Object fn___secureRandomBytes(long count) {
        byte[] data = new byte[(int) count];
        SECURE.nextBytes(data);
        return new Bytes(data);
    }

    public static long fn___randomSeed() { return new java.security.SecureRandom().nextLong(); }

    // The n-th number (from 0) of the SplitMix64 sequence that starts at seed; the same in every backend
    public static long fn___splitMix(long seed, long n) {
        long z = seed + (n + 1) * 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    public static long fn___rangeFirst(Object range) { return ((Range) range).first; }
    public static long fn___rangeLast(Object range) { return ((Range) range).last; }
    public static long fn___rangeStep(Object range) { return ((Range) range).step; }

    public static Object fn___dataFields(Object value, boolean plain) {
        if (!(value instanceof Record r) || r.shape.isVariant) return null;
        if (plain && (r.shape.show != null || r.shape.typeName.equals("Pair"))) return null;
        LinkedHashMap<Object, Object> fields = new LinkedHashMap<>();
        for (int i = 0; i < r.values.length; i++) fields.put(r.shape.fields[i], r.values[i]);
        return fields;
    }

    // Runs action, then after, even if action fails: then the error goes on as it was, once after has run
    public static void fn___ensure(Object action, Object after) {
        try {
            fn(action).call0();
        } finally {
            fn(after).call0();
        }
    }

    public static Object fn___catch(Object action) {
        try {
            fn(action).call0();
            return null;
        } catch (ZynExit e) {
            throw e;
        } catch (ZynException e) {
            return e.getMessage();
        } catch (StackOverflowError e) {
            return "Stack overflow. Is there a recursion without an end?";
        } catch (RuntimeException e) {
            return String.valueOf(e);
        }
    }

    // ---- Tasks, locks and conditions (std.concurrent) ----

    /** A task: a thread running a Zyn function, and how it ended. */
    static final class Task {
        boolean done, awaited;
        String error, fullError;
        @Override public String toString() { return "TaskHandle()"; }
    }

    static final class ZLock {
        final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
        @Override public String toString() { return "LockHandle()"; }
    }

    static final class ZCondition {
        final ZLock lock;
        final java.util.concurrent.locks.Condition condition;
        ZCondition(ZLock lock) { this.lock = lock; this.condition = lock.lock.newCondition(); }
        @Override public String toString() { return "ConditionHandle()"; }
    }

    /** Tasks still running, and tasks that failed (nothing may have awaited them), guarded by TASKS */
    private static final Object TASKS = new Object();
    private static int liveTasks = 0;
    private static final java.util.ArrayList<Task> failedTasks = new java.util.ArrayList<>();

    private static <T> T handle(Object value, Class<T> type) {
        if (!type.isInstance(value)) throw new ZynException("This isn't a handle made by std.concurrent");
        return type.cast(value);
    }

    public static Object fn___spawn(Object action) {
        Task t = new Task();
        synchronized (TASKS) { liveTasks++; }
        Thread thread = new Thread(null, () -> {
            String error = null, full = null;
            try {
                fn(action).call0();
            } catch (ZynExit e) {
                Zyn.flush();
                System.exit(e.code);
            } catch (ZynException e) {
                error = e.getMessage();
                full = Zyn.describe(e);
            } catch (StackOverflowError e) {
                error = "Stack overflow. Is there a recursion without an end?";
                full = Zyn.describe(e);
            } catch (RuntimeException e) {
                error = String.valueOf(e);
                full = Zyn.describe(e);
            }
            if (error != null) Zyn.traceSoFar(0);
            Profile.threadEnds();
            boolean unawaited;
            synchronized (t) {
                t.error = error;
                t.fullError = full;
                t.done = true;
                unawaited = error != null && !t.awaited;
                t.notifyAll();
            }
            synchronized (TASKS) {
                if (unawaited) failedTasks.add(t);
                liveTasks--;
                TASKS.notifyAll();
            }
        }, "zyn-task", 1L << 29);
        try {
            thread.start();
        } catch (OutOfMemoryError e) {
            synchronized (TASKS) { liveTasks--; }
            throw new ZynException("Can't start a task: the system has no room for another thread");
        }
        return t;
    }

    /** A task the program doesn't wait for when it ends, like std.system's watch for Ctrl+C */
    public static void fn___spawnBackground(Object action) {
        Thread thread = new Thread(null, () -> {
            try {
                fn(action).call0();
            } catch (ZynExit e) {
                Zyn.flush();
                System.exit(e.code);
            } catch (RuntimeException | StackOverflowError e) {
                Zyn.flush();
                System.err.println(Zyn.describe(e));
            }
        }, "zyn-background", 1L << 29);
        thread.setDaemon(true);
        thread.start();
    }

    private static volatile int caughtSignal = 0;
    private static int signalsCaught = 0; // 1 if they are, -1 if they can't be, under TASKS

    /** Waits up to [millis] for Ctrl+C or SIGTERM: the signal's number once one came, 0 if none has yet, or -1 where they can't be caught */
    public static long fn___signalWait(long millis) { return Profile.waiting(() -> signalWaitNow(millis)); }

    private static long signalWaitNow(long millis) {
        synchronized (TASKS) {
            if (signalsCaught == 0) signalsCaught = catchSignals() ? 1 : -1;
            if (signalsCaught < 0) return -1;
        }
        long end = System.nanoTime() + millis * 1_000_000L;
        while (caughtSignal == 0 && System.nanoTime() < end) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return caughtSignal;
    }

    // Through sun.misc.Signal, found by reflection so compiling this doesn't warn about it
    private static boolean catchSignals() {
        try {
            Class<?> signal = Class.forName("sun.misc.Signal");
            Class<?> handlerType = Class.forName("sun.misc.SignalHandler");
            java.lang.reflect.Method number = signal.getMethod("getNumber");
            Object handler = java.lang.reflect.Proxy.newProxyInstance(handlerType.getClassLoader(), new Class<?>[] {handlerType}, (proxy, method, args) -> {
                switch (method.getName()) {
                    case "handle": {
                        int n = (Integer) number.invoke(args[0]);
                        // A second one while the first is handled: stop now
                        if (caughtSignal != 0) Runtime.getRuntime().halt(128 + n);
                        caughtSignal = n;
                        return null;
                    }
                    case "hashCode": return System.identityHashCode(proxy);
                    case "equals": return proxy == args[0];
                    default: return "SignalHandler";
                }
            });
            java.lang.reflect.Method handle = signal.getMethod("handle", signal, handlerType);
            boolean any = false;
            for (String name : new String[] {"INT", "TERM"}) {
                try {
                    handle.invoke(null, signal.getConstructor(String.class).newInstance(name), handler);
                    any = true;
                } catch (ReflectiveOperationException | RuntimeException e) {
                    // Not a signal here (TERM on Windows)
                }
            }
            return any;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return false;
        }
    }

    public static Object fn___join(Object task) { return Profile.waiting(() -> joinNow(task)); }

    private static Object joinNow(Object task) {
        Task t = handle(task, Task.class);
        synchronized (t) {
            t.awaited = true;
            boolean interrupted = false;
            while (!t.done) {
                try {
                    t.wait();
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
            return t.error;
        }
    }

    public static boolean fn___taskDone(Object task) {
        Task t = handle(task, Task.class);
        synchronized (t) { return t.done; }
    }

    /**
     * Waits for every task, when the program has ended: the exit code, 70 if a task failed and nothing awaited it
     * (after printing its error), else [code].
     */
    public static int waitForTasks(int code, java.io.PrintStream errors) { return Profile.waiting(() -> waitForAll(code, errors)); }

    private static int waitForAll(int code, java.io.PrintStream errors) {
        String failure = null;
        synchronized (TASKS) {
            while (liveTasks > 0) {
                try {
                    TASKS.wait();
                } catch (InterruptedException e) {
                    break;
                }
            }
            for (Task t : failedTasks) {
                synchronized (t) {
                    if (!t.awaited) {
                        failure = t.fullError;
                        break;
                    }
                }
            }
        }
        if (failure == null) return code;
        Zyn.flush();
        errors.println(failure + "\n  (in a task that nothing awaited)");
        return 70;
    }

    public static Object fn___lockNew() { return new ZLock(); }

    public static void fn___lock(Object lock) {
        ZLock l = handle(lock, ZLock.class);
        if (l.lock.isHeldByCurrentThread()) throw new ZynException("This task holds the lock already: it would wait for itself forever");
        if (l.lock.tryLock()) return;
        Profile.waiting(() -> {
            l.lock.lock();
            return null;
        });
    }

    public static boolean fn___tryLock(Object lock) {
        ZLock l = handle(lock, ZLock.class);
        return !l.lock.isHeldByCurrentThread() && l.lock.tryLock();
    }

    public static void fn___unlock(Object lock) {
        ZLock l = handle(lock, ZLock.class);
        if (!l.lock.isHeldByCurrentThread()) throw new ZynException("unlock() was called by a task that doesn't hold the lock");
        l.lock.unlock();
    }

    public static Object fn___conditionNew(Object lock) { return new ZCondition(handle(lock, ZLock.class)); }

    public static boolean fn___conditionWait(Object condition, long millis) { return Profile.waiting(() -> conditionWaitNow(condition, millis)); }

    private static boolean conditionWaitNow(Object condition, long millis) {
        ZCondition c = handle(condition, ZCondition.class);
        if (!c.lock.lock.isHeldByCurrentThread()) throw new ZynException("wait() needs the condition's lock, but this task doesn't hold it");
        try {
            if (millis < 0) {
                c.condition.await();
                return true;
            }
            return c.condition.await(millis, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return true;
        }
    }

    public static void fn___conditionNotify(Object condition, boolean all) {
        ZCondition c = handle(condition, ZCondition.class);
        if (!c.lock.lock.isHeldByCurrentThread()) throw new ZynException("notify() needs the condition's lock, but this task doesn't hold it");
        if (all) c.condition.signalAll();
        else c.condition.signal();
    }

    public static long fn___cpuCount() { return Runtime.getRuntime().availableProcessors(); }

    // The task this thread runs, for __taskId: its thread's id (getId, as threadId is Java 19's)
    @SuppressWarnings("deprecation")
    public static long fn___taskId() { return Thread.currentThread().getId(); }

    public static void fn___fence() {
        java.lang.invoke.VarHandle.acquireFence();
        java.lang.invoke.VarHandle.releaseFence();
    }

    // ---- Network (std.http) ----------------------------------------------------------
    // Mirrors runtime/zyn_net.c and zyn_tls.c: same results, same messages.

    private static final class Conn {
        java.net.Socket socket;
        java.net.ServerSocket server;
        java.io.InputStream in;
        java.io.OutputStream out;
        long millis;
        /** When all must be over (System.nanoTime()), if there's a limit */
        long deadline;
        boolean hasDeadline;
        byte[] buf = new byte[16384];
        int start, len;
        boolean ended;
        /** How much was sent since something was received last: it may all still be waiting for the other side to take it. */
        volatile long sent;
    }

    private static final java.util.concurrent.ConcurrentHashMap<Long, Conn> CONNS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicLong NEXT_CONN = new java.util.concurrent.atomic.AtomicLong(1);

    private static long addConn(Conn c) {
        long id = NEXT_CONN.getAndIncrement();
        CONNS.put(id, c);
        return id;
    }

    private static Conn conn(long id) {
        Conn c = CONNS.get(id);
        if (c == null) throw new ZynException("This connection is closed");
        return c;
    }

    /** The milliseconds that the next wait on [c] may take: 0 once its deadline has passed, negative for no limit */
    private static long nextWait(Conn c) {
        if (!c.hasDeadline) return c.millis;
        long left = Math.max(0, (c.deadline - System.nanoTime()) / 1_000_000);
        return c.millis < 0 ? left : Math.min(left, c.millis);
    }

    private static int soTimeout(long millis) { return millis < 0 ? 0 : (int) Math.max(1, Math.min(millis, Integer.MAX_VALUE)); }

    private static String netReason(Exception e) {
        if (e instanceof java.net.SocketTimeoutException) return "it took too long";
        if (e instanceof java.net.NoRouteToHostException) return "it can't be reached";
        if (e instanceof java.net.BindException && String.valueOf(e.getMessage()).toLowerCase().contains("in use")) return "the port is already in use";
        String m = String.valueOf(e.getMessage()).toLowerCase();
        if (m.contains("refused")) return "connection refused";
        if (m.contains("reset") || m.contains("broken pipe")) return "the connection was reset";
        if (m.contains("unreachable")) return "it can't be reached";
        if (m.contains("permission denied") || m.contains("access denied")) return "permission denied";
        return reason(e);
    }

    private static Conn connected(java.net.Socket s, long millis) throws java.io.IOException {
        s.setTcpNoDelay(true);
        s.setSoTimeout(soTimeout(millis));
        Conn c = new Conn();
        c.socket = s;
        c.in = s.getInputStream();
        c.out = s.getOutputStream();
        c.millis = millis;
        return c;
    }

    /** ["ok", id] or ["err", message] */
    public static Object fn___netConnect(String host, long port, long millis) { return Profile.waiting(() -> netConnectNow(host, port, millis)); }

    private static Object netConnectNow(String host, long port, long millis) {
        java.net.InetAddress[] addresses;
        try {
            addresses = java.net.InetAddress.getAllByName(host);
        } catch (java.net.UnknownHostException e) {
            return okOr("err", "Can't find the address of " + host);
        }
        String why = "it can't be reached";
        long start = System.nanoTime();
        for (java.net.InetAddress a : addresses) {
            // (The limit is for all of its addresses together)
            long left = millis < 0 ? millis : Math.max(1, millis - (System.nanoTime() - start) / 1_000_000);
            java.net.Socket s = new java.net.Socket();
            try {
                s.connect(new java.net.InetSocketAddress(a, (int) port), soTimeout(left));
                return okOr("ok", Long.toString(addConn(connected(s, millis))));
            } catch (java.io.IOException | IllegalArgumentException e) {
                why = netReason(e);
                try { s.close(); } catch (java.io.IOException ignored) {}
            }
        }
        return okOr("err", "Can't connect to " + host + ":" + port + ": " + why);
    }

    public static void fn___netSetTimeout(long id, long millis) {
        Conn c = conn(id);
        c.millis = millis;
        try {
            if (c.socket != null) c.socket.setSoTimeout(soTimeout(millis));
        } catch (java.io.IOException e) {
            // closed: the next read says so
        }
    }

    /** Everything on the connection from now on must be over in [millis] (negative for no limit) */
    public static void fn___netSetDeadline(long id, long millis) {
        Conn c = conn(id);
        c.hasDeadline = millis >= 0;
        c.deadline = System.nanoTime() + Math.min(millis, 365L * 24 * 3600 * 1000) * 1_000_000;
    }

    /** Closes connections that take too long to take what is sent (a Java socket's writes have no timeout of their own) */
    private static final class Closer {
        static final java.util.concurrent.ScheduledThreadPoolExecutor TIMER = new java.util.concurrent.ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "zyn-net-timeouts");
            t.setDaemon(true);
            return t;
        });
        static { TIMER.setRemoveOnCancelPolicy(true); }
    }

    private static javax.net.ssl.SSLSocketFactory tlsFactory;
    private static String tlsSetupError;

    /** The trusted certificates are the JDK's, or the ones in SSL_CERT_FILE when it's set (as natively). */
    private static synchronized javax.net.ssl.SSLSocketFactory tlsFactory() {
        if (tlsFactory != null || tlsSetupError != null) return tlsFactory;
        String file = System.getenv("SSL_CERT_FILE");
        if (file == null || file.isEmpty()) {
            tlsFactory = (javax.net.ssl.SSLSocketFactory) javax.net.ssl.SSLSocketFactory.getDefault();
            return tlsFactory;
        }
        try (java.io.InputStream in = new java.io.FileInputStream(file)) {
            java.security.KeyStore store = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType());
            store.load(null, null);
            int n = 0;
            for (java.security.cert.Certificate cert : java.security.cert.CertificateFactory.getInstance("X.509").generateCertificates(in)) {
                store.setCertificateEntry("cert" + n++, cert);
            }
            if (n == 0) throw new java.security.cert.CertificateException("none");
            javax.net.ssl.TrustManagerFactory trust = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
            trust.init(store);
            javax.net.ssl.SSLContext context = javax.net.ssl.SSLContext.getInstance("TLS");
            context.init(null, trust.getTrustManagers(), null);
            tlsFactory = context.getSocketFactory();
        } catch (Exception e) {
            tlsSetupError = "There are no certificates in " + file + " (from SSL_CERT_FILE)";
        }
        return tlsFactory;
    }

    private static String tlsProblem(String host, Exception e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String m = String.valueOf(t.getMessage());
            String why = null;
            if (t instanceof java.security.cert.CertificateExpiredException) why = "it has expired";
            else if (t instanceof java.security.cert.CertificateNotYetValidException) why = "it isn't valid yet";
            else if (t instanceof java.security.cert.CertificateRevokedException) why = "it has been revoked";
            else if (m.contains("No subject alternative") || m.contains("No name matching")) why = "it's for another name";
            else if (t instanceof java.security.cert.CertPathBuilderException || m.contains("PKIX path")) why = "it isn't signed by an authority this system trusts";
            if (why != null) return "The certificate of " + host + " isn't trusted: " + why;
        }
        String m = String.valueOf(e.getMessage()).toLowerCase();
        if (m.contains("protocol_version") || m.contains("no appropriate protocol") || m.contains("cipher")) {
            return host + " and Zyn have no TLS version or cipher in common";
        }
        if (m.contains("handshake_failure") || m.contains("received fatal alert")) return host + " refused the secure connection";
        return "Can't make a secure connection to " + host + ": " + netReason(e);
    }

    /** Makes the connection a secure one (HTTPS), checking that the server is [host]: null if it worked, or why not */
    public static Object fn___netStartTls(long id, String host) { return Profile.waiting(() -> netStartTlsNow(id, host)); }

    private static Object netStartTlsNow(long id, String host) {
        Conn c = conn(id);
        javax.net.ssl.SSLSocketFactory factory = tlsFactory();
        if (factory == null) return tlsSetupError;
        try {
            javax.net.ssl.SSLSocket s = (javax.net.ssl.SSLSocket) factory.createSocket(c.socket, host, c.socket.getPort(), true);
            javax.net.ssl.SSLParameters params = s.getSSLParameters();
            params.setEndpointIdentificationAlgorithm("HTTPS");
            params.setApplicationProtocols(new String[] {"http/1.1"});
            s.setSSLParameters(params);
            s.setSoTimeout(soTimeout(nextWait(c)));
            s.startHandshake();
            c.socket = s;
            c.in = s.getInputStream();
            c.out = s.getOutputStream();
            return null;
        } catch (java.io.IOException e) {
            return tlsProblem(host, e);
        }
    }

    /** ["ok", id, port] or ["err", message] */
    public static Object fn___netListen(String host, long port) {
        java.net.InetAddress address = null;
        if (!host.isEmpty()) {
            try {
                address = java.net.InetAddress.getByName(host);
            } catch (java.net.UnknownHostException e) {
                return okOr("err", "Can't find the address of " + host);
            }
        }
        try {
            java.net.ServerSocket server = new java.net.ServerSocket();
            // (Not on Windows, where it would let two servers share a port, as natively)
            if (!System.getProperty("os.name", "").startsWith("Windows")) server.setReuseAddress(true);
            try {
                server.bind(new java.net.InetSocketAddress(address, (int) port), 128);
            } catch (java.io.IOException | IllegalArgumentException e) {
                server.close();
                return okOr("err", "Can't listen on port " + port + ": " + netReason(e));
            }
            Conn c = new Conn();
            c.server = server;
            c.millis = -1;
            return okOr("ok", Long.toString(addConn(c)), Integer.toString(server.getLocalPort()));
        } catch (java.io.IOException e) {
            return okOr("err", "Can't listen on port " + port + ": " + netReason(e));
        }
    }

    /** Waits up to [millis] for a connection: ["ok", id, address of the other side], ["timeout"] or ["err", message] */
    public static Object fn___netAccept(long id, long millis) { return Profile.waiting(() -> netAcceptNow(id, millis)); }

    private static Object netAcceptNow(long id, long millis) {
        Conn c = conn(id);
        if (c.server == null) return okOr("err", "Can't take a connection: this isn't a listening connection");
        try {
            c.server.setSoTimeout(soTimeout(millis));
            java.net.Socket s = c.server.accept();
            java.net.InetAddress from = s.getInetAddress();
            return okOr("ok", Long.toString(addConn(connected(s, 60000))), from == null ? "unknown" : from.getHostAddress());
        } catch (java.net.SocketTimeoutException e) {
            return okOr("timeout");
        } catch (java.io.IOException e) {
            return okOr("err", "Can't take a connection: " + netReason(e));
        }
    }

    /** Receives more into the connection's buffer: false at the end */
    private static boolean receiveMore(Conn c) {
        try {
            return receiveWithin(c, c.hasDeadline ? nextWait(c) : -1);
        } catch (java.net.SocketTimeoutException e) {
            throw new ZynException("The connection failed: it took too long to answer");
        }
    }

    /** The same, but waits [millis] at most (negative: as long as the socket's own limit says). */
    private static boolean receiveWithin(Conn c, long millis) throws java.net.SocketTimeoutException {
        if (c.ended) return false;
        if (c.start > 0) {
            System.arraycopy(c.buf, c.start, c.buf, 0, c.len - c.start);
            c.len -= c.start;
            c.start = 0;
        }
        if (c.len + 16384 > c.buf.length) c.buf = java.util.Arrays.copyOf(c.buf, c.buf.length * 2 + 16384);
        int n;
        try {
            if (c.in == null) throw new ZynException("This connection is closed");
            if (millis == 0) throw new java.net.SocketTimeoutException();
            if (millis > 0) c.socket.setSoTimeout(soTimeout(millis));
            n = c.in.read(c.buf, c.len, 16384);
        } catch (java.net.SocketTimeoutException e) {
            throw e;
        } catch (java.io.IOException e) {
            throw new ZynException("The connection failed: " + netReason(e));
        }
        if (n <= 0) {
            c.ended = true;
            return false;
        }
        c.len += n;
        c.sent = 0;
        return true;
    }

    private static String utf8(byte[] bytes, int from, int to) {
        return new String(bytes, from, to - from, java.nio.charset.StandardCharsets.UTF_8);
    }

    /** The next line, without its line break; null at the end */
    public static Object fn___netReadLine(long id) { return Profile.waiting(() -> netReadLineNow(id)); }

    private static Object netReadLineNow(long id) {
        Conn c = conn(id);
        int searched = c.start;
        for (;;) {
            int nl = -1;
            for (int i = searched; i < c.len; i++) {
                if (c.buf[i] == '\n') {
                    nl = i;
                    break;
                }
            }
            if (nl >= 0 || (c.ended && c.len > c.start)) {
                int end = nl >= 0 ? nl : c.len;
                int textEnd = end > c.start && c.buf[end - 1] == '\r' ? end - 1 : end;
                String text = utf8(c.buf, c.start, textEnd);
                c.start = nl >= 0 ? end + 1 : end;
                return text;
            }
            if (c.len - c.start > 1048576) throw new ZynException("The connection sent a line longer than 1 MB");
            int pending = c.len - c.start;
            if (!receiveMore(c) && c.len == c.start) return null;
            searched = c.start + pending;
        }
    }

    /** [count] bytes as text (fewer if the connection ends first), or everything until it ends if [count] is negative */
    public static String fn___netRead(long id, long count) { return Profile.waiting(() -> netReadNow(id, count)); }

    private static String netReadNow(long id, long count) {
        byte[] data = netReadRaw(id, count);
        return utf8(data, 0, data.length);
    }

    public static Object fn___netReadBytes(long id, long count) { return Profile.waiting(() -> netReadBytesNow(id, count)); }

    private static Object netReadBytesNow(long id, long count) {
        return new Bytes(netReadRaw(id, count));
    }

    /** [count] bytes once they've come (fewer if the connection ends first), or null if they don't within [millis]. */
    public static Object fn___netTryRead(long id, long count, long millis) { return Profile.waiting(() -> netTryReadNow(id, count, millis)); }

    private static Object netTryReadNow(long id, long count, long millis) {
        Conn c = conn(id);
        long end = System.nanoTime() + millis * 1_000_000;
        try {
            while (c.len - c.start < count) {
                if (!receiveWithin(c, Math.max(1, (end - System.nanoTime()) / 1_000_000))) break;
            }
        } catch (java.net.SocketTimeoutException e) {
            return null;
        } finally {
            fn___netSetTimeout(id, c.millis);
        }
        return new Bytes(netReadRaw(id, Math.min(count, c.len - c.start)));
    }

    private static byte[] netReadRaw(long id, long count) {
        Conn c = conn(id);
        while (count < 0 || c.len - c.start < count) {
            if (!receiveMore(c)) break;
        }
        int have = c.len - c.start;
        int n = count < 0 || count > have ? have : (int) count;
        byte[] data = java.util.Arrays.copyOfRange(c.buf, c.start, c.start + n);
        c.start += n;
        return data;
    }

    /** Sends [text]: null if it worked, or why not */
    public static Object fn___netWrite(long id, String text) { return Profile.waiting(() -> netWriteNow(id, text)); }

    private static Object netWriteNow(long id, String text) {
        return netWriteRaw(id, text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public static Object fn___netWriteBytes(long id, Object bytes) { return Profile.waiting(() -> netWriteBytesNow(id, bytes)); }

    private static Object netWriteBytesNow(long id, Object bytes) {
        return netWriteRaw(id, ((Bytes) bytes).data);
    }

    private static Object netWriteRaw(long id, byte[] data) {
        Conn c = conn(id);
        if (c.out == null) return "The connection failed: this isn't a connection that can send";
        long most = nextWait(c);
        if (most == 0) return "The connection failed: it took too long to take what was sent";
        java.util.concurrent.atomic.AtomicBoolean late = new java.util.concurrent.atomic.AtomicBoolean();
        // (What fits in the system's buffer is sent without a wait)
        c.sent += data.length;
        java.util.concurrent.ScheduledFuture<?> timer = most < 0 || c.sent < 8192 ? null : Closer.TIMER.schedule(() -> {
            late.set(true);
            try { c.socket.close(); } catch (java.io.IOException ignored) {}
        }, most, java.util.concurrent.TimeUnit.MILLISECONDS);
        try {
            c.out.write(data);
            c.out.flush();
            return null;
        } catch (java.io.IOException e) {
            return "The connection failed: " + (late.get() ? "it took too long to take what was sent" : netReason(e));
        } finally {
            if (timer != null) timer.cancel(false);
        }
    }

    public static void fn___netClose(long id) {
        Conn c = CONNS.remove(id);
        if (c == null) return;
        try {
            if (c.socket != null) c.socket.close();
            if (c.server != null) c.server.close();
        } catch (java.io.IOException e) {
            // closed anyway
        }
    }
}
