package zyn.runtime;

/** A shared box for a `var` that a lambda captures, so both see each other's changes. */
public final class Ref {
    public Object value;

    public Ref(Object value) {
        this.value = value;
    }

    /** This cell, for a variable that a nested fn uses, which the fn may be called before (its `let` fills in the cell). */
    public Ref ready(String name) {
        checkSet(value != Fn.MISSING, name);
        return this;
    }

    /** For a top-level variable that a function may use before its line has run: [set] says whether it has. */
    public static void checkSet(boolean set, String name) {
        if (!set) throw new ZynException("'" + name + "' is used before it has a value: the line that declares it hasn't run yet");
    }

    /** The value of a top-level variable that may not have one yet (see checkSet). */
    public static <T> T checked(boolean set, String name, T value) {
        checkSet(set, name);
        return value;
    }

    public static long checked(boolean set, String name, long value) {
        checkSet(set, name);
        return value;
    }

    public static double checked(boolean set, String name, double value) {
        checkSet(set, name);
        return value;
    }

    public static boolean checked(boolean set, String name, boolean value) {
        checkSet(set, name);
        return value;
    }

    public static char checked(boolean set, String name, char value) {
        checkSet(set, name);
        return value;
    }

    public static int checked(boolean set, String name, int value) {
        checkSet(set, name);
        return value;
    }
}
