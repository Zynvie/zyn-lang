package zyn.runtime;

/** A shared box for a `var` that a lambda captures, so both see each other's changes. */
public final class Ref {
    public Object value;

    public Ref(Object value) {
        this.value = value;
    }
}
