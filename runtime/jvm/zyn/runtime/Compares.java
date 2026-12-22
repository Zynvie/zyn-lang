package zyn.runtime;

/** A class with an {@code operator fn compareTo} for its own type: sorting, min and max use it. */
public interface Compares {
    long zyn$compareTo(Object other);
}
