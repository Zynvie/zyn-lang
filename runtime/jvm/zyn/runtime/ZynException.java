package zyn.runtime;

/** An error in a running Zyn program, like "Division by zero". [kind] is "Runtime error", "Panic", ... */
public class ZynException extends RuntimeException {
    public final String kind;

    public ZynException(String kind, String message) {
        super(message);
        this.kind = kind;
    }

    public ZynException(String message) {
        this("Runtime error", message);
    }
}
