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

    public String[] letters(String word) {
        return word.split("");
    }

    public static String join(String[] parts) {
        return String.join("+", parts);
    }
}
