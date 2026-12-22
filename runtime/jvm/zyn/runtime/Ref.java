package zyn.runtime;

/** A shared box for a `var` that a lambda captures, so both see each other's changes. */
public final class Ref {
    public Object value;

    public Ref(Object value) {
        this.value = value;
    }

    /** This cell, for a variable that a nested fn uses, which the fn may be called before (its `let` fills in the cell). */
    public Ref ready(String name) {
        if (value == Fn.MISSING) throw new ZynException("Unknown variable '" + name + "'");
        return this;
    }
}
