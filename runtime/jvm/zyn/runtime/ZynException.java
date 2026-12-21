package zyn.runtime;

/** An error in a running Zyn program, like "Division by zero". [kind] is "Runtime error", "Panic", ... */
public class ZynException extends RuntimeException {
    public final String kind;
    /** Where the error is ("file.zyn:12"), when it isn't where it was thrown */
    public String location;

    public ZynException(String kind, String message) {
        super(message);
        this.kind = kind;
    }

    public ZynException(String message) {
        this("Runtime error", message);
    }
}
