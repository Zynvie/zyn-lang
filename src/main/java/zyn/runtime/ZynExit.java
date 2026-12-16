package zyn.runtime;

/** exit(code) in a running Zyn program: unwinds to where the program was started, which ends with [code]. */
public final class ZynExit extends RuntimeException {
    public final int code;

    public ZynExit(int code) {
        super("exit(" + code + ")", null, false, true); // the stack trace finds the line, for a test that calls exit
        this.code = code;
    }
}
