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

    // ---- Printing ----------------------------------------------------------

    public static void print(String text) { output.accept(text); }
    public static void println(String text) { output.accept(text + "\n"); }
    public static void println() { output.accept("\n"); }

    /** How values print, matching the interpreter. */
    public static String str(Object value) {
        if (value == null) return "null";
        if (value == Unit.INSTANCE) return "Unit";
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
    private static ZynException overflow() { return new ZynException("Int overflow: the result is too large"); }

    // ---- Starting a program --------------------------------------------------

    /**
     * Runs a compiled program's `zyn$run` method on a thread with a big stack, and turns errors
     * into Zyn-style messages and exit codes. Used by the generated `main(String[])`.
     */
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
            return 0;
        } catch (InvocationTargetException wrapped) {
            Throwable e = wrapped.getCause();
            errors.println(describe(e));
            return 70;
        } catch (ReflectiveOperationException e) {
            errors.println("Internal error in Zyn: " + e);
            return 71;
        }
    }

    /** "Runtime error: Division by zero\n  --> bench.zyn:5" using the Zyn line from the stack trace. */
    public static String describe(Throwable e) {
        String message;
        if (e instanceof ZynException z) message = z.kind + ": " + z.getMessage();
        else if (e instanceof StackOverflowError) message = "Runtime error: Stack overflow. Is there a recursion without an end?";
        else message = "Runtime error: " + e;
        for (StackTraceElement frame : e.getStackTrace()) {
            String file = frame.getFileName();
            if (file != null && file.endsWith(".zyn") && frame.getLineNumber() > 0) {
                return message + "\n  --> " + file + ":" + frame.getLineNumber();
            }
        }
        return message;
    }
}
