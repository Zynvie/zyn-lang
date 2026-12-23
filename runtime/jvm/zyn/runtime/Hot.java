package zyn.runtime;

import java.lang.invoke.MethodHandles;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * Runs what a program's new code needs to run once, while the program is being debugged (hotReload in
 * compiler/java/ZynDebug.java). The debugger can put new code into loaded classes, but to run something it needs a
 * thread, and the program's own may all be waiting. So there's one for that.
 */
public final class Hot {
    /** What to do, one thing a line, set by the debugger; null again when it's done */
    public static volatile String task;
    /** What went wrong with the last task, if anything did */
    public static volatile String problem;

    private static boolean started;

    private Hot() {}

    public static synchronized void start() {
        if (started) return;
        started = true;
        Thread thread = new Thread(null, Hot::run, "zyn-hot", 1L << 26);
        thread.setDaemon(true);
        thread.start();
    }

    private static void run() {
        while (true) {
            String now = task;
            if (now == null) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    return;
                }
                continue;
            }
            problem = null;
            List<String[]> classes = new ArrayList<>();
            for (String line : now.split("\n")) {
                String[] words = line.split(" ");
                if (words[0].equals("define")) classes.add(words);
                else step(words);
            }
            define(classes);
            task = null;
        }
    }

    private static void step(String[] words) {
        try {
            if (words[0].equals("link")) {
                // The JVM may have loaded a class without linking it, which the debugger isn't told of. (Asking for its
                // fields links it, and doesn't run its code.) A class that's new isn't found
                try {
                    find(words[1], false).getDeclaredFields();
                } catch (ClassNotFoundException | LinkageError ignored) {
                }
            } else if (words[0].equals("init")) {
                // A file that's new in the program: its top-level code
                find(words[1], true).getMethod("zyn$init").invoke(null);
            } else {
                // What's new in the file with the class words[2] (its own code may not have started yet)
                Class<?> file = find(words[2], false);
                while (!file.getField("zyn$started").getBoolean(null)) Thread.sleep(5);
                find(words[1], true).getMethod("zyn$again").invoke(null);
            }
        } catch (InvocationTargetException e) {
            failed(e.getCause());
        } catch (Throwable e) {
            failed(e);
        }
    }

    /** Runs [code], a file's new top-level code. An error in it is shown, and the program goes on */
    static void failed(Throwable e) {
        if (e instanceof ZynExit exit) {
            Zyn.STDOUT.flush();
            System.exit(exit.code);
        }
        Zyn.STDOUT.flush();
        System.err.println(Zyn.describe(e));
    }

    private static Class<?> find(String name, boolean initialize) throws ClassNotFoundException {
        return Class.forName(name, initialize, Hot.class.getClassLoader());
    }

    /** Adds classes to the program: each a class next to it (in its package), and its bytes. In any order */
    private static void define(List<String[]> classes) {
        String why = null;
        List<String[]> left = classes;
        while (!left.isEmpty()) {
            List<String[]> again = new ArrayList<>();
            for (String[] c : left) {
                try {
                    MethodHandles.privateLookupIn(find(c[1], false), MethodHandles.lookup()).defineClass(Base64.getDecoder().decode(c[2]));
                } catch (NoClassDefFoundError e) {
                    // It extends one of the others
                    again.add(c);
                    why = e.toString();
                } catch (Throwable e) {
                    problem = e.toString();
                    return;
                }
            }
            if (again.size() == left.size()) {
                problem = why;
                return;
            }
            left = again;
        }
    }
}
