package zyn.runtime;

/**
 * A function value: a lambda, or a fn used as a value. Arguments and results are objects
 * (numbers boxed). Each lambda class overrides the call method for its number of parameters.
 */
public abstract class Fn {
    /** An argument a call of a nested fn leaves out: the fn works out its default. Never a value a program can see. */
    public static final Object MISSING = new Object();

    public final String name;

    protected Fn(String name) {
        this.name = name;
    }

    public Object call0() { throw arity(0); }
    public Object call1(Object a) { throw arity(1); }
    public Object call2(Object a, Object b) { throw arity(2); }
    public Object call3(Object a, Object b, Object c) { throw arity(3); }
    /** For more than 3 arguments. */
    public Object callN(Object[] args) { throw arity(args.length); }

    private ZynException arity(int n) {
        return new ZynException("'" + name + "' can't be called with " + n + " argument" + (n == 1 ? "" : "s"));
    }

    @Override
    public String toString() {
        return name.equals("<lambda>") ? "<lambda>" : "<fn " + name + ">";
    }
}
