package zyn.runtime;

import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * zyn profile on the JVM: how often each of the program's functions ran, and for how long. The same as
 * runtime/zyn_profile.c, whose comments say how it works.
 */
public final class Profile {
    private Profile() {}

    /** The file to write the profile to when the program ends. Null in a program that isn't profiled. */
    private static final String TO = System.getenv("ZYN_PROFILE_TO");
    static final boolean ON = TO != null;

    private static final class Node {
        final int fn;
        final Node outer;
        final List<Node> inner = new ArrayList<>();
        long calls, made, own, waited;

        Node(int fn, Node outer) {
            this.fn = fn;
            this.outer = outer;
        }

        Node inside(int called) {
            for (Node n = this; n != null; n = n.outer) {
                if (n.fn == called) return n;
            }
            for (int i = 0; i < inner.size(); i++) {
                if (inner.get(i).fn == called) return inner.get(i);
            }
            Node made = new Node(called, this);
            inner.add(made);
            return made;
        }
    }

    private static final class Whole {
        long total, times, callsIn, started, callsThen, active;
    }

    /** What counts a thread's calls. */
    private static final class Counter {
        final Node root = new Node(0, null);
        Node now = root;
        Whole[] wholes = new Whole[64];
        /** The calls that are running: each one's function, and what ran before it. */
        int[] fns = new int[64];
        Node[] before = new Node[64];
        int depth = 0;
        long last = System.nanoTime();
        long waited, waitsSince, calls;
        int waiting;
        boolean free;

        long count() {
            long time = System.nanoTime() - waited;
            now.own += time - last;
            last = time;
            return time;
        }

        void enter(int fn) {
            long time = count();
            if (depth == fns.length) {
                fns = java.util.Arrays.copyOf(fns, depth * 2);
                before = java.util.Arrays.copyOf(before, depth * 2);
            }
            fns[depth] = fn;
            before[depth] = now;
            depth++;
            now.made++;
            now = now.inside(fn);
            now.calls++;
            if (fn >= wholes.length) wholes = java.util.Arrays.copyOf(wholes, fn * 2);
            Whole w = wholes[fn];
            if (w == null) w = wholes[fn] = new Whole();
            if (w.active++ == 0) {
                w.started = time;
                w.callsThen = calls;
                w.times++;
            }
            calls++;
        }

        void leave() {
            long time = count();
            depth--;
            Whole w = wholes[fns[depth]];
            if (--w.active == 0) {
                w.total += time - w.started;
                w.callsIn += calls - w.callsThen;
            }
            now = before[depth];
            before[depth] = null;
        }
    }

    private static final ArrayDeque<Counter> counters = new ArrayDeque<>();
    private static final ThreadLocal<Counter> mine = new ThreadLocal<>();

    static {
        if (ON) Runtime.getRuntime().addShutdownHook(new Thread(Profile::write));
    }

    private static Counter here() {
        Counter c = mine.get();
        if (c != null) return c;
        synchronized (counters) {
            for (Counter old : counters) {
                if (old.free) {
                    c = old;
                    break;
                }
            }
            if (c == null) {
                c = new Counter();
                counters.add(c);
            }
            c.free = false;
            c.last = System.nanoTime() - c.waited;
        }
        mine.set(c);
        return c;
    }

    public static void enter(int fn) {
        here().enter(fn);
    }

    public static void leave() {
        here().leave();
    }

    /** A wait starts, or ends (one can be inside another): it isn't counted as the function's time. */
    static void waits(boolean starts) {
        Counter c = here();
        if (starts) {
            if (c.waiting++ == 0) {
                c.count();
                c.waitsSince = System.nanoTime();
            }
        } else if (--c.waiting == 0) {
            long time = System.nanoTime() - c.waitsSince;
            c.waited += time;
            c.now.waited += time;
        }
    }

    /** What [work], which may wait for a while, gives: how long it takes isn't counted as the function's time. */
    static <T> T waiting(java.util.function.Supplier<T> work) {
        // What the program printed shows before it waits, also where that goes to a file or another program
        Zyn.flush();
        if (!ON) return work.get();
        waits(true);
        try {
            return work.get();
        } finally {
            waits(false);
        }
    }

    /** The program's own code starts to run (once the standard library is ready): its time counts from now on. */
    public static void codeStarts() {
        if (ON) here();
    }

    /** The thread ends: a new one goes on counting where it did. */
    static void threadEnds() {
        if (!ON) return;
        Counter c = mine.get();
        if (c == null) return;
        while (c.depth > 0) c.leave();
        c.count();
        synchronized (counters) {
            c.free = true;
        }
        mine.remove();
    }

    private static void write() {
        try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(Path.of(TO), StandardCharsets.UTF_8))) {
            synchronized (counters) {
                boolean first = true;
                for (Counter c : counters) {
                    if (c.waiting > 0) {
                        long time = System.nanoTime() - c.waitsSince;
                        c.waited += time;
                        c.now.waited += time;
                    }
                    long time = c.free ? c.last : c.count();
                    out.print(first ? "main\n" : "task\n");
                    first = false;
                    for (int fn = 0; fn < c.wholes.length; fn++) {
                        Whole w = c.wholes[fn];
                        if (w == null) continue;
                        long more = w.active > 0 ? time - w.started : 0;
                        long moreCalls = w.active > 0 ? c.calls - w.callsThen : 0;
                        out.print("total " + fn + " " + (w.total + more) + " " + w.times + " " + (w.callsIn + moreCalls) + "\n");
                    }
                    writeNode(out, c.root, 0);
                }
            }
            out.print(measured());
        } catch (java.io.IOException e) {
            System.err.println("Can't write the profile: " + e.getMessage());
        }
    }

    /** The line with what counting a call takes, in picoseconds. */
    private static String measured() {
        long in = 0;
        long around = 0;
        long best = Long.MAX_VALUE;
        for (int round = 0; round < 40; round++) {
            Counter c = new Counter();
            for (int i = 0; i < 5000; i++) {
                c.enter(1);
                c.leave();
            }
            long inner = c.now.inner.get(0).own;
            if (inner + c.now.own < best) {
                best = inner + c.now.own;
                in = inner * 1000 / 5000;
                around = c.now.own * 1000 / 5000;
            }
        }
        return "call " + in + " " + around + "\n";
    }

    private static void writeNode(PrintWriter out, Node n, int depth) {
        out.print("node " + depth + " " + n.fn + " " + n.calls + " " + n.made + " " + n.own + " " + n.waited + "\n");
        for (Node c : new ArrayList<>(n.inner)) writeNode(out, c, depth + 1);
    }
}
