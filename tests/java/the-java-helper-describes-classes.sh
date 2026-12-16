# zyn-compiler learns about Java classes from its Java helper: what it says about a few classes of a jar's
# (methods sorted, as Java lists them in no particular order)
mkdir -p src/demo/ann src/dep classes
cat > src/demo/ann/Nullable.java <<'JAVA'
package demo.ann;
// Kept only in the class file, as JetBrains' is: only the class file says a result may be null
@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.CLASS)
public @interface Nullable {}
JAVA
cat > src/demo/ann/NotNull.java <<'JAVA'
package demo.ann;
@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.CLASS)
public @interface NotNull {}
JAVA
cat > src/demo/Box.java <<'JAVA'
package demo;
import demo.ann.*;
public class Box<T extends Comparable<T>> {
    public static final int LIMIT = 10;
    public @Nullable String label;
    protected T item;
    public Box(T item) { this.item = item; }
    protected Box() {}
    public @Nullable T get() { return item; }
    public void set(@NotNull T item) { this.item = item; }
    public static <A extends Comparable<A>> Box<A> of(A... items) { return new Box<>(items[0]); }
    public java.util.List<? extends T> all(java.util.Map<String, ? super T> m) { return null; }
    public int[][] grid() { return null; }
    public enum Size { SMALL, LARGE }
    public interface Opener { String open(Box<?> b); }
}
JAVA
cat > src/dep/Gone.java <<'JAVA'
package dep;
public class Gone {}
JAVA
cat > src/demo/Uses.java <<'JAVA'
package demo;
public class Uses { public dep.Gone gone() { return null; } }
JAVA
javac -nowarn -d classes $(find src -name '*.java') 2>&1 | grep -v "^Picked up\|^Note:"
rm classes/dep/Gone.class
for c in demo.Box demo.Box.Size demo.Box\$Opener demo.Uses demo.Nope; do
    CLASSPATH=classes $ZYN java-class "$c" > out.txt 2>&1
    echo "$c: exit $?"
    head -1 out.txt
    tail -n +2 out.txt | grep -v "fn \(wait\|notify\|notifyAll\|getClass\|hashCode\|equals\|toString\|describeConstable\|compareTo\|getDeclaringClass\|ordinal\|name\|valueOf\)(" | sort
done
