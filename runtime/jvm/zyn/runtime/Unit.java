package zyn.runtime;

/** Zyn's Unit value, for when "nothing" has to be stored as a value (`let r = println()`). */
public final class Unit {
    public static final Unit INSTANCE = new Unit();
    private Unit() {}
    @Override public String toString() { return "Unit"; }
}
