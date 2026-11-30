package demo;

/** A class for Zyn programs to use and extend. */
public class Greeter {
    protected String prefix;
    public int count = 0;
    public static int created = 0;

    public Greeter(String prefix) {
        this.prefix = prefix;
        created++;
    }

    public String greet(String name) {
        count++;
        return prefix + ", " + name + hook();
    }

    protected String hook() {
        return "";
    }

    public int twice(int x) {
        return x * 2;
    }

    public long sum(int... numbers) {
        long total = 0;
        for (int n : numbers) total += n;
        return total;
    }

    public static String shout(String s) {
        return s.toUpperCase();
    }

    @Nullable
    public String maybe(boolean yes) {
        return yes ? "yes" : null;
    }

    public String broken() {
        return null;
    }

    public @demo.jetbrains.Nullable String later() {
        return null;
    }

    public String getTitle() {
        return prefix + "!";
    }

    public boolean isFriendly() {
        return true;
    }

    /** Overloads that both take a lambda: which one runs depends on how many parameters the lambda has. */
    public static String either(Runnable r) {
        r.run();
        return "runnable";
    }

    public static String either(java.util.function.Consumer<String> c) {
        c.accept("value");
        return "consumer";
    }

    /** Calls a Zyn object's method from Java, the way a server calls a plugin. */
    public static Object callFromJava(String className, String method) throws Exception {
        Class<?> c = Class.forName(className, true, Thread.currentThread().getContextClassLoader());
        Object o = c.getConstructor().newInstance();
        return c.getMethod(method).invoke(o);
    }

    public String[] letters(String word) {
        return word.split("");
    }

    public static String join(String[] parts) {
        return String.join("+", parts);
    }
}
