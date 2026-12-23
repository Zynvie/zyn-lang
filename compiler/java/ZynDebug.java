import com.sun.jdi.AbsentInformationException;
import com.sun.jdi.ArrayReference;
import com.sun.jdi.BooleanType;
import com.sun.jdi.BooleanValue;
import com.sun.jdi.Bootstrap;
import com.sun.jdi.ByteValue;
import com.sun.jdi.CharType;
import com.sun.jdi.CharValue;
import com.sun.jdi.ClassType;
import com.sun.jdi.DoubleType;
import com.sun.jdi.DoubleValue;
import com.sun.jdi.Field;
import com.sun.jdi.FloatType;
import com.sun.jdi.FloatValue;
import com.sun.jdi.IncompatibleThreadStateException;
import com.sun.jdi.IntegerType;
import com.sun.jdi.IntegerValue;
import com.sun.jdi.LocalVariable;
import com.sun.jdi.Location;
import com.sun.jdi.LongType;
import com.sun.jdi.LongValue;
import com.sun.jdi.Method;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.ShortValue;
import com.sun.jdi.StackFrame;
import com.sun.jdi.StringReference;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.Type;
import com.sun.jdi.VMDisconnectedException;
import com.sun.jdi.Value;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.connect.AttachingConnector;
import com.sun.jdi.connect.Connector;
import com.sun.jdi.connect.ListeningConnector;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.ClassPrepareEvent;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.EventSet;
import com.sun.jdi.event.ExceptionEvent;
import com.sun.jdi.event.MethodEntryEvent;
import com.sun.jdi.event.StepEvent;
import com.sun.jdi.event.VMDeathEvent;
import com.sun.jdi.event.VMDisconnectEvent;
import com.sun.jdi.event.VMStartEvent;
import com.sun.jdi.request.BreakpointRequest;
import com.sun.jdi.request.ClassPrepareRequest;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.EventRequestManager;
import com.sun.jdi.request.ExceptionRequest;
import com.sun.jdi.request.MethodEntryRequest;
import com.sun.jdi.request.StepRequest;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/*
 * Zyn's debugger for programs that run on the JVM (those that use Java classes): `zyn dap` hands the editor over
 * to it, through the Java Debug Interface. It speaks the Debug Adapter Protocol on stdin and stdout, like `zyn dap`,
 * which has already answered the editor's initialize request:
 *
 *     java -cp <this folder> ZynDebug <session.json>
 *
 * The session file says how to go on: the launch (or attach) request to answer, the java command that runs the
 * program, where its .zyn files are, the breakpoints the editor set so far, and the messages zyn read but didn't
 * handle. Then it reads the editor's messages itself.
 *
 * Launching, it starts the program's JVM with the debugging agent, which connects back to it. Attaching, it
 * connects to a JVM that was started with the agent listening (a server with a plugin, say):
 *
 *     java -agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=5005 -jar server.jar
 *
 * Zyn's JVM backend puts the .zyn file and its lines into the class files, so breakpoints and the stack are in
 * terms of the .zyn files. A Zyn local `total` is the Java local total$3; lambdas are classes extending
 * zyn.runtime.Fn, whose captured values are fields val$total$3; data values are zyn.runtime.Record.
 */
public class ZynDebug {
    public static void main(String[] args) throws Exception {
        @SuppressWarnings("unchecked")
        Map<String, Object> config = (Map<String, Object>) Json.parse(Files.readString(Path.of(args[0]), StandardCharsets.UTF_8));
        new ZynDebug(config, args[0]).run();
    }

    // The packages whose code isn't stepped into
    static final String[] LIBRARY_CODE = {"java.*", "javax.*", "jdk.*", "sun.*", "com.sun.*", "zyn.runtime.*", "zyn.engine.*"};

    // The prelude's source has no file: it's sent when the editor asks for it
    static final int PRELUDE_REFERENCE = 1;

    final Map<String, Object> config;
    // The file the config came from: a restart leaves what it knows next to it
    final String configPath;
    // The exit code that tells zyn dap to launch the program again (after checking it again)
    static final int RESTART_EXIT = 75;
    volatile boolean restarting;
    // Messages read after a restart was asked for, for the next session
    final List<Object> leftOver = Collections.synchronizedList(new ArrayList<>());
    // The launch's request was answered before (by the session this one restarts)
    boolean answered;
    final BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
    final OutputStream out = new FileOutputStream(FileDescriptor.out);
    int seq;
    boolean done;

    VirtualMachine vm;
    Process process;
    boolean attaching;
    String root;
    String mainName;
    String mainPath;
    String preludeName;
    String preludeText;
    boolean configured;
    boolean started;
    boolean ended;
    boolean noDebug;
    boolean stopOnEntry;
    boolean inputEnded;
    // Requests that came while the program ran, for when it stops (or ends); after a pause, everything waits for it
    final List<Map<String, Object>> deferred = new ArrayList<>();
    boolean pausing;
    final java.util.Timer timer = new java.util.Timer(true);
    // The start of the launched JVM, held until the editor has set its breakpoints
    EventSet startSet;
    boolean vmStarted;

    // Breakpoints by file (see key), and the functions to stop in
    final Map<String, List<Bp>> breakpoints = new HashMap<>();
    final List<Bp> functionBreakpoints = new ArrayList<>();
    // The frame of each scope's variablesReference, to change its variables
    final Map<Integer, FrameRef> scopeFrames = new HashMap<>();
    int nextBreakpointId;
    boolean breakOnUncaught = true;
    boolean breakOnCaught;
    ExceptionRequest exceptionRequest;
    MethodEntryRequest entryRequest;
    boolean entryStep;  // stepping to the program's first line, to stop there (stopOnEntry)

    // New code for the program while it runs: zyn dap compiles it, asked with a file in this folder (1.ask, answered in
    // 1.answer; empty if it can't). Where new classes go for the program to find them (empty when attached)
    String hotFolder;
    String hotClasses;
    final ArrayDeque<Map<String, Object>> reloads = new ArrayDeque<>();
    Map<String, Object> reloading;  // the request that's being answered
    int reloadNumber;
    int answerTries;   // how often its answer couldn't be read
    boolean tookLast;  // the program runs the last new code it was given
    MethodEntryRequest hotEntry;
    Runnable hotThen;
    boolean showsAgain;  // the editor can ask for the variables again
    // The frames that run code from before a reload, which the JVM only knows as obsolete: by thread, and by how many frames
    // are under them
    final Map<Long, Map<Integer, Map<String, Object>>> oldFrames = new HashMap<>();

    // The loaded classes of each .zyn file (by key), and the file of each
    final Map<String, List<ReferenceType>> classes = new HashMap<>();
    final Map<ReferenceType, String> fileOf = new HashMap<>();
    final Map<ReferenceType, Boolean> fnClasses = new HashMap<>();

    // While stopped: the events that stopped it (null after a pause), its thread
    boolean stopped;
    EventSet stopSet;
    ThreadReference stopThread;
    // How it goes on after a step that ended in code without a .zyn line
    int stepDepth = StepRequest.STEP_OVER;
    ObjectReference lastException;
    String lastKind;
    String lastMessage;
    boolean lastCaught;
    // variablesReference n is handles.get(n - 1): a List<Var>, or a Value whose parts to show
    final List<Object> handles = new ArrayList<>();
    // frameId n is frames.get(n - 1)
    final List<FrameRef> frames = new ArrayList<>();
    final Map<Long, Integer> threadIds = new HashMap<>();
    final List<ThreadReference> threads = new ArrayList<>();
    // The thread that runs code for the debugger (a toString()): its events don't stop it
    volatile ThreadReference invoking;

    // The program's output, as it comes
    final Object outputLock = new Object();
    final Map<String, ByteArrayOutputStream> outputs = new LinkedHashMap<>();
    long lastOutput;
    final List<Pump> pumps = new ArrayList<>();

    static class Bp {
        final int id;
        final int line;
        final String condition;
        final String hitCondition;
        final String logMessage;
        // A function breakpoint's function (area, or Shape.area); null for a line's
        String function;
        int hits;
        final List<BreakpointRequest> requests = new ArrayList<>();

        Bp(int id, int line, String condition, String hitCondition, String logMessage) {
            this.id = id;
            this.line = line;
            this.condition = condition;
            this.hitCondition = hitCondition;
            this.logMessage = logMessage;
        }

        static Bp ofFunction(int id, String function, String condition, String hitCondition) {
            Bp bp = new Bp(id, 0, condition, hitCondition, null);
            bp.function = function;
            return bp;
        }
    }

    record FrameRef(ThreadReference thread, int depth) {}

    // A named value to show: a local, a field, a list's item, ...
    record Var(String name, Value value) {}

    // Handling a message from the editor (a restart hands those still waiting to the next session)
    final class Handling implements Runnable {
        final Object message;

        Handling(Object message) {
            this.message = message;
        }

        public void run() {
            handle(objOf(message));
        }
    }

    ZynDebug(Map<String, Object> config, String configPath) {
        this.config = config;
        this.configPath = configPath;
    }

    // ---- Running ----

    void run() throws Exception {
        seq = intOf(config.get("seq"), 1);
        attaching = "attach".equals(config.get("mode"));
        root = strOf(config.get("root"));
        mainName = strOf(config.get("mainName"));
        mainPath = strOf(config.get("mainPath"));
        preludeName = strOf(config.get("preludeName"));
        preludeText = strOf(config.get("prelude"));
        configured = Boolean.TRUE.equals(config.get("configured"));
        noDebug = Boolean.TRUE.equals(config.get("noDebug"));
        stopOnEntry = Boolean.TRUE.equals(config.get("stopOnEntry")) && !noDebug;
        breakOnUncaught = !Boolean.FALSE.equals(config.get("breakOnUncaught"));
        breakOnCaught = Boolean.TRUE.equals(config.get("breakOnCaught"));
        nextBreakpointId = intOf(config.get("nextBreakpointId"), 1);
        hotFolder = strOf(config.get("hotFolder"));
        hotClasses = strOf(config.get("hotClasses"));
        showsAgain = Boolean.TRUE.equals(config.get("showsAgain"));
        for (Object b : listOf(config.get("breakpoints"))) {
            Map<String, Object> file = objOf(b);
            List<Bp> list = new ArrayList<>();
            for (Object item : listOf(file.get("items"))) {
                Map<String, Object> i = objOf(item);
                list.add(new Bp(intOf(i.get("id"), 0), intOf(i.get("line"), 0), blankless(i.get("condition")), blankless(i.get("hitCondition")), blankless(i.get("logMessage"))));
            }
            breakpoints.put(key(strOf(file.get("path"))), list);
        }
        for (Object item : listOf(config.get("functionBreakpoints"))) {
            Map<String, Object> f = objOf(item);
            functionBreakpoints.add(Bp.ofFunction(intOf(f.get("id"), 0), strOf(f.get("name")), blankless(f.get("condition")), blankless(f.get("hitCondition"))));
        }
        answered = Boolean.TRUE.equals(config.get("answered"));
        Map<String, Object> request = objOf(config.get("request"));
        tasks.add(() -> start(request));
        for (Object m : listOf(config.get("pending"))) tasks.add(new Handling(m));
        Thread reader = new Thread(this::readMessages, "zyn-debug-input");
        reader.setDaemon(true);
        reader.start();
        while (!done) {
            Runnable task = tasks.poll(50, TimeUnit.MILLISECONDS);
            if (task != null) {
                try {
                    task.run();
                } catch (VMDisconnectedException e) {
                    vmGone();
                } catch (Exception e) {
                    e.printStackTrace();
                }
            }
            flushOutput(false);
        }
        out.flush();
        System.exit(0);
    }

    void start(Map<String, Object> request) {
        try {
            if (attaching) attach();
            else launch();
        } catch (Exception e) {
            if (process != null) process.destroyForcibly();
            String message = e.getMessage() == null ? e.toString() : e.getMessage();
            String why = attaching ? "Couldn't attach to the JVM: " + message : "Couldn't start the program's JVM: " + message;
            if (answered) output(why + "\n", "stderr");
            else refuse(request, why);
            ended = true;
            event("terminated", obj());
            return;
        }
        setUp();
        if (!answered) respond(request, obj());
        started = true;
        Thread events = new Thread(this::readEvents, "zyn-debug-events");
        events.setDaemon(true);
        events.start();
    }

    void launch() throws Exception {
        ListeningConnector connector = null;
        for (ListeningConnector c : Bootstrap.virtualMachineManager().listeningConnectors()) {
            if (c.name().equals("com.sun.jdi.SocketListen")) connector = c;
        }
        if (connector == null) throw new IOException("this Java can't debug over a socket");
        Map<String, Connector.Argument> arguments = connector.defaultArguments();
        if (arguments.containsKey("localAddress")) arguments.get("localAddress").setValue("127.0.0.1");
        arguments.get("port").setValue("0");
        arguments.get("timeout").setValue("60000");
        String address = connector.startListening(arguments);
        List<String> command = new ArrayList<>();
        for (Object c : listOf(config.get("java"))) command.add(strOf(c));
        int at = Math.min(intOf(config.get("agentAt"), 1), command.size());
        command.add(at, "-agentlib:jdwp=transport=dt_socket,server=n,suspend=y,address=" + address);
        if (!hotFolder.isEmpty()) command.add(at, "-Dzyn.hot=true");
        ProcessBuilder builder = new ProcessBuilder(command);
        String cwd = strOf(config.get("cwd"));
        if (!cwd.isEmpty()) builder.directory(new File(cwd));
        process = builder.start();
        // Its input has ended: stdin is the editor's
        process.getOutputStream().close();
        pump(process.getInputStream(), "stdout");
        pump(process.getErrorStream(), "stderr");
        // If the JVM ends before it connects, waiting for it ends too
        ListeningConnector listening = connector;
        Thread watch = new Thread(() -> {
            try {
                process.waitFor();
                if (vm == null) listening.stopListening(arguments);
            } catch (Exception ignored) {
            }
        });
        watch.setDaemon(true);
        watch.start();
        try {
            vm = connector.accept(arguments);
        } catch (Exception e) {
            if (!process.isAlive()) {
                pumps.forEach(p -> join(p.thread));
                flushOutput(true);
                throw new IOException("it ended with exit code " + process.exitValue());
            }
            throw e;
        } finally {
            try {
                connector.stopListening(arguments);
            } catch (Exception ignored) {
            }
        }
    }

    void attach() throws Exception {
        AttachingConnector connector = null;
        for (AttachingConnector c : Bootstrap.virtualMachineManager().attachingConnectors()) {
            if (c.name().equals("com.sun.jdi.SocketAttach")) connector = c;
        }
        if (connector == null) throw new IOException("this Java can't debug over a socket");
        Map<String, Connector.Argument> arguments = connector.defaultArguments();
        String host = strOf(config.get("host"));
        arguments.get("hostname").setValue(host.isEmpty() ? "localhost" : host);
        arguments.get("port").setValue(String.valueOf(intOf(config.get("port"), 5005)));
        arguments.get("timeout").setValue("10000");
        vm = connector.attach(arguments);
    }

    // Breakpoints, and noticing the program's classes as they load
    void setUp() {
        EventRequestManager requests = vm.eventRequestManager();
        ClassPrepareRequest prepare = requests.createClassPrepareRequest();
        prepare.addSourceNameFilter("*.zyn");
        prepare.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
        prepare.enable();
        for (ReferenceType t : vm.allClasses()) {
            String name = t.name();
            if (name.startsWith("java.") || name.startsWith("jdk.") || name.startsWith("sun.") || name.startsWith("com.sun.") || name.startsWith("javax.")) continue;
            noteClass(t);
        }
        updateExceptionRequest();
        if (stopOnEntry && !attaching) {
            entryRequest = requests.createMethodEntryRequest();
            for (String p : LIBRARY_CODE) entryRequest.addClassExclusionFilter(p);
            entryRequest.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
            entryRequest.enable();
        }
    }

    void readEvents() {
        while (true) {
            EventSet set;
            try {
                set = vm.eventQueue().remove();
            } catch (InterruptedException e) {
                return;
            } catch (VMDisconnectedException e) {
                tasks.add(this::vmGone);
                return;
            }
            boolean gone = false;
            for (Event e : set) {
                if (e instanceof VMDisconnectEvent) gone = true;
            }
            // While the debugger runs code in a thread, that thread's events don't stop it (but classes are noted)
            ThreadReference running = invoking;
            if (running != null && set.suspendPolicy() == EventRequest.SUSPEND_EVENT_THREAD && running.equals(threadOf(set))) {
                for (Event e : set) {
                    if (e instanceof ClassPrepareEvent p) tasks.add(() -> noteClass(p.referenceType()));
                }
                set.resume();
                continue;
            }
            tasks.add(() -> onEvents(set));
            if (gone) return;
        }
    }

    static ThreadReference threadOf(EventSet set) {
        for (Event e : set) {
            if (e instanceof com.sun.jdi.event.LocatableEvent l) return l.thread();
            if (e instanceof ClassPrepareEvent p) return p.thread();
        }
        return null;
    }

    static final boolean TRACE = System.getenv("ZYN_DEBUG_TRACE") != null;

    static void trace(String text) {
        if (TRACE) System.err.println("[zyn debug] " + text);
    }

    void onEvents(EventSet set) {
        trace("events " + set);
        String reason = null;
        ThreadReference thread = null;
        List<Object> hit = new ArrayList<>();
        String description = null;
        if (hotEntry != null && set.stream().anyMatch(e -> hotEntry.equals(e.request()))) {
            startHotThread(set);
            return;
        }
        for (Event e : set) {
            if (e instanceof VMStartEvent) {
                vmStarted = true;
                if (configured) set.resume();
                else startSet = set;
                return;
            }
            if (e instanceof VMDeathEvent || e instanceof VMDisconnectEvent) {
                vmGone();
                return;
            }
            if (e instanceof ClassPrepareEvent p) {
                noteClass(p.referenceType());
            } else if (e instanceof BreakpointEvent b) {
                Bp bp = (Bp) b.request().getProperty("bp");
                if (bp != null && !noDebug && reached(bp, b.thread())) {
                    hit.add(bp.id);
                    thread = b.thread();
                }
            } else if (e instanceof StepEvent s) {
                vm.eventRequestManager().deleteEventRequest(s.request());
                Location at = s.location();
                if (isUserCode(at)) {
                    if (reason == null) reason = entryStep ? "entry" : "step";
                    thread = s.thread();
                } else {
                    // Out of code without a .zyn line (a library's, the prelude's): on to the next that has one
                    step(s.thread(), isZynClass(at.declaringType()) ? stepDepth : StepRequest.STEP_OUT);
                }
            } else if (e instanceof MethodEntryEvent m) {
                Location at = m.location();
                String method = at.method().name();
                // (Not a file's static setup, and in tests not its top-level values, which the interpreter doesn't stop in either)
                if (entryRequest == null || !isZynClass(at.declaringType()) || method.equals("<clinit>") || method.equals("zyn$testInit")) continue;
                if (isUserCode(at)) {
                    reason = "entry";
                    thread = m.thread();
                } else if (method.equals("zyn$run") || method.equals("zyn$init")) {
                    // Their first lines aren't the program's (line 0): step to the first that is
                    entryStep = true;
                    stepDepth = StepRequest.STEP_INTO;
                    step(m.thread(), StepRequest.STEP_INTO);
                }
            } else if (e instanceof ExceptionEvent x) {
                String stop = exceptionStop(x);
                if (stop != null) {
                    reason = "exception";
                    thread = x.thread();
                    description = stop;
                }
            }
        }
        if (!hit.isEmpty() && (reason == null || reason.equals("step"))) {
            boolean lines = false;
            for (Object id : hit) {
                for (List<Bp> list : breakpoints.values()) {
                    for (Bp bp : list) {
                        if (Objects.equals(bp.id, id)) lines = true;
                    }
                }
            }
            reason = lines ? "breakpoint" : "function breakpoint";
        }
        if (reason == null || thread == null) {
            set.resume();
            return;
        }
        stop(reason, thread, set, hit, description);
    }

    // Stops every thread, and tells the editor
    void stop(String reason, ThreadReference thread, EventSet set, List<Object> hit, String description) {
        pausing = false;
        entryStep = false;
        if (entryRequest != null) {
            vm.eventRequestManager().deleteEventRequest(entryRequest);
            entryRequest = null;
        }
        vm.suspend();
        // The thread stays suspended by its event too, so the debugger can run code in it (toString())
        stopSet = set;
        stopped = true;
        stopThread = thread;
        deleteSteps();
        waitForOutput();
        flushOutput(true);
        Map<String, Object> body = obj();
        body.put("reason", reason);
        body.put("threadId", threadId(thread));
        body.put("allThreadsStopped", true);
        if (!hit.isEmpty()) body.put("hitBreakpointIds", hit);
        if (description != null) {
            body.put("description", description);
            body.put("text", description);
        }
        event("stopped", body);
        handleDeferred();
    }

    void handleDeferred() {
        List<Map<String, Object>> waiting = new ArrayList<>(deferred);
        deferred.clear();
        stillWaiting = waiting;
        while (!waiting.isEmpty()) handle(waiting.remove(0));
        stillWaiting = null;
    }

    // While handleDeferred goes through them: those not handled yet
    List<Map<String, Object>> stillWaiting;

    void resumeAll() {
        stopped = false;
        handles.clear();
        scopeFrames.clear();
        frames.clear();
        vm.resume();
        if (stopSet != null) {
            stopSet.resume();
            stopSet = null;
        }
    }

    void deleteSteps() {
        EventRequestManager requests = vm.eventRequestManager();
        requests.deleteEventRequests(new ArrayList<>(requests.stepRequests()));
    }

    void step(ThreadReference thread, int depth) {
        deleteSteps();
        StepRequest s = vm.eventRequestManager().createStepRequest(thread, StepRequest.STEP_LINE, depth);
        for (String p : LIBRARY_CODE) s.addClassExclusionFilter(p);
        s.addCountFilter(1);
        s.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
        s.enable();
    }

    // The program ended (or the JVM it attached to went away)
    void vmGone() {
        if (ended || restarting) return;
        ended = true;
        stopped = false;
        if (process != null) {
            try {
                process.waitFor(10, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
            pumps.forEach(p -> join(p.thread));
            flushOutput(true);
            if (!process.isAlive()) event("exited", obj("exitCode", process.exitValue()));
        }
        if (reloading != null) reloads.addFirst(reloading);
        for (Map<String, Object> r : reloads) refuse(r, "The program has ended");
        reloads.clear();
        reloading = null;
        event("terminated", obj());
        handleDeferred();
        if (inputEnded) done = true;
    }

    static void join(Thread t) {
        try {
            t.join(2000);
        } catch (InterruptedException ignored) {
        }
    }

    // ---- Classes and breakpoints ----

    void noteClass(ReferenceType t) {
        if (fileOf.containsKey(t) || !t.isPrepared()) return;
        String source;
        try {
            source = t.sourceName();
        } catch (AbsentInformationException e) {
            return;
        }
        if (!source.endsWith(".zyn")) return;
        String path = source.equals(preludeName) ? "" : pathOf(source);
        fileOf.put(t, path);
        if (path.isEmpty()) return;
        String key = key(path);
        classes.computeIfAbsent(key, k -> new ArrayList<>()).add(t);
        for (Bp bp : breakpoints.getOrDefault(key, List.of())) install(bp, t);
        for (Bp bp : functionBreakpoints) installFunction(bp, t);
    }

    // A function breakpoint in the class [t]: at the first line of each of its methods with that name (area, or
    // Shape.area for a class's)
    void installFunction(Bp bp, ReferenceType t) {
        if (bp.function == null || bp.function.isEmpty() || isFn(t)) return;
        String owner = fileClass(t) == t ? null : simpleName(t.name());
        for (Method m : t.methods()) {
            if (m.isAbstract() || m.isNative() || m.isSynthetic() || m.isBridge() || m.isStaticInitializer()) continue;
            Location first;
            try {
                first = m.allLineLocations().stream().filter(l -> l.lineNumber() > 0).min(Comparator.comparingLong(Location::codeIndex)).orElse(null);
            } catch (AbsentInformationException e) {
                continue;
            }
            if (first == null) continue;
            first = afterParameters(m, first);
            String name = frameName(first);
            if (name.equals("lambda") || name.endsWith(".zyn")) continue;
            if (!name.equals(bp.function) && !(owner != null && (owner + "." + name).equals(bp.function))) continue;
            BreakpointRequest r = vm.eventRequestManager().createBreakpointRequest(first);
            r.putProperty("bp", bp);
            r.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
            r.enable();
            bp.requests.add(r);
        }
    }

    // Where a method's own code starts: after it copies its parameters (p_1) into the locals Zyn names (n$2), so
    // they're there to see when it stops
    Location afterParameters(Method m, Location first) {
        try {
            boolean copies = false;
            for (LocalVariable a : m.arguments()) {
                if (a.name().startsWith("p_")) copies = true;
            }
            if (!copies || !vm.canGetBytecodes()) return first;
            byte[] code = m.bytecodes();
            int i = 0;
            while (i < code.length) {
                int op = code[i] & 0xff;
                int j;
                // A load (iload 4, aload_1, ...), maybe a checkcast, then a store
                if (op >= 0x15 && op <= 0x19) j = i + 2;
                else if (op >= 0x1a && op <= 0x2d) j = i + 1;
                else break;
                if (j < code.length && (code[j] & 0xff) == 0xc0) j += 3;
                if (j >= code.length) break;
                int store = code[j] & 0xff;
                if (store >= 0x36 && store <= 0x3a) j += 2;
                else if (store >= 0x3b && store <= 0x4e) j += 1;
                else break;
                i = j;
            }
            if (i == 0) return first;
            Location l = m.locationOfCodeIndex(i);
            return l != null && l.lineNumber() > 0 ? l : first;
        } catch (Exception e) {
            return first;
        }
    }

    void setFunctionBreakpoints(Map<String, Object> m, Map<String, Object> args) {
        if (vm != null) {
            for (Bp bp : functionBreakpoints) vm.eventRequestManager().deleteEventRequests(bp.requests);
        }
        functionBreakpoints.clear();
        List<Object> result = new ArrayList<>();
        for (Object item : listOf(args.get("breakpoints"))) {
            Map<String, Object> b = objOf(item);
            Bp bp = Bp.ofFunction(nextBreakpointId++, strOf(b.get("name")).trim(), blankless(b.get("condition")), blankless(b.get("hitCondition")));
            functionBreakpoints.add(bp);
            result.add(obj("id", bp.id, "verified", !bp.function.isEmpty()));
        }
        if (vm != null) {
            for (ReferenceType t : new ArrayList<>(fileOf.keySet())) {
                if (!fileOf.get(t).isEmpty()) {
                    for (Bp bp : functionBreakpoints) installFunction(bp, t);
                }
            }
        }
        respond(m, obj("breakpoints", result));
    }

    // The file of a class's source name: the main file's, or one relative to the root
    String pathOf(String source) {
        if (source.equals(mainName) && !mainPath.isEmpty()) return mainPath;
        String r = root.isEmpty() ? "." : root;
        return Path.of(r).resolve(source).normalize().toString();
    }

    static String key(String path) {
        String p = path.replace('\\', '/');
        if (p.length() > 1 && p.charAt(1) == ':') p = Character.toLowerCase(p.charAt(0)) + p.substring(1);
        return p;
    }

    void install(Bp bp, ReferenceType t) {
        List<Location> locations;
        try {
            locations = t.locationsOfLine(bp.line);
        } catch (AbsentInformationException e) {
            return;
        }
        // The line's first code in each method (but not in a lambda's constructor, which runs where it's made)
        Map<Method, Location> first = new LinkedHashMap<>();
        boolean lambda = isFn(t);
        for (Location l : locations) {
            if (lambda && l.method().isConstructor()) continue;
            Location f = first.get(l.method());
            if (f == null || l.codeIndex() < f.codeIndex()) first.put(l.method(), l);
        }
        for (Location l : first.values()) {
            BreakpointRequest r = vm.eventRequestManager().createBreakpointRequest(l);
            r.putProperty("bp", bp);
            r.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
            r.enable();
            bp.requests.add(r);
        }
    }

    void setBreakpoints(Map<String, Object> m, Map<String, Object> args) {
        String path = strOf(objOf(args.get("source")).get("path"));
        List<Bp> list = new ArrayList<>();
        List<Object> result = new ArrayList<>();
        for (Object item : listOf(args.get("breakpoints"))) {
            Map<String, Object> b = objOf(item);
            int line = intOf(b.get("line"), 0);
            Bp bp = new Bp(nextBreakpointId++, line, blankless(b.get("condition")), blankless(b.get("hitCondition")), blankless(b.get("logMessage")));
            list.add(bp);
            result.add(obj("id", bp.id, "verified", !path.isEmpty(), "line", line));
        }
        if (!path.isEmpty()) {
            String key = key(path);
            List<Bp> old = breakpoints.put(key, list);
            if (vm != null) {
                if (old != null) {
                    for (Bp bp : old) vm.eventRequestManager().deleteEventRequests(bp.requests);
                }
                for (ReferenceType t : classes.getOrDefault(key, List.of())) {
                    for (Bp bp : list) install(bp, t);
                }
            }
        }
        respond(m, obj("breakpoints", result));
    }

    // True if the program stops at [bp], reached now in [thread]: its condition holds and it's the right time. A
    // logpoint prints instead
    boolean reached(Bp bp, ThreadReference thread) {
        if (bp.condition != null) {
            try {
                Object v = new Eval(this, new FrameRef(thread, 0), true).run(bp.condition);
                if (!Boolean.TRUE.equals(v)) return false;
            } catch (Exception e) {
                output("Couldn't check the breakpoint's condition '" + bp.condition + "': " + message(e) + "\n", "stderr");
            }
        }
        bp.hits++;
        if (bp.hitCondition != null && !hitFits(bp.hitCondition, bp.hits)) return false;
        if (bp.logMessage != null) {
            String line;
            try {
                line = template(bp.logMessage, new FrameRef(thread, 0));
            } catch (Exception e) {
                line = bp.logMessage + " (" + message(e) + ")";
            }
            // After what the program printed before it got here
            waitForOutput();
            flushOutput(true);
            output(line + "\n", "console");
            return false;
        }
        return true;
    }

    // "x is {x}": the expressions' values in the text
    String template(String text, FrameRef frame) throws Exception {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '{') {
                int depth = 1;
                int j = i + 1;
                while (j < text.length() && depth > 0) {
                    if (text.charAt(j) == '{') depth++;
                    if (text.charAt(j) == '}') depth--;
                    if (depth > 0) j++;
                }
                Object v = new Eval(this, frame, true).run(text.substring(i + 1, Math.min(j, text.length())));
                sb.append(show(v, false));
                i = j + 1;
            } else {
                sb.append(c);
                i++;
            }
        }
        return sb.toString();
    }

    static boolean hitFits(String condition, int hits) {
        String c = condition.trim();
        for (String op : new String[]{">=", "<=", "==", ">", "<", "%", "="}) {
            if (c.startsWith(op)) {
                int n;
                try {
                    n = Integer.parseInt(c.substring(op.length()).trim());
                } catch (NumberFormatException e) {
                    return true;
                }
                return switch (op) {
                    case ">=" -> hits >= n;
                    case "<=" -> hits <= n;
                    case "==", "=" -> hits == n;
                    case ">" -> hits > n;
                    case "<" -> hits < n;
                    default -> n > 0 && hits % n == 0;
                };
            }
        }
        try {
            return hits >= Integer.parseInt(c);
        } catch (NumberFormatException e) {
            return true;
        }
    }

    void updateExceptionRequest() {
        if (vm == null) return;
        EventRequestManager requests = vm.eventRequestManager();
        if (exceptionRequest != null) requests.deleteEventRequest(exceptionRequest);
        exceptionRequest = null;
        if (noDebug || (!breakOnCaught && !breakOnUncaught)) return;
        exceptionRequest = requests.createExceptionRequest(null, true, true);
        exceptionRequest.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
        exceptionRequest.enable();
    }

    // What to say when stopping for an error, or null to go on. An error that Zyn code would catch (with runCatching or
    // catching) is "caught"; one that goes through Zyn code and isn't is "uncaught". Java's own, caught in Java,
    // doesn't count
    String exceptionStop(ExceptionEvent x) {
        ObjectReference exception = x.exception();
        ReferenceType type = exception.referenceType();
        if (type.name().equals("zyn.runtime.ZynExit") || exception.equals(lastException)) return null;
        Location c = x.catchLocation();
        boolean caught = false;
        if (c != null) {
            ReferenceType at = c.declaringType();
            if (at.name().equals("zyn.runtime.Std") && c.method().name().equals("fn___catch")) caught = true;
            else if (isZynClass(at)) {
                // Zyn's code catches to rethrow Java's checked exceptions unchanged: that's the next event's
                if (rethrows(c)) return null;
                caught = true;
            }
        }
        if (caught ? !breakOnCaught : !breakOnUncaught) return null;
        if (!caught) {
            // Only an error that comes out of Zyn code
            List<StackFrame> stack;
            try {
                stack = x.thread().frames();
            } catch (Exception e) {
                return null;
            }
            boolean throughZyn = false;
            for (StackFrame f : stack) {
                Location l = f.location();
                if (c != null && l.method().equals(c.method())) break;
                if (isZynClass(l.declaringType())) throughZyn = true;
            }
            if (!throughZyn) return null;
        }
        lastException = exception;
        String kind = type.name().substring(type.name().lastIndexOf('.') + 1);
        if (instanceOf(type, "zyn.runtime.ZynException")) {
            Value k = exception.getValue(findField(type, "kind"));
            if (k instanceof StringReference s) kind = s.value();
        } else if (instanceOf(type, "java.lang.StackOverflowError")) {
            kind = "Runtime error";
        }
        String message = "";
        Field detail = findField(type, "detailMessage");
        if (detail != null && exception.getValue(detail) instanceof StringReference s) message = s.value();
        if (instanceOf(type, "java.lang.StackOverflowError")) message = "Stack overflow. Is there a recursion without an end?";
        lastKind = kind;
        lastMessage = message;
        lastCaught = caught;
        return message.isEmpty() ? kind : kind + ": " + message;
    }

    // True if the catch at [c] only throws the exception on: astore, aload, invokestatic Zyn.sneaky
    static boolean rethrows(Location c) {
        byte[] code;
        try {
            code = c.method().bytecodes();
        } catch (Exception e) {
            return false;
        }
        int i = (int) c.codeIndex();
        i = skip(code, i, 0x3a, 0x4b, 0x4e);
        i = skip(code, i, 0x19, 0x2a, 0x2d);
        return i >= 0 && i < code.length && (code[i] & 0xff) == 0xb8;
    }

    // Past one instruction: [op] with a 1-byte index, or one of [from]..[to] without, or wide
    static int skip(byte[] code, int i, int op, int from, int to) {
        if (i < 0 || i >= code.length) return -1;
        int b = code[i] & 0xff;
        if (b == op) return i + 2;
        if (b >= from && b <= to) return i + 1;
        if (b == 0xc4) return i + 4;
        return -1;
    }

    // ---- Messages ----

    void readMessages() {
        BufferedInputStream in = new BufferedInputStream(System.in);
        try {
            while (true) {
                int length = -1;
                String line;
                while ((line = readLine(in)) != null && !line.isEmpty()) {
                    int colon = line.indexOf(':');
                    if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase("Content-Length")) {
                        length = Integer.parseInt(line.substring(colon + 1).trim());
                    }
                }
                if (line == null || length < 0) break;
                byte[] body = in.readNBytes(length);
                if (body.length < length) break;
                Object m = Json.parse(new String(body, StandardCharsets.UTF_8));
                if (restarting) leftOver.add(m);
                else tasks.add(new Handling(m));
            }
        } catch (IOException e) {
            // The editor went away
        }
        tasks.add(() -> {
            inputEnded = true;
            if (ended || !started) {
                done = true;
            } else if (deferred.stream().noneMatch(m -> m.get("command").equals("disconnect") || m.get("command").equals("terminate"))) {
                // The editor went away without saying: the session ends
                end(!attaching);
                done = true;
            }
        });
    }

    static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        while (true) {
            int b = in.read();
            if (b < 0) return line.size() == 0 ? null : line.toString(StandardCharsets.UTF_8);
            if (b == '\n') break;
            if (b != '\r') line.write(b);
        }
        return line.toString(StandardCharsets.UTF_8);
    }

    synchronized void send(Map<String, Object> message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("seq", seq++);
        m.putAll(message);
        byte[] body = Json.write(m).getBytes(StandardCharsets.UTF_8);
        try {
            out.write(("Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(body);
            out.flush();
        } catch (IOException e) {
            done = true;
        }
    }

    void respond(Map<String, Object> request, Map<String, Object> body) {
        send(obj("type", "response", "request_seq", request.get("seq"), "success", true, "command", request.get("command"), "body", body));
    }

    void refuse(Map<String, Object> request, String message) {
        send(obj("type", "response", "request_seq", request.get("seq"), "success", false, "command", request.get("command"), "message", message,
            "body", obj("error", obj("id", 1, "format", message, "showUser", true))));
    }

    void event(String name, Map<String, Object> body) {
        send(obj("type", "event", "event", name, "body", body));
    }

    void output(String text, String category) {
        event("output", obj("category", category, "output", text));
    }

    // What's answered while the program runs; the rest waits until it stops
    static final List<String> AT_ONCE = List.of("pause", "setBreakpoints", "setFunctionBreakpoints", "setExceptionBreakpoints", "threads", "terminate", "configurationDone", "source", "restart", "hotReload");

    void handle(Map<String, Object> m) {
        if (!"request".equals(m.get("type"))) return;
        Map<String, Object> args = objOf(m.get("arguments"));
        String command = strOf(m.get("command"));
        boolean running = started && !ended && !stopped;
        // A restart waits behind the requests that wait for a stop
        boolean atOnce = AT_ONCE.contains(command) && !(command.equals("restart") && !deferred.isEmpty());
        if (command.equals("disconnect")) {
            // The end of a session ends the program, a moment later. If the input has ended by then, all the messages may
            // have come at once (from a file, not an editor): then the program gets 30 seconds to finish first
            atOnce = attaching || m.containsKey("now");
            if (running && !atOnce) {
                Runnable leave = () -> {
                    if (!deferred.remove(m)) return;
                    m.put("now", true);
                    handle(m);
                };
                later(200, () -> {
                    if (inputEnded) later(30000, leave);
                    else leave.run();
                });
            }
        }
        if (running && (pausing || !atOnce)) {
            deferred.add(m);
            return;
        }
        try {
            switch (command) {
                case "setBreakpoints" -> setBreakpoints(m, args);
                case "setFunctionBreakpoints" -> setFunctionBreakpoints(m, args);
                case "setVariable" -> setVariable(m, args);
                case "restart" -> restart(m, args);
                case "hotReload" -> hotReload(m);
                case "setExceptionBreakpoints" -> {
                    List<Object> filters = listOf(args.get("filters"));
                    breakOnUncaught = filters.contains("uncaught");
                    breakOnCaught = filters.contains("caught");
                    updateExceptionRequest();
                    respond(m, obj());
                }
                case "configurationDone" -> {
                    respond(m, obj());
                    configured = true;
                    if (startSet != null) {
                        startSet.resume();
                        startSet = null;
                    }
                }
                case "threads" -> threadsRequest(m);
                case "stackTrace" -> stackTrace(m, args);
                case "scopes" -> scopes(m, args);
                case "variables" -> variables(m, args);
                case "evaluate" -> evaluate(m, args);
                case "source" -> {
                    if (intOf(args.get("sourceReference"), 0) == PRELUDE_REFERENCE) respond(m, obj("content", preludeText));
                    else refuse(m, "There's no such source");
                }
                case "exceptionInfo" -> {
                    if (!stopped || lastKind == null) refuse(m, "The program didn't stop for an error");
                    else respond(m, obj("exceptionId", lastKind, "description", lastMessage, "breakMode", lastCaught ? "always" : "unhandled"));
                }
                case "continue" -> goOn(m, args, -1);
                case "next" -> goOn(m, args, StepRequest.STEP_OVER);
                case "stepIn" -> goOn(m, args, StepRequest.STEP_INTO);
                case "stepOut" -> goOn(m, args, StepRequest.STEP_OUT);
                case "pause" -> pause(m);
                case "terminate" -> {
                    respond(m, obj());
                    if (!ended) end(true);
                }
                case "disconnect" -> {
                    boolean kill = args.containsKey("terminateDebuggee") ? Boolean.TRUE.equals(args.get("terminateDebuggee")) : !attaching;
                    if (!ended) end(kill);
                    respond(m, obj());
                    done = true;
                }
                case "launch", "attach" -> refuse(m, "The program has already started");
                default -> refuse(m, "Zyn's debugger can't do '" + command + "'");
            }
        } catch (VMDisconnectedException e) {
            refuse(m, "The program has ended");
            vmGone();
        } catch (Exception e) {
            refuse(m, message(e));
        }
    }

    // The editor's Restart: the program's JVM is stopped, and zyn dap checks it again and launches it again, with
    // what this knows (the breakpoints, the next message number), which it leaves in a file next to its config
    void restart(Map<String, Object> m, Map<String, Object> args) throws Exception {
        if (attaching) {
            refuse(m, "A JVM the debugger attached to can't be restarted: start it again, and attach again");
            return;
        }
        if (ended) {
            refuse(m, "The program has ended");
            return;
        }
        respond(m, obj());
        if (reloading != null) reloads.addFirst(reloading);
        for (Map<String, Object> r : reloads) refuse(r, "The program is starting again");
        restarting = true;
        if (process != null) process.destroyForcibly();
        Thread.sleep(100);
        List<Object> files = new ArrayList<>();
        for (Map.Entry<String, List<Bp>> e : breakpoints.entrySet()) {
            List<Object> items = new ArrayList<>();
            for (Bp bp : e.getValue()) {
                items.add(obj("id", bp.id, "line", bp.line, "condition", bp.condition == null ? "" : bp.condition,
                    "hitCondition", bp.hitCondition == null ? "" : bp.hitCondition, "logMessage", bp.logMessage == null ? "" : bp.logMessage));
            }
            files.add(obj("path", e.getKey(), "items", items));
        }
        List<Object> functions = new ArrayList<>();
        for (Bp bp : functionBreakpoints) {
            functions.add(obj("id", bp.id, "name", bp.function, "condition", bp.condition == null ? "" : bp.condition, "hitCondition", bp.hitCondition == null ? "" : bp.hitCondition));
        }
        List<Object> pending = new ArrayList<>(deferred);
        if (stillWaiting != null) pending.addAll(stillWaiting);
        for (Runnable task : tasks) {
            if (task instanceof Handling h) pending.add(h.message);
        }
        synchronized (leftOver) {
            pending.addAll(leftOver);
        }
        Object given = args.get("arguments");
        Map<String, Object> state = obj("seq", seq, "breakpoints", files, "functionBreakpoints", functions, "nextBreakpointId", nextBreakpointId,
            "breakOnUncaught", breakOnUncaught, "breakOnCaught", breakOnCaught, "pending", pending, "arguments", given == null ? obj() : given);
        Files.writeString(Path.of(configPath + ".restart"), Json.write(state), StandardCharsets.UTF_8);
        out.flush();
        System.exit(RESTART_EXIT);
    }

    // ---- New code while the program runs ----

    static final String HOT_THREAD = "zyn-hot";

    // The editor saved a file. zyn dap checks and compiles the program again, and this puts the code into it. The answer
    // says whether it runs that now, what changed, and why not or what only a restart shows
    void hotReload(Map<String, Object> m) {
        if (hotFolder.isEmpty()) {
            refuse(m, attaching ? "The debugger doesn't know the program that the JVM runs: name its main file, or its project's folder, with \"program\" in the launch configuration" : "The program can't get new code while it runs");
            return;
        }
        if (!started || ended) {
            refuse(m, "The program isn't running");
            return;
        }
        reloads.add(m);
        nextReload();
    }

    void nextReload() {
        if (reloading != null || reloads.isEmpty()) return;
        reloading = reloads.poll();
        reloadNumber++;
        try {
            // (Written under another name first, so that it's all there when zyn dap sees it)
            Path ask = Path.of(hotFolder, reloadNumber + ".ask");
            Path part = Path.of(hotFolder, reloadNumber + ".asking");
            Files.writeString(part, Json.write(obj("took", tookLast)), StandardCharsets.UTF_8);
            Files.move(part, ask, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            reloadEnds(false, false, List.of(), "Not reloaded: " + message(e));
            return;
        }
        tookLast = false;
        awaitReload();
    }

    void awaitReload() {
        if (ended || reloading == null) return;
        Path answer = Path.of(hotFolder, reloadNumber + ".answer");
        if (!Files.exists(answer)) {
            reloadLater(15, this::awaitReload);
            return;
        }
        Map<String, Object> code;
        try {
            code = objOf(Json.parse(Files.readString(answer, StandardCharsets.UTF_8)));
        } catch (Exception e) {
            // (On Windows, a file that just got its name can't always be read at once)
            if (e instanceof IOException && answerTries++ < 100) {
                reloadLater(15, this::awaitReload);
                return;
            }
            answerTries = 0;
            reloadEnds(false, false, List.of(), "Not reloaded: " + message(e));
            return;
        }
        answerTries = 0;
        try {
            Files.delete(answer);
        } catch (IOException e) {
            // (It goes with the session's folder)
        }
        trace("new code " + reloadNumber);
        String said = strOf(code.get("said"));
        if (!said.isEmpty()) output(said, "stderr");
        if (!Boolean.TRUE.equals(code.get("ok"))) {
            reloadEnds(false, Boolean.TRUE.equals(code.get("broken")), List.of(), strOf(code.get("message")));
            return;
        }
        withHotThread(500, () -> {
            try {
                takeCode(code);
            } catch (VMDisconnectedException e) {
                throw e;
            } catch (Exception e) {
                notReloaded(message(e));
            }
        });
    }

    // The next part of a reload, in a while. Whatever goes wrong there, the reload ends with an answer
    void reloadLater(int milliseconds, Runnable task) {
        later(milliseconds, () -> {
            try {
                task.run();
            } catch (VMDisconnectedException e) {
                throw e;
            } catch (RuntimeException e) {
                if (reloading == null) throw e;
                notReloaded(message(e));
            }
        });
    }

    void later(int milliseconds, Runnable task) {
        timer.schedule(new java.util.TimerTask() {
            @Override
            public void run() {
                tasks.add(task);
            }
        }, milliseconds);
    }

    void notReloaded(String why) {
        reloadEnds(false, false, List.of(), "Not reloaded: " + why + ". Restart the program to run its new code");
    }

    void reloadEnds(boolean reloaded, boolean broken, List<Object> changed, String message) {
        if (!message.isEmpty()) output(message + "\n", "console");
        Map<String, Object> m = reloading;
        reloading = null;
        tookLast = reloaded;
        respond(m, obj("reloaded", reloaded, "broken", broken, "changed", changed, "message", message));
        if (reloaded && stopped && showsAgain) event("invalidated", obj("areas", List.of("all")));
        nextReload();
    }

    ThreadReference hotThread() {
        for (ThreadReference t : vm.allThreads()) {
            if (t.name().equals(HOT_THREAD)) return t;
        }
        return null;
    }

    ClassType runtimeClass(String name) {
        for (ReferenceType t : vm.classesByName("zyn.runtime." + name)) {
            if (t instanceof ClassType c && c.isPrepared()) return c;
        }
        return null;
    }

    // Does [then] when the program has the thread that runs a reload's code (zyn.runtime.Hot): a program that the debugger
    // starts has it from the start, and one it attached to gets it the first time, in whichever thread calls something next
    void withHotThread(int tries, Runnable then) {
        if (ended || reloading == null) return;
        if (hotThread() != null && runtimeClass("Hot") != null) {
            then.run();
            return;
        }
        if (!attaching) {
            if (tries == 0) notReloaded("the program is still starting");
            else reloadLater(10, () -> withHotThread(tries - 1, then));
            return;
        }
        ClassType zyn = runtimeClass("Zyn");
        if (zyn == null) {
            notReloaded("the JVM hasn't run any of the program's code yet");
            return;
        }
        if (zyn.concreteMethodByName("hot", "()V") == null) {
            notReloaded("the program was built with an older Zyn, whose programs can't get new code");
            return;
        }
        if (stopped && stopSet == null) {
            notReloaded("the program is paused, and has to go on for its first new code");
            return;
        }
        hotThen = () -> reloadLater(10, () -> withHotThread(tries, then));
        if (stopped) {
            try {
                invoke(() -> zyn.invokeMethod(stopThread, zyn.concreteMethodByName("hot", "()V"), List.of(), ObjectReference.INVOKE_SINGLE_THREADED));
            } catch (Exception e) {
                notReloaded(message(e));
                return;
            }
            hotThen.run();
            return;
        }
        hotEntry = vm.eventRequestManager().createMethodEntryRequest();
        hotEntry.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
        // (Not only the next call: Java leaves out an event that comes before enable() has returned)
        hotEntry.enable();
        trace("waits for a call to start the thread for new code");
    }

    void startHotThread(EventSet set) {
        ThreadReference thread = ((MethodEntryEvent) set.stream().filter(e -> hotEntry.equals(e.request())).findFirst().get()).thread();
        vm.eventRequestManager().deleteEventRequest(hotEntry);
        hotEntry = null;
        ClassType zyn = runtimeClass("Zyn");
        invoking = thread;
        try {
            zyn.invokeMethod(thread, zyn.concreteMethodByName("hot", "()V"), List.of(), ObjectReference.INVOKE_SINGLE_THREADED);
        } catch (Exception e) {
            notReloaded(message(e));
            return;
        } finally {
            invoking = null;
            set.resume();
        }
        trace("the thread for new code has started");
        hotThen.run();
    }

    // Puts new code, which zyn dap compiled, into the program
    void takeCode(Map<String, Object> code) throws Exception {
        ClassType hot = runtimeClass("Hot");
        Map<ReferenceType, byte[]> known = new LinkedHashMap<>();
        Map<String, byte[]> added = new LinkedHashMap<>();
        String folder = strOf(code.get("classes"));
        if (!folder.isEmpty()) {
            Path from = Path.of(folder);
            List<Path> files;
            try (java.util.stream.Stream<Path> all = Files.walk(from)) {
                files = all.filter(p -> p.toString().endsWith(".class")).sorted().toList();
            }
            for (Path p : files) {
                String path = from.relativize(p).toString();
                added.put(path.substring(0, path.length() - 6).replace(File.separatorChar, '.'), Files.readAllBytes(p));
            }
            // The program's classes, all linked, so the JVM tells of them. The others are new
            StringBuilder link = new StringBuilder();
            for (String name : added.keySet()) {
                if (loadedClass(hot, name) == null) link.append("link ").append(name).append('\n');
            }
            if (link.length() > 0 && !runInHotThread(hot, link.toString(), 5000)) {
                notReloaded("the JVM didn't load its classes in time");
                return;
            }
            for (String name : new ArrayList<>(added.keySet())) {
                ReferenceType t = loadedClass(hot, name);
                if (t != null) known.put(t, added.remove(name));
            }
        }
        // Nothing runs while the code changes
        vm.suspend();
        List<Path> copied = new ArrayList<>();
        try {
            List<String> running = runningOld(code, known.keySet());
            for (Map.Entry<String, byte[]> e : added.entrySet()) {
                if (hotClasses.isEmpty()) break;
                Path to = Path.of(hotClasses, e.getKey().replace('.', File.separatorChar) + ".class");
                Files.createDirectories(to.getParent());
                Files.write(to, e.getValue());
                copied.add(to);
            }
            if (hotClasses.isEmpty() && !added.isEmpty()) {
                String problem = define(hot, added);
                if (problem != null) {
                    notReloaded(problem);
                    return;
                }
            }
            if (!known.isEmpty()) {
                deleteBreakpoints(known.keySet());
                try {
                    vm.redefineClasses(known);
                } catch (UnsupportedOperationException | LinkageError e) {
                    for (Path p : copied) Files.deleteIfExists(p);
                    notReloaded(attaching && !tookAny ? "the JVM runs other code than the program's files had when the debugger attached (" + message(e) + ")" : "the JVM can't take the new code (" + message(e) + ")");
                    return;
                } finally {
                    for (ReferenceType t : known.keySet()) {
                        String file = fileOf.get(t);
                        if (file == null || file.isEmpty()) continue;
                        for (Bp bp : breakpoints.getOrDefault(key(file), List.of())) install(bp, t);
                        for (Bp bp : functionBreakpoints) installFunction(bp, t);
                    }
                }
            }
            tookAny = true;
            // @Memo functions' results may be from the old code
            for (ReferenceType t : vm.classesByName(strOf(code.get("prelude")))) {
                Field stale = t.fieldByName("__memosStale");
                if (stale != null && t instanceof ClassType c) c.setValue(stale, vm.mirrorOf(true));
            }
            StringBuilder steps = new StringBuilder();
            for (Object s : listOf(code.get("steps"))) steps.append(strOf(s)).append('\n');
            if (steps.length() > 0) runInHotThread(hot, steps.toString(), 1500);
            List<Object> changed = listOf(code.get("changed"));
            List<String> lines = new ArrayList<>();
            if (!changed.isEmpty()) lines.add("Reloaded: " + String.join(", ", changed.stream().map(ZynDebug::strOf).toList()));
            for (Object n : listOf(code.get("notes"))) lines.add(strOf(n));
            // (Unless nothing changed)
            if (changed.isEmpty()) running.clear();
            if (running.remove("")) lines.add("The code outside functions goes on calling the old ones, until a restart");
            if (!running.isEmpty()) {
                // (As the interpreter's debugger says it: runningNote in compiler/src/changes.zyn)
                lines.add("Running now, so " + (running.size() == 1 ? "its" : "their") + " new code comes with the next call: " + String.join(", ", running));
            }
            reloadEnds(true, false, changed, String.join("\n", lines));
        } finally {
            vm.resume();
        }
    }

    // The program's class [name] in the JVM (where another program's may have the same name), or null
    ReferenceType loadedClass(ClassType hot, String name) {
        for (ReferenceType t : vm.classesByName(name)) {
            if (Objects.equals(t.classLoader(), hot.classLoader())) return t;
        }
        return null;
    }

    boolean tookAny;

    void deleteBreakpoints(Set<ReferenceType> types) {
        List<Bp> all = new ArrayList<>(functionBreakpoints);
        breakpoints.values().forEach(all::addAll);
        for (Bp bp : all) {
            for (BreakpointRequest r : new ArrayList<>(bp.requests)) {
                if (!types.contains(r.location().declaringType())) continue;
                vm.eventRequestManager().deleteEventRequest(r);
                bp.requests.remove(r);
            }
        }
    }

    // In an old frame's description: the function's name, if it goes on calling functions from before a reload
    static final String CALLS_OLD = "callsOld";
    // Whether that function runs only once: main(), or a file's code outside functions
    static final String STAYS = "stays";

    // What the frame of [thread] at [depth] was, if it runs code from before a reload, or else null. If an earlier reload
    // left its method as it was, the JVM says that this is the new one, which isn't so for what runs only once
    Map<String, Object> oldFrame(ThreadReference thread, int depth, Location l) {
        Map<String, Object> old = oldFrames.getOrDefault(thread.uniqueID(), Map.of()).get(depth);
        if (!l.method().isObsolete()) return old != null && Boolean.TRUE.equals(old.get(STAYS)) ? old : null;
        return old != null ? old : obj("name", "old code", "line", 0, "column", 1, "presentationHint", "subtle");
    }

    // The functions whose old code a thread runs now (of code's "running", or from before an earlier reload if it still calls
    // functions from then), by the names to show, "" for code outside functions. Also notes what the frames of the classes
    // [changing] are, which the JVM forgets
    List<String> runningOld(Map<String, Object> code, Set<ReferenceType> changing) {
        List<String> names = new ArrayList<>();
        for (ThreadReference t : vm.allThreads()) {
            List<StackFrame> stack;
            try {
                stack = t.frames();
            } catch (IncompatibleThreadStateException e) {
                continue;
            }
            for (int i = 0; i < stack.size(); i++) {
                Location l = stack.get(i).location();
                ReferenceType type = l.declaringType();
                Map<String, Object> old = oldFrame(t, stack.size() - i, l);
                if (old != null) {
                    if (old.get(CALLS_OLD) instanceof String name && !names.contains(name)) names.add(name);
                    continue;
                }
                if (!changing.contains(type)) continue;
                Object callsOld = null;
                boolean stays = false;
                for (Object r : listOf(code.get("running"))) {
                    Map<String, Object> f = objOf(r);
                    if (!type.name().equals(f.get("class")) || !l.method().name().equals(f.get("method"))) continue;
                    String name = strOf(f.get("name"));
                    if (!names.contains(name)) names.add(name);
                    if (Boolean.TRUE.equals(f.get("callsOld"))) callsOld = name;
                    stays = name.isEmpty() || name.equals("main()");
                }
                String file = fileOf.get(type);
                Map<String, Object> shown = obj("name", frameName(l) + " (old code)", "line", Math.max(l.lineNumber(), 1), "column", 1);
                if (file != null && !file.isEmpty()) shown.put("source", obj("name", Path.of(file).getFileName().toString(), "path", file));
                else shown.put("presentationHint", "subtle");
                shown.put(CALLS_OLD, callsOld);
                shown.put(STAYS, stays);
                oldFrames.computeIfAbsent(t.uniqueID(), k -> new HashMap<>()).put(stack.size() - i, shown);
            }
        }
        return names;
    }

    // Has the program's helper thread do [task], alone while the others stand still, for as long as [most] milliseconds
    // (code that waits for another thread goes on with it). True if it's done
    boolean runInHotThread(ClassType hot, String task, int most) throws Exception {
        ThreadReference thread = hotThread();
        Field field = hot.fieldByName("task");
        hot.setValue(field, vm.mirrorOf(task));
        invoking = thread;
        int stops = thread.suspendCount();
        try {
            while (thread.suspendCount() > 0) thread.resume();
            long end = System.currentTimeMillis() + most;
            while (hot.getValue(field) != null) {
                if (System.currentTimeMillis() > end) return false;
                Thread.sleep(3);
            }
            for (int i = 0; i < stops; i++) thread.suspend();
            return true;
        } finally {
            invoking = null;
        }
    }

    // Adds classes to a JVM that the debugger attached to. Null, or what went wrong
    String define(ClassType hot, Map<String, byte[]> added) throws Exception {
        StringBuilder task = new StringBuilder();
        for (Map.Entry<String, byte[]> e : added.entrySet()) {
            String folder = e.getKey().substring(0, e.getKey().lastIndexOf('.') + 1);
            String beside = null;
            for (ReferenceType t : fileOf.keySet()) {
                String name = t.name();
                if (Objects.equals(t.classLoader(), hot.classLoader()) && name.startsWith(folder) && name.indexOf('.', folder.length()) < 0) beside = name;
            }
            if (beside == null) return "there's a new folder with code";
            task.append("define ").append(beside).append(' ').append(java.util.Base64.getEncoder().encodeToString(e.getValue())).append('\n');
        }
        if (!runInHotThread(hot, task.toString(), 5000)) return "the JVM didn't take its new classes in time";
        Value problem = hot.getValue(hot.fieldByName("problem"));
        return problem == null ? null : str(problem);
    }

    // A variable's new value: [value] (an expression, like `count + 1`) worked out where the program stopped, then
    // stored in the frame's local, the file's top-level value, or the object's property
    void setVariable(Map<String, Object> m, Map<String, Object> args) throws Exception {
        int ref = intOf(args.get("variablesReference"), 0);
        String name = strOf(args.get("name"));
        String text = strOf(args.get("value"));
        if (!stopped || ref < 1 || ref > handles.size()) {
            refuse(m, "Those variables are gone (the program went on)");
            return;
        }
        FrameRef frame = scopeFrames.get(ref);
        Object handle = handles.get(ref - 1);
        Value now;
        if (frame != null) {
            Eval eval = new Eval(this, frame, false);
            Object value = eval.run(text);
            eval.assign(name, value);
            now = null;
            StackFrame f = frameOf(frame);
            for (Var v : locals(f)) {
                if (v.name().equals(name)) now = v.value();
            }
            if (now == null) {
                for (Var v : globals(f.location().declaringType())) {
                    if (v.name().equals(name)) now = v.value();
                }
            }
        } else if (handle instanceof ObjectReference o && isZynClass(o.referenceType()) && stopThread != null) {
            Field field = null;
            for (ReferenceType t = o.referenceType(); t != null && field == null; t = t instanceof ClassType c ? c.superclass() : null) {
                for (Field f : t.fields()) {
                    String n = f.name().endsWith("$") ? f.name().substring(0, f.name().length() - 1) : f.name();
                    if (!f.isStatic() && !f.isSynthetic() && n.equals(name)) field = f;
                }
            }
            if (field == null) {
                refuse(m, "There's no property '" + name + "' to change");
                return;
            }
            if (field.isFinal()) {
                refuse(m, "'" + name + "' is a let: it can't change");
                return;
            }
            Eval eval = new Eval(this, new FrameRef(stopThread, 0), false);
            o.setValue(field, eval.mirror(eval.run(text), field.type()));
            now = o.getValue(field);
        } else {
            refuse(m, "Only a frame's variables and an object's properties can be changed");
            return;
        }
        Object value = toJava(unref(now));
        respond(m, obj("value", preview(value), "type", typeName(value), "variablesReference", hasChildren(value) ? remember(now) : 0));
    }

    // Ends the session: the launched program is stopped (or, attached, left running without the breakpoints)
    void end(boolean kill) {
        if (vm == null) return;
        try {
            if (kill) {
                if (process != null) {
                    process.destroyForcibly();
                } else {
                    vm.exit(1);
                }
            } else {
                vm.eventRequestManager().deleteAllBreakpoints();
                deleteSteps();
                if (exceptionRequest != null) vm.eventRequestManager().deleteEventRequest(exceptionRequest);
                if (stopped) resumeAll();
                vm.dispose();
                vmGone();
            }
        } catch (VMDisconnectedException e) {
            vmGone();
        }
    }

    void goOn(Map<String, Object> m, Map<String, Object> args, int depth) {
        if (!stopped) {
            refuse(m, "The program isn't paused");
            return;
        }
        ThreadReference thread = threadById(intOf(args.get("threadId"), 0));
        if (thread == null) thread = stopThread;
        respond(m, depth < 0 ? obj("allThreadsContinued", true) : obj());
        if (depth >= 0) {
            stepDepth = depth == StepRequest.STEP_OUT ? StepRequest.STEP_OVER : depth;
            step(thread, depth);
        }
        resumeAll();
    }

    void pause(Map<String, Object> m) {
        respond(m, obj());
        if (!started || ended || stopped || vm == null || pausing) return;
        pausing = true;
        tryPause(0);
    }

    // Stops the program where it is: in Zyn's main thread, or another that's running Zyn code. When none is (the JVM
    // is starting), it tries again a little later
    void tryPause(int attempt) {
        if (!pausing || stopped || ended) return;
        vm.suspend();
        ThreadReference pick = null;
        for (ThreadReference t : vm.allThreads()) {
            if (inUserCode(t) && (pick == null || t.name().equals("zyn-main"))) pick = t;
        }
        if (pick == null && attempt < 250) {
            vm.resume();
            timer.schedule(new java.util.TimerTask() {
                @Override
                public void run() {
                    tasks.add(() -> tryPause(attempt + 1));
                }
            }, 20);
            return;
        }
        if (pick == null && !vm.allThreads().isEmpty()) pick = vm.allThreads().get(0);
        stop("pause", pick, null, List.of(), null);
    }

    boolean inUserCode(ThreadReference t) {
        try {
            for (StackFrame f : t.frames()) {
                if (isUserCode(f.location())) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    // ---- Threads, the stack, variables ----

    int threadId(ThreadReference t) {
        if (t == null) return 0;
        Integer id = threadIds.get(t.uniqueID());
        if (id == null) {
            threads.add(t);
            id = threads.size();
            threadIds.put(t.uniqueID(), id);
        }
        return id;
    }

    ThreadReference threadById(int id) {
        return id >= 1 && id <= threads.size() ? threads.get(id - 1) : null;
    }

    void threadsRequest(Map<String, Object> m) {
        List<Object> list = new ArrayList<>();
        if (vm != null && !ended) {
            if (stopThread != null) threadId(stopThread);
            for (ThreadReference t : vm.allThreads()) {
                if (!t.name().equals(HOT_THREAD) || t.equals(stopThread)) list.add(obj("id", threadId(t), "name", t.name()));
            }
        }
        respond(m, obj("threads", list));
    }

    void stackTrace(Map<String, Object> m, Map<String, Object> args) throws Exception {
        ThreadReference thread = threadById(intOf(args.get("threadId"), 0));
        if (!stopped || thread == null) {
            refuse(m, "The program isn't paused");
            return;
        }
        List<StackFrame> stack = thread.frames();
        // Not what's under the program's code (the JVM's, reflection's), and not Zyn's runtime (like assert()) and what
        // runs scripts, which the program can't see either. Java code the program calls stays
        int end = stack.size();
        for (int i = stack.size() - 1; i >= 0; i--) {
            if (isZynClass(stack.get(i).location().declaringType())) {
                end = i + 1;
                break;
            }
        }
        List<Integer> shown = new ArrayList<>();
        for (int i = 0; i < end; i++) {
            String in = stack.get(i).location().declaringType().name();
            if (!in.startsWith("zyn.runtime.") && !in.startsWith("zyn.engine.")) shown.add(i);
        }
        int first = intOf(args.get("startFrame"), 0);
        int levels = intOf(args.get("levels"), 0);
        int last = levels > 0 ? Math.min(shown.size(), first + levels) : shown.size();
        List<Object> result = new ArrayList<>();
        for (int at = first; at < last; at++) {
            int i = shown.get(at);
            Location l = stack.get(i).location();
            frames.add(new FrameRef(thread, i));
            Map<String, Object> old = oldFrame(thread, stack.size() - i, l);
            if (old != null) {
                Map<String, Object> shownOld = new LinkedHashMap<>(old);
                shownOld.remove(CALLS_OLD);
                shownOld.remove(STAYS);
                shownOld.put("id", frames.size());
                result.add(shownOld);
                continue;
            }
            Map<String, Object> f = obj("id", frames.size(), "name", frameName(l));
            ReferenceType t = l.declaringType();
            String file = fileOf.get(t);
            if (file == null && isZynClass(t)) {
                noteClass(t);
                file = fileOf.get(t);
            }
            if (file != null && file.isEmpty()) {
                f.put("source", obj("name", preludeName, "sourceReference", PRELUDE_REFERENCE, "presentationHint", "deemphasize"));
            } else if (file != null) {
                f.put("source", obj("name", Path.of(file).getFileName().toString(), "path", file));
            }
            // (Code that isn't the program's, like what runs main(), has line 0)
            f.put("line", l.lineNumber() > 0 ? l.lineNumber() : file != null ? 1 : 0);
            f.put("column", 1);
            if (file == null || file.isEmpty()) f.put("presentationHint", "subtle");
            result.add(f);
        }
        respond(m, obj("stackFrames", result, "totalFrames", shown.size()));
    }

    String frameName(Location l) {
        ReferenceType t = l.declaringType();
        String name = l.method().name();
        if (!isZynClass(t)) return simpleName(t.name()) + "." + name;
        if (List.of("zyn$run", "zyn$init", "zyn$testInit", "zyn$new", "zyn$again", "<clinit>").contains(name)) {
            try {
                return t.sourceName();
            } catch (AbsentInformationException e) {
                return name;
            }
        }
        if (name.matches("call[0-3N]") && isFn(t)) {
            // A nested fn's class: AppZyn$1fn$NAME$in$main$1
            java.util.regex.Matcher nested = java.util.regex.Pattern.compile(".*\\$\\d+fn\\$([^$]+)\\$in\\$.*").matcher(t.name());
            return nested.matches() ? nested.group(1) : "lambda";
        }
        if (name.equals("<init>")) return simpleName(t.name());
        if (name.matches("test\\$\\d+")) return testName(t, Integer.parseInt(name.substring(5)));
        // An extension function or property: ext$name$1, with a setter's as ext$__set_name$1
        if (name.startsWith("ext$") && name.lastIndexOf('$') > 4) {
            String own = name.substring(4, name.lastIndexOf('$'));
            return own.startsWith("__set_") ? "set " + own.substring(6) : own;
        }
        // A method that a reload added to a type: m$TYPE$NAME
        if (name.startsWith("m$") && name.indexOf('$', 2) > 0) return name.substring(name.indexOf('$', 2) + 1);
        return name.endsWith("$") ? name.substring(0, name.length() - 1) : name;
    }

    // A test's frame: test "name", from the names the file's class keeps
    String testName(ReferenceType t, int index) {
        Field f = t.fieldByName("zyn$tests");
        if (f != null && f.isStatic() && t.getValue(f) instanceof ArrayReference names && index < names.length() && names.getValue(index) instanceof StringReference s) {
            return "test \"" + s.value() + "\"";
        }
        return "test";
    }

    static String simpleName(String className) {
        String n = className.substring(className.lastIndexOf('.') + 1);
        return n;
    }

    FrameRef frameRef(Object id) {
        int n = intOf(id, 0);
        if (n >= 1 && n <= frames.size()) return frames.get(n - 1);
        return stopThread == null ? null : new FrameRef(stopThread, 0);
    }

    StackFrame frameOf(FrameRef r) throws Exception {
        return r.thread().frame(r.depth());
    }

    void scopes(Map<String, Object> m, Map<String, Object> args) throws Exception {
        FrameRef ref = frameRef(args.get("frameId"));
        if (!stopped || ref == null) {
            refuse(m, "The program isn't paused");
            return;
        }
        StackFrame frame = frameOf(ref);
        List<Object> scopes = new ArrayList<>();
        int locals = remember(locals(frame));
        scopeFrames.put(locals, ref);
        scopes.add(obj("name", "Locals", "presentationHint", "locals", "variablesReference", locals, "expensive", false));
        List<Var> globals = globals(frame.location().declaringType());
        if (!globals.isEmpty()) {
            int g = remember(globals);
            scopeFrames.put(g, ref);
            scopes.add(obj("name", "Globals", "variablesReference", g, "expensive", false));
        }
        respond(m, obj("scopes", scopes));
    }

    int remember(Object handle) {
        handles.add(handle);
        return handles.size();
    }

    // A Java local's Zyn name (total$3 → total), or null for the compiler's own
    static String zynName(String javaName) {
        int dollar = javaName.lastIndexOf('$');
        if (dollar <= 0 || dollar == javaName.length() - 1) return null;
        for (int i = dollar + 1; i < javaName.length(); i++) {
            if (!Character.isDigit(javaName.charAt(i))) return null;
        }
        String name = javaName.substring(0, dollar);
        return name.indexOf('$') >= 0 ? null : name;
    }

    static int zynOrder(String javaName) {
        return Integer.parseInt(javaName.substring(javaName.lastIndexOf('$') + 1));
    }

    // A frame's variables, as Zyn names them: its locals (the innermost of each name), a lambda's captured values,
    // and `this`
    List<Var> locals(StackFrame frame) {
        Map<String, Value> values = new LinkedHashMap<>();
        Map<String, Integer> order = new HashMap<>();
        ObjectReference self = null;
        try {
            self = frame.thisObject();
        } catch (Exception ignored) {
        }
        List<Var> result = new ArrayList<>();
        if (self != null && isFn(self.referenceType())) {
            for (Field f : self.referenceType().fields()) {
                if (f.name().startsWith("val$")) {
                    String z = zynName(f.name().substring(4));
                    if (z != null) {
                        values.put(z, unref(self.getValue(f)));
                        order.put(z, -1);
                    }
                } else if (f.name().startsWith("this$") && self.getValue(f) instanceof ObjectReference outer && isZynClass(outer.referenceType()) && !isFn(outer.referenceType())) {
                    result.add(new Var("this", outer));
                }
            }
        } else if (self != null && isZynClass(self.referenceType())) {
            result.add(new Var("this", self));
        }
        try {
            List<LocalVariable> vars = new ArrayList<>(frame.visibleVariables());
            vars.sort((a, b) -> Integer.compare(sortKey(a.name()), sortKey(b.name())));
            for (LocalVariable v : vars) {
                if (v.name().matches("self_\\d+")) {
                    result.add(0, new Var("this", frame.getValue(v)));
                    continue;
                }
                String z = zynName(v.name());
                if (z == null) continue;
                int n = zynOrder(v.name());
                Integer before = order.get(z);
                if (before != null && before > n) continue;
                values.remove(z);
                values.put(z, unref(frame.getValue(v)));
                order.put(z, n);
            }
        } catch (AbsentInformationException e) {
            trace("no locals in " + frame.location());
        }
        for (Map.Entry<String, Value> e : values.entrySet()) result.add(new Var(e.getKey(), e.getValue()));
        return result;
    }

    static int sortKey(String javaName) {
        return zynName(javaName) == null ? -1 : zynOrder(javaName);
    }

    // A captured `var` is in a zyn.runtime.Ref
    static Value unref(Value v) {
        if (v instanceof ObjectReference o && o.referenceType().name().equals("zyn.runtime.Ref")) {
            return o.getValue(o.referenceType().fieldByName("value"));
        }
        return v;
    }

    // The top-level values of the file [t] is in
    List<Var> globals(ReferenceType t) {
        ReferenceType file = fileClass(t);
        if (file == null) return new ArrayList<>();
        Map<String, Var> result = new LinkedHashMap<>();
        // What reloads added is in classes of its own, AppZyn$new1 and so on
        List<ReferenceType> all = new ArrayList<>(List.of(file));
        for (ReferenceType c : classes.getOrDefault(key(strOf(fileOf.get(file))), List.of())) {
            if (c.name().startsWith(file.name() + "$new") && c.name().indexOf('$', file.name().length() + 1) < 0) all.add(c);
        }
        for (ReferenceType c : all) {
            for (Field f : c.fields()) {
                String name = f.name();
                if (!f.isStatic() || f.isSynthetic() || name.startsWith("shape$")) continue;
                if (name.endsWith("$")) name = name.substring(0, name.length() - 1);
                if (name.indexOf('$') >= 0) continue;
                result.put(name, new Var(name, unref(c.getValue(f))));
            }
        }
        return new ArrayList<>(result.values());
    }

    // The class of a .zyn file's own code (its fns and top-level values): the one with zyn$init
    ReferenceType fileClass(ReferenceType t) {
        String file = fileOf.get(t);
        if (file == null || file.isEmpty()) return null;
        for (ReferenceType c : classes.getOrDefault(key(file), List.of())) {
            if (!c.methodsByName("zyn$init").isEmpty()) return c;
        }
        return null;
    }

    void variables(Map<String, Object> m, Map<String, Object> args) {
        int ref = intOf(args.get("variablesReference"), 0);
        if (!stopped || ref < 1 || ref > handles.size()) {
            refuse(m, "Those variables are gone (the program went on)");
            return;
        }
        Object handle = handles.get(ref - 1);
        @SuppressWarnings("unchecked")
        List<Var> items = handle instanceof List<?> list ? (List<Var>) list : children((Value) handle);
        List<Object> result = new ArrayList<>();
        for (Var v : items) {
            Object value = toJava(v.value());
            result.add(obj("name", v.name(), "value", preview(value), "type", typeName(value), "variablesReference", hasChildren(value) ? remember(v.value()) : 0));
        }
        respond(m, obj("variables", result));
    }

    void evaluate(Map<String, Object> m, Map<String, Object> args) {
        FrameRef frame = frameRef(args.get("frameId"));
        if (!stopped || frame == null) {
            refuse(m, "The program isn't paused");
            return;
        }
        try {
            Object value = new Eval(this, frame, false).run(strOf(args.get("expression")));
            boolean unit = value instanceof UnitValue;
            respond(m, obj("result", unit ? "" : preview(value), "type", unit ? "Unit" : typeName(value),
                "variablesReference", hasChildren(value) ? remember((Value) value) : 0));
        } catch (Exception e) {
            refuse(m, message(e));
        }
    }

    static final class UnitValue {
        static final UnitValue INSTANCE = new UnitValue();
    }

    static String message(Throwable e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }

    // ---- Values ----
    // A value as the debugger works with it: null, Long, Double, Boolean, Character, String, or an ObjectReference
    // (anything else in the program)

    Object toJava(Value v) {
        if (v == null) return null;
        if (v instanceof LongValue l) return l.value();
        if (v instanceof IntegerValue i) return (long) i.value();
        if (v instanceof ShortValue s) return (long) s.value();
        if (v instanceof ByteValue b) return (long) b.value();
        if (v instanceof DoubleValue d) return d.value();
        if (v instanceof FloatValue f) return (double) f.value();
        if (v instanceof BooleanValue b) return b.value();
        if (v instanceof CharValue c) return c.value();
        if (v instanceof StringReference s) return s.value();
        if (v instanceof ObjectReference o) {
            String type = o.referenceType().name();
            switch (type) {
                case "java.lang.Long", "java.lang.Integer", "java.lang.Short", "java.lang.Byte", "java.lang.Double", "java.lang.Float",
                    "java.lang.Boolean", "java.lang.Character" -> {
                    return toJava(o.getValue(o.referenceType().fieldByName("value")));
                }
                case "zyn.runtime.Unit" -> {
                    return UnitValue.INSTANCE;
                }
                default -> {
                    return o;
                }
            }
        }
        return v.toString();
    }

    // How a value shows: strings in quotes (when [quoted]), long ones cut short
    String preview(Object value) {
        String text = show(value, true).replace("\n", "\\n");
        return text.length() > 300 ? text.substring(0, 300) + "…" : text;
    }

    String show(Object value, boolean quoted) {
        StringBuilder sb = new StringBuilder();
        show(value, quoted, sb, 0);
        return sb.toString();
    }

    void show(Object value, boolean quoted, StringBuilder sb, int depth) {
        if (sb.length() > 1000) return;
        if (value == null) {
            sb.append("null");
        } else if (value instanceof String s) {
            sb.append(quoted ? "\"" + s + "\"" : s);
        } else if (value instanceof UnitValue) {
            sb.append("Unit");
        } else if (value instanceof ObjectReference o) {
            showObject(o, sb, depth);
        } else {
            sb.append(value);
        }
    }

    void showObject(ObjectReference o, StringBuilder sb, int depth) {
        String type = o.referenceType().name();
        if (depth > 4) {
            sb.append("…");
            return;
        }
        if (type.equals("zyn.runtime.Record")) {
            ObjectReference shape = (ObjectReference) get(o, "shape");
            String name = str(get(shape, "name"));
            List<Value> values = ((ArrayReference) get(o, "values")).getValues();
            List<String> fields = new ArrayList<>();
            for (Value f : ((ArrayReference) get(shape, "fields")).getValues()) fields.add(str(f));
            if (values.isEmpty() && Boolean.TRUE.equals(toJava(get(shape, "isVariant")))) {
                sb.append(name);
                return;
            }
            boolean result = str(get(shape, "typeName")).equals("Result") && values.size() == 1;
            sb.append(name).append("(");
            for (int i = 0; i < values.size(); i++) {
                if (i > 0) sb.append(", ");
                if (!result) sb.append(i < fields.size() ? fields.get(i) : String.valueOf(i)).append("=");
                show(toJava(values.get(i)), false, sb, depth + 1);
            }
            sb.append(")");
            return;
        }
        if (type.equals("zyn.runtime.Range")) {
            long first = (Long) toJava(get(o, "first"));
            long last = (Long) toJava(get(o, "last"));
            long step = (Long) toJava(get(o, "step"));
            sb.append(first).append("..").append(last);
            if (step != 1) sb.append(" step ").append(step);
            return;
        }
        if (isFn(o.referenceType())) {
            String name = str(get(o, "name"));
            sb.append(name.equals("<lambda>") ? "<lambda>" : "<fn " + name + ">");
            return;
        }
        List<Value> items = listItems(o);
        if (items != null) {
            sb.append("[");
            for (int i = 0; i < items.size(); i++) {
                if (i > 0) sb.append(", ");
                show(toJava(items.get(i)), false, sb, depth + 1);
                if (sb.length() > 1000) break;
            }
            sb.append("]");
            return;
        }
        List<Value[]> entries = mapEntries(o);
        if (entries != null) {
            if (entries.isEmpty()) {
                sb.append("[:]");
                return;
            }
            sb.append("[");
            for (int i = 0; i < entries.size(); i++) {
                if (i > 0) sb.append(", ");
                show(toJava(entries.get(i)[0]), false, sb, depth + 1);
                sb.append(": ");
                show(toJava(entries.get(i)[1]), false, sb, depth + 1);
                if (sb.length() > 1000) break;
            }
            sb.append("]");
            return;
        }
        if (isSecret(o)) {
            sb.append("***");
            return;
        }
        if (isZynClass(o.referenceType())) {
            // Dog(name=Rex, energy=10)
            sb.append(simpleName(type)).append("(");
            boolean first = true;
            for (Var v : fieldsOf(o)) {
                if (!first) sb.append(", ");
                first = false;
                sb.append(v.name()).append("=");
                show(toJava(v.value()), false, sb, depth + 1);
            }
            sb.append(")");
            return;
        }
        String text = depth == 0 ? javaToString(o) : null;
        sb.append(text != null ? text : simpleName(type));
    }

    // A Java object's toString(), when the debugger can run it: in the thread that stopped at an event
    String javaToString(ObjectReference o) {
        if (stopSet == null || stopThread == null || !stopped) return null;
        try {
            List<Method> methods = o.referenceType() instanceof ClassType c ? c.methodsByName("toString", "()Ljava/lang/String;") : List.of();
            if (methods.isEmpty()) return null;
            Value v = invoke(() -> o.invokeMethod(stopThread, methods.get(0), List.of(), ObjectReference.INVOKE_SINGLE_THREADED));
            return v instanceof StringReference s ? s.value() : null;
        } catch (Exception e) {
            return null;
        }
    }

    interface Invocation {
        Value run() throws Exception;
    }

    // Runs code in the stopped thread. A method only runs in a thread suspended once (by its event), and stopping
    // suspended it again with everything else, so that's undone while the method runs
    Value invoke(Invocation invocation) throws Exception {
        ThreadReference thread = stopThread;
        int extra = 0;
        try {
            while (thread.suspendCount() > 1) {
                thread.resume();
                extra++;
            }
            invoking = thread;
            return invocation.run();
        } finally {
            invoking = null;
            for (int i = 0; i < extra; i++) thread.suspend();
        }
    }

    // A no-argument method's value (a Java getter), run in the stopped thread
    Value call(ObjectReference o, String name) throws Exception {
        if (stopSet == null || stopThread == null) throw new Exception("Can't call " + name + "() after a pause: stop at a breakpoint to see it");
        if (!(o.referenceType() instanceof ClassType c)) return null;
        for (Method m : c.allMethods()) {
            if (m.name().equals(name) && m.argumentTypeNames().isEmpty() && !m.isStatic()) {
                try {
                    return invoke(() -> o.invokeMethod(stopThread, m, List.of(), ObjectReference.INVOKE_SINGLE_THREADED));
                } catch (com.sun.jdi.InvocationException e) {
                    throw new Exception(name + "() threw " + e.exception().referenceType().name());
                }
            }
        }
        return null;
    }

    static Value get(ObjectReference o, String field) {
        Field f = findField(o.referenceType(), field);
        return f == null ? null : o.getValue(f);
    }

    static Field findField(ReferenceType t, String name) {
        Field f = t.fieldByName(name);
        if (f != null) return f;
        if (t instanceof ClassType c && c.superclass() != null) return findField(c.superclass(), name);
        return null;
    }

    static String str(Value v) {
        return v instanceof StringReference s ? s.value() : String.valueOf(v);
    }

    static boolean instanceOf(ReferenceType t, String name) {
        ReferenceType at = t;
        while (at != null) {
            if (at.name().equals(name)) return true;
            at = at instanceof ClassType c ? c.superclass() : null;
        }
        return false;
    }

    boolean isFn(ReferenceType t) {
        return fnClasses.computeIfAbsent(t, k -> instanceOf(k, "zyn.runtime.Fn"));
    }

    // A list's (or a set's, or an array's) items, read from the collection's fields (so it works after a pause too),
    // or null if [o] isn't one
    List<Value> listItems(ObjectReference o) {
        if (o instanceof ArrayReference a) return a.getValues();
        String type = o.referenceType().name();
        switch (type) {
            case "java.util.ArrayList", "java.util.Vector" -> {
                int size = (int) (long) (Long) toJava(get(o, type.equals("java.util.Vector") ? "elementCount" : "size"));
                ArrayReference data = (ArrayReference) get(o, "elementData");
                return size == 0 ? List.of() : data.getValues(0, size);
            }
            case "java.util.Collections$UnmodifiableRandomAccessList", "java.util.Collections$UnmodifiableList",
                "java.util.Collections$SynchronizedRandomAccessList", "java.util.Collections$SynchronizedList" -> {
                return listItems((ObjectReference) get(o, "list"));
            }
            case "java.util.Collections$UnmodifiableSet", "java.util.Collections$UnmodifiableCollection" -> {
                return listItems((ObjectReference) get(o, "c"));
            }
            case "java.util.Arrays$ArrayList" -> {
                return ((ArrayReference) get(o, "a")).getValues();
            }
            case "java.util.ImmutableCollections$ListN", "java.util.ImmutableCollections$SetN" -> {
                List<Value> items = new ArrayList<>();
                for (Value v : ((ArrayReference) get(o, "elements")).getValues()) if (v != null) items.add(v);
                return items;
            }
            case "java.util.ImmutableCollections$List12", "java.util.ImmutableCollections$Set12" -> {
                List<Value> items = new ArrayList<>();
                items.add(get(o, "e0"));
                Value e1 = get(o, "e1");
                if (e1 != null && !(e1 instanceof ObjectReference r && r.referenceType().name().equals("java.lang.Object"))) items.add(e1);
                return items;
            }
            case "java.util.Collections$EmptyList", "java.util.Collections$EmptySet" -> {
                return List.of();
            }
            case "java.util.LinkedHashSet", "java.util.HashSet" -> {
                List<Value> items = new ArrayList<>();
                for (Value[] e : mapEntries((ObjectReference) get(o, "map"))) items.add(e[0]);
                return items;
            }
            default -> {
                return null;
            }
        }
    }

    // A map's entries (key, value), in order, or null if [o] isn't a map
    List<Value[]> mapEntries(ObjectReference o) {
        if (o == null) return null;
        String type = o.referenceType().name();
        List<Value[]> entries = new ArrayList<>();
        switch (type) {
            case "java.util.LinkedHashMap" -> {
                Value e = get(o, "head");
                while (e instanceof ObjectReference entry && entries.size() < 10000) {
                    entries.add(new Value[]{get(entry, "key"), get(entry, "value")});
                    e = get(entry, "after");
                }
                return entries;
            }
            case "java.util.HashMap" -> {
                Value table = get(o, "table");
                if (table instanceof ArrayReference t) {
                    for (Value bucket : t.getValues()) {
                        Value e = bucket;
                        while (e instanceof ObjectReference entry && entries.size() < 10000) {
                            entries.add(new Value[]{get(entry, "key"), get(entry, "value")});
                            e = get(entry, "next");
                        }
                    }
                }
                return entries;
            }
            case "java.util.Collections$UnmodifiableMap", "java.util.Collections$SynchronizedMap" -> {
                return mapEntries((ObjectReference) get(o, "m"));
            }
            case "java.util.Collections$EmptyMap" -> {
                return entries;
            }
            default -> {
                return null;
            }
        }
    }

    // An object's fields (also its superclasses'), but not static ones or the compiler's own
    // std's Secret, the one class that implements __Revealable: shown as "***", with nothing in it listed
    static boolean isSecret(ObjectReference o) {
        return o.referenceType() instanceof ClassType c && c.allInterfaces().stream().anyMatch(i -> i.name().endsWith("__Revealable"));
    }

    List<Var> fieldsOf(ObjectReference o) {
        List<Var> result = new ArrayList<>();
        if (isSecret(o)) return result;
        List<ReferenceType> chain = new ArrayList<>();
        ReferenceType at = o.referenceType();
        while (at != null && !at.name().equals("java.lang.Object")) {
            chain.add(0, at);
            at = at instanceof ClassType c ? c.superclass() : null;
        }
        for (ReferenceType t : chain) {
            for (Field f : t.fields()) {
                if (f.isStatic() || f.isSynthetic() || f.name().startsWith("zyn$")) continue;
                String name = f.name();
                if (name.endsWith("$")) name = name.substring(0, name.length() - 1);
                result.add(new Var(name, o.getValue(f)));
            }
        }
        return result;
    }

    boolean hasChildren(Object value) {
        if (!(value instanceof ObjectReference o)) return false;
        String type = o.referenceType().name();
        if (type.equals("zyn.runtime.Record")) return !((ArrayReference) get(o, "values")).getValues().isEmpty();
        if (type.equals("zyn.runtime.Range")) return true;
        if (isFn(o.referenceType())) return false;
        List<Value> items = listItems(o);
        if (items != null) return !items.isEmpty();
        List<Value[]> entries = mapEntries(o);
        if (entries != null) return !entries.isEmpty();
        return !fieldsOf(o).isEmpty();
    }

    // A value's parts: a list's items, a map's entries, a record's or object's fields
    List<Var> children(Value value) {
        List<Var> result = new ArrayList<>();
        if (!(value instanceof ObjectReference o)) return result;
        String type = o.referenceType().name();
        if (type.equals("zyn.runtime.Record")) {
            ObjectReference shape = (ObjectReference) get(o, "shape");
            List<Value> fields = ((ArrayReference) get(shape, "fields")).getValues();
            List<Value> values = ((ArrayReference) get(o, "values")).getValues();
            for (int i = 0; i < values.size(); i++) result.add(new Var(i < fields.size() ? str(fields.get(i)) : String.valueOf(i), values.get(i)));
            return result;
        }
        if (type.equals("zyn.runtime.Range")) {
            for (String f : new String[]{"first", "last", "step"}) result.add(new Var(f, get(o, f)));
            return result;
        }
        List<Value> items = listItems(o);
        if (items != null) {
            for (int i = 0; i < Math.min(items.size(), 1000); i++) result.add(new Var("[" + i + "]", items.get(i)));
            return result;
        }
        List<Value[]> entries = mapEntries(o);
        if (entries != null) {
            for (Value[] e : entries) result.add(new Var(preview(toJava(e[0])), e[1]));
            return result;
        }
        return fieldsOf(o);
    }

    String typeName(Object value) {
        if (value == null) return "Null";
        if (value instanceof Long) return "Int";
        if (value instanceof Double) return "Float";
        if (value instanceof Boolean) return "Bool";
        if (value instanceof Character) return "Char";
        if (value instanceof String) return "String";
        if (value instanceof UnitValue) return "Unit";
        ObjectReference o = (ObjectReference) value;
        String type = o.referenceType().name();
        if (type.equals("zyn.runtime.Record")) return str(get((ObjectReference) get(o, "shape"), "typeName"));
        if (type.equals("zyn.runtime.Range")) return "Range";
        if (isFn(o.referenceType())) return "Function";
        if (o instanceof ArrayReference) return "Array";
        if (mapEntries(o) != null) return "Map";
        if (type.endsWith("Set") || type.endsWith("Set12") || type.endsWith("SetN")) {
            if (listItems(o) != null) return "Set";
        }
        if (listItems(o) != null) return "List";
        return simpleName(type);
    }

    // ---- Where code is ----

    boolean isZynClass(ReferenceType t) {
        if (fileOf.containsKey(t)) return true;
        try {
            return t.sourceName().endsWith(".zyn");
        } catch (Exception e) {
            return false;
        }
    }

    // A line of the program's own code: in a .zyn file (not the prelude), with a line number
    boolean isUserCode(Location l) {
        ReferenceType t = l.declaringType();
        if (!isZynClass(t)) return false;
        if (!fileOf.containsKey(t)) noteClass(t);
        String file = fileOf.get(t);
        return file != null && !file.isEmpty() && l.lineNumber() > 0;
    }

    // ---- The program's output ----

    // Reads the program's output (stdout or stderr) as it comes. It only reads what's there, rather than waiting in
    // read(), so waitForOutput() can tell when everything printed has been read
    void pump(InputStream stream, String category) {
        Pump pump = new Pump(stream);
        Thread t = new Thread(() -> {
            byte[] buffer = new byte[8192];
            try (stream) {
                while (true) {
                    pump.reading = true;
                    int ready = stream.available();
                    if (ready == 0 && !process.isAlive()) ready = buffer.length;  // the rest, until it ends
                    if (ready > 0) {
                        int n = stream.read(buffer, 0, Math.min(ready, buffer.length));
                        if (n < 0) break;
                        synchronized (outputLock) {
                            outputs.computeIfAbsent(category, k -> new ByteArrayOutputStream()).write(buffer, 0, n);
                            lastOutput = System.nanoTime();
                        }
                    }
                    pump.reading = false;
                    if (ready == 0) Thread.sleep(5);
                }
            } catch (IOException | InterruptedException ignored) {
            } finally {
                pump.reading = false;
            }
        }, "zyn-debug-" + category);
        t.setDaemon(true);
        t.start();
        pump.thread = t;
        pumps.add(pump);
    }

    static class Pump {
        final InputStream stream;
        Thread thread;
        volatile boolean reading;  // between seeing what's there and keeping it

        Pump(InputStream stream) {
            this.stream = stream;
        }
    }

    // Waits until what the program printed has been read. It's stopped, so nothing more comes: once the pipes are
    // empty and no pump is still keeping what it read, everything is in [outputs]
    void waitForOutput() {
        long start = System.nanoTime();
        for (Pump p : pumps) {
            while (System.nanoTime() - start < 2_000_000_000L) {
                try {
                    if (p.stream.available() == 0 && !p.reading) break;
                    Thread.sleep(1);
                } catch (IOException | InterruptedException e) {
                    break;
                }
            }
        }
    }

    // Sends the program's output, a line at a time: what doesn't end with a line break yet waits a little for the
    // rest of its line (unless [all])
    void flushOutput(boolean all) {
        List<String[]> lines = new ArrayList<>();
        synchronized (outputLock) {
            boolean stale = System.nanoTime() - lastOutput > 200_000_000L;
            for (Map.Entry<String, ByteArrayOutputStream> e : outputs.entrySet()) {
                byte[] bytes = e.getValue().toByteArray();
                int start = 0;
                for (int i = 0; i < bytes.length; i++) {
                    if (bytes[i] == '\n') {
                        lines.add(new String[]{e.getKey(), new String(bytes, start, i + 1 - start, StandardCharsets.UTF_8)});
                        start = i + 1;
                    }
                }
                if ((all || stale) && start < bytes.length) {
                    lines.add(new String[]{e.getKey(), new String(bytes, start, bytes.length - start, StandardCharsets.UTF_8)});
                    start = bytes.length;
                }
                e.getValue().reset();
                e.getValue().write(bytes, start, bytes.length - start);
            }
        }
        // (Line breaks as \n: Java's println() ends lines with \r\n on Windows)
        for (String[] l : lines) output(l[1].replace("\r\n", "\n"), l[0]);
    }

    // ---- JSON helpers ----

    static Map<String, Object> obj(Object... pairs) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) m.put((String) pairs[i], pairs[i + 1]);
        return m;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> objOf(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    static List<Object> listOf(Object o) {
        return o instanceof List<?> l ? (List<Object>) l : List.of();
    }

    static String strOf(Object o) {
        return o instanceof String s ? s : "";
    }

    static String blankless(Object o) {
        return o instanceof String s && !s.isBlank() ? s : null;
    }

    static int intOf(Object o, int otherwise) {
        return o instanceof Number n ? n.intValue() : otherwise;
    }

    // A small JSON reader and writer
    static class Json {
        final String text;
        int at;

        Json(String text) {
            this.text = text;
        }

        static Object parse(String text) {
            Json j = new Json(text);
            j.space();
            return j.value();
        }

        void space() {
            while (at < text.length() && Character.isWhitespace(text.charAt(at))) at++;
        }

        Object value() {
            char c = text.charAt(at);
            if (c == '{') {
                Map<String, Object> m = new LinkedHashMap<>();
                at++;
                space();
                if (text.charAt(at) == '}') {
                    at++;
                    return m;
                }
                while (true) {
                    space();
                    String k = string();
                    space();
                    at++; // :
                    space();
                    m.put(k, value());
                    space();
                    if (text.charAt(at++) == '}') return m;
                }
            }
            if (c == '[') {
                List<Object> l = new ArrayList<>();
                at++;
                space();
                if (text.charAt(at) == ']') {
                    at++;
                    return l;
                }
                while (true) {
                    space();
                    l.add(value());
                    space();
                    if (text.charAt(at++) == ']') return l;
                }
            }
            if (c == '"') return string();
            if (text.startsWith("true", at)) {
                at += 4;
                return true;
            }
            if (text.startsWith("false", at)) {
                at += 5;
                return false;
            }
            if (text.startsWith("null", at)) {
                at += 4;
                return null;
            }
            int start = at;
            while (at < text.length() && "+-0123456789.eE".indexOf(text.charAt(at)) >= 0) at++;
            String n = text.substring(start, at);
            if (n.contains(".") || n.contains("e") || n.contains("E")) return Double.parseDouble(n);
            return Long.parseLong(n);
        }

        String string() {
            StringBuilder sb = new StringBuilder();
            at++;
            while (true) {
                char c = text.charAt(at++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    char e = text.charAt(at++);
                    switch (e) {
                        case 'n' -> sb.append('\n');
                        case 't' -> sb.append('\t');
                        case 'r' -> sb.append('\r');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'u' -> {
                            sb.append((char) Integer.parseInt(text.substring(at, at + 4), 16));
                            at += 4;
                        }
                        default -> sb.append(e);
                    }
                } else {
                    sb.append(c);
                }
            }
        }

        static String write(Object v) {
            StringBuilder sb = new StringBuilder();
            write(v, sb);
            return sb.toString();
        }

        static void write(Object v, StringBuilder sb) {
            if (v == null) {
                sb.append("null");
            } else if (v instanceof String s) {
                quote(s, sb);
            } else if (v instanceof Map<?, ?> m) {
                sb.append('{');
                boolean first = true;
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    if (!first) sb.append(',');
                    first = false;
                    quote(String.valueOf(e.getKey()), sb);
                    sb.append(':');
                    write(e.getValue(), sb);
                }
                sb.append('}');
            } else if (v instanceof List<?> l) {
                sb.append('[');
                for (int i = 0; i < l.size(); i++) {
                    if (i > 0) sb.append(',');
                    write(l.get(i), sb);
                }
                sb.append(']');
            } else {
                sb.append(v);
            }
        }

        static void quote(String s, StringBuilder sb) {
            sb.append('"');
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"' -> sb.append("\\\"");
                    case '\\' -> sb.append("\\\\");
                    case '\n' -> sb.append("\\n");
                    case '\r' -> sb.append("\\r");
                    case '\t' -> sb.append("\\t");
                    default -> {
                        if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                        else sb.append(c);
                    }
                }
            }
            sb.append('"');
        }
    }

    // ---- Evaluating ----

    // Zyn expressions the debugger can work out in a stopped program: names, fields (and Java getters), list and map
    // items, literals, arithmetic, comparisons, && || !, and `name = value` to change a variable
    static class Eval {
        final ZynDebug d;
        final FrameRef frame;
        // For conditions and logpoints: no assignments
        final boolean readOnly;
        List<String> tokens;
        int at;

        Eval(ZynDebug d, FrameRef frame, boolean readOnly) {
            this.d = d;
            this.frame = frame;
            this.readOnly = readOnly;
        }

        Object run(String code) throws Exception {
            tokens = tokenize(code);
            at = 0;
            if (tokens.isEmpty()) throw new Exception("Nothing to evaluate");
            if (tokens.size() > 2 && isName(tokens.get(0)) && tokens.get(1).equals("=")) {
                if (readOnly) throw new Exception("Can't change variables here");
                String name = tokens.get(0);
                at = 2;
                Object value = or();
                end();
                assign(name, value);
                return UnitValue.INSTANCE;
            }
            Object v = or();
            end();
            return v;
        }

        void end() throws Exception {
            if (at < tokens.size()) throw new Exception("Unexpected '" + tokens.get(at) + "': the debugger works out names, fields, items, and arithmetic on them");
        }

        static boolean isName(String t) {
            return !t.isEmpty() && (Character.isLetter(t.charAt(0)) || t.charAt(0) == '_') && !t.equals("true") && !t.equals("false") && !t.equals("null");
        }

        static List<String> tokenize(String code) throws Exception {
            List<String> tokens = new ArrayList<>();
            int i = 0;
            while (i < code.length()) {
                char c = code.charAt(i);
                if (Character.isWhitespace(c)) {
                    i++;
                } else if (Character.isLetter(c) || c == '_') {
                    int s = i;
                    while (i < code.length() && (Character.isLetterOrDigit(code.charAt(i)) || code.charAt(i) == '_')) i++;
                    tokens.add(code.substring(s, i));
                } else if (Character.isDigit(c)) {
                    int s = i;
                    while (i < code.length() && (Character.isDigit(code.charAt(i)) || code.charAt(i) == '_' ||
                        (code.charAt(i) == '.' && i + 1 < code.length() && Character.isDigit(code.charAt(i + 1))))) i++;
                    tokens.add(code.substring(s, i));
                } else if (c == '"' || c == '\'') {
                    StringBuilder sb = new StringBuilder();
                    int j = i + 1;
                    while (j < code.length() && code.charAt(j) != c) {
                        char k = code.charAt(j);
                        if (k == '\\' && j + 1 < code.length()) {
                            char e = code.charAt(++j);
                            sb.append(switch (e) {
                                case 'n' -> '\n';
                                case 't' -> '\t';
                                default -> e;
                            });
                        } else {
                            sb.append(k);
                        }
                        j++;
                    }
                    if (j >= code.length()) throw new Exception("A string without its closing quote");
                    tokens.add(c + sb.toString());
                    i = j + 1;
                } else {
                    String two = i + 1 < code.length() ? code.substring(i, i + 2) : "";
                    if (List.of("==", "!=", "<=", ">=", "&&", "||", "?.").contains(two)) {
                        tokens.add(two);
                        i += 2;
                    } else if ("+-*/%<>!=().[],".indexOf(c) >= 0) {
                        tokens.add(String.valueOf(c));
                        i++;
                    } else {
                        throw new Exception("Unexpected '" + c + "'");
                    }
                }
            }
            return tokens;
        }

        String peek() {
            return at < tokens.size() ? tokens.get(at) : "";
        }

        boolean take(String t) {
            if (peek().equals(t)) {
                at++;
                return true;
            }
            return false;
        }

        Object or() throws Exception {
            Object left = and();
            while (peek().equals("||")) {
                at++;
                int save = at;
                if (truth(left)) {
                    skipOperand(save);
                } else {
                    left = truth(and());
                }
            }
            return left;
        }

        Object and() throws Exception {
            Object left = comparison();
            while (peek().equals("&&")) {
                at++;
                int save = at;
                if (!truth(left)) {
                    skipOperand(save);
                } else {
                    left = truth(comparison());
                }
            }
            return left;
        }

        // Past an operand that isn't worked out (after true || or false &&)
        void skipOperand(int from) {
            at = from;
            int depth = 0;
            while (at < tokens.size()) {
                String t = tokens.get(at);
                if (depth == 0 && (t.equals("&&") || t.equals("||") || t.equals(")"))) return;
                if (t.equals("(") || t.equals("[")) depth++;
                if (t.equals(")") || t.equals("]")) depth--;
                at++;
            }
        }

        static boolean truth(Object v) throws Exception {
            if (v instanceof Boolean b) return b;
            throw new Exception("Expected a Bool");
        }

        Object comparison() throws Exception {
            Object left = additive();
            String op = peek();
            if (List.of("==", "!=", "<", "<=", ">", ">=").contains(op)) {
                at++;
                Object right = additive();
                return switch (op) {
                    case "==" -> same(left, right);
                    case "!=" -> !same(left, right);
                    default -> {
                        int c = compare(left, right);
                        yield switch (op) {
                            case "<" -> c < 0;
                            case "<=" -> c <= 0;
                            case ">" -> c > 0;
                            default -> c >= 0;
                        };
                    }
                };
            }
            return left;
        }

        boolean same(Object a, Object b) {
            if (a instanceof Long x && b instanceof Double y) return x.doubleValue() == y;
            if (a instanceof Double x && b instanceof Long y) return x == y.doubleValue();
            if (a instanceof ObjectReference x && b instanceof ObjectReference y) {
                return x.equals(y) || d.show(x, true).equals(d.show(y, true));
            }
            return Objects.equals(a, b);
        }

        static int compare(Object a, Object b) throws Exception {
            if (a instanceof Long x && b instanceof Long y) return Long.compare(x, y);
            if (a instanceof Number x && b instanceof Number y) return Double.compare(x.doubleValue(), y.doubleValue());
            if (a instanceof String x && b instanceof String y) return x.compareTo(y);
            if (a instanceof Character x && b instanceof Character y) return Character.compare(x, y);
            throw new Exception("Can't compare these");
        }

        Object additive() throws Exception {
            Object left = multiplicative();
            while (peek().equals("+") || peek().equals("-")) {
                String op = tokens.get(at++);
                Object right = multiplicative();
                if (op.equals("+") && left instanceof String s) left = s + d.show(right, false);
                else left = arithmetic(op, left, right);
            }
            return left;
        }

        Object multiplicative() throws Exception {
            Object left = unary();
            while (peek().equals("*") || peek().equals("/") || peek().equals("%")) {
                String op = tokens.get(at++);
                left = arithmetic(op, left, unary());
            }
            return left;
        }

        static Object arithmetic(String op, Object a, Object b) throws Exception {
            if (a instanceof Long x && b instanceof Long y) {
                if ((op.equals("/") || op.equals("%")) && y == 0) throw new Exception("Division by zero");
                return switch (op) {
                    case "+" -> x + y;
                    case "-" -> x - y;
                    case "*" -> x * y;
                    case "/" -> x / y;
                    default -> x % y;
                };
            }
            if (a instanceof Number x && b instanceof Number y) {
                double p = x.doubleValue();
                double q = y.doubleValue();
                return switch (op) {
                    case "+" -> p + q;
                    case "-" -> p - q;
                    case "*" -> p * q;
                    case "/" -> p / q;
                    default -> p % q;
                };
            }
            throw new Exception("Can't use " + op + " on these");
        }

        Object unary() throws Exception {
            if (take("!")) return !truth(unary());
            if (take("-")) {
                Object v = unary();
                if (v instanceof Long l) return -l;
                if (v instanceof Double x) return -x;
                throw new Exception("Can't negate that");
            }
            return postfix();
        }

        Object postfix() throws Exception {
            Object v = primary();
            while (true) {
                if (peek().equals(".") || peek().equals("?.")) {
                    boolean safe = tokens.get(at).equals("?.");
                    at++;
                    String name = tokens.get(at++);
                    boolean called = false;
                    if (peek().equals("(") && at + 1 < tokens.size() && tokens.get(at + 1).equals(")")) {
                        at += 2;
                        called = true;
                    }
                    if (v == null) {
                        if (safe) continue;
                        throw new Exception("Can't get '" + name + "' of null");
                    }
                    v = member(v, name, called);
                } else if (peek().equals("[")) {
                    at++;
                    Object index = or();
                    if (!take("]")) throw new Exception("Expected ']'");
                    v = item(v, index);
                } else {
                    return v;
                }
            }
        }

        Object primary() throws Exception {
            String t = peek();
            if (t.isEmpty()) throw new Exception("Expected a value");
            at++;
            if (t.equals("(")) {
                Object v = or();
                if (!take(")")) throw new Exception("Expected ')'");
                return v;
            }
            if (t.equals("true")) return true;
            if (t.equals("false")) return false;
            if (t.equals("null")) return null;
            if (t.charAt(0) == '"') return t.substring(1);
            if (t.charAt(0) == '\'') return t.length() > 1 ? t.charAt(1) : '\0';
            if (Character.isDigit(t.charAt(0))) {
                String n = t.replace("_", "");
                return n.contains(".") ? (Object) Double.parseDouble(n) : (Object) Long.parseLong(n);
            }
            if (isName(t)) return name(t);
            throw new Exception("Unexpected '" + t + "'");
        }

        Object name(String name) throws Exception {
            StackFrame f = d.frameOf(frame);
            for (Var v : d.locals(f)) {
                if (v.name().equals(name)) return d.toJava(v.value());
            }
            // A field of `this`
            for (Var v : d.locals(f)) {
                if (v.name().equals("this") && v.value() instanceof ObjectReference self) {
                    for (Var field : d.fieldsOf(self)) {
                        if (field.name().equals(name)) return d.toJava(field.value());
                    }
                }
            }
            for (Var v : d.globals(f.location().declaringType())) {
                if (v.name().equals(name)) return d.toJava(v.value());
            }
            throw new Exception("Unknown variable '" + name + "'");
        }

        Object member(Object v, String name, boolean called) throws Exception {
            if (v instanceof String s) {
                if (name.equals("length")) return (long) s.length();
                if (name.equals("isEmpty") && called) return s.isEmpty();
                if (name.equals("uppercase") && called) return s.toUpperCase(java.util.Locale.ROOT);
                if (name.equals("lowercase") && called) return s.toLowerCase(java.util.Locale.ROOT);
                throw new Exception("The debugger can't get a string's '" + name + "'");
            }
            if (!(v instanceof ObjectReference o)) throw new Exception("A " + d.typeName(v) + " has no '" + name + "'");
            String type = o.referenceType().name();
            if (type.equals("zyn.runtime.Record")) {
                for (Var field : d.children(o)) {
                    if (field.name().equals(name)) return d.toJava(field.value());
                }
            }
            if (type.equals("zyn.runtime.Range") && List.of("first", "last", "step").contains(name)) return d.toJava(get(o, name));
            List<Value> items = d.listItems(o);
            List<Value[]> entries = items == null ? d.mapEntries(o) : null;
            if (items != null || entries != null) {
                int size = items != null ? items.size() : entries.size();
                if (name.equals("size")) return (long) size;
                if (name.equals("isEmpty") && called) return size == 0;
                if (name.equals("isNotEmpty") && called) return size != 0;
                if (items != null && name.equals("first") && called && size > 0) return d.toJava(items.get(0));
                if (items != null && name.equals("last") && called && size > 0) return d.toJava(items.get(size - 1));
            }
            if (!called) {
                for (Var field : d.fieldsOf(o)) {
                    if (field.name().equals(name)) return d.toJava(field.value());
                }
            }
            // A Java method, or a getter: player.name is getName()
            String cap = name.isEmpty() ? name : Character.toUpperCase(name.charAt(0)) + name.substring(1);
            for (String method : called ? List.of(name) : List.of("get" + cap, "is" + cap, name)) {
                Value r = d.call(o, method);
                if (r != null || hasMethod(o, method)) return d.toJava(r);
            }
            throw new Exception("A " + d.typeName(v) + " has no '" + name + "'");
        }

        static boolean hasMethod(ObjectReference o, String name) {
            if (!(o.referenceType() instanceof ClassType c)) return false;
            for (Method m : c.allMethods()) {
                if (m.name().equals(name) && m.argumentTypeNames().isEmpty()) return true;
            }
            return false;
        }

        Object item(Object v, Object index) throws Exception {
            if (v instanceof String s && index instanceof Long i) {
                if (i < 0 || i >= s.length()) throw new Exception("Index " + i + " is out of bounds (length " + s.length() + ")");
                return s.charAt((int) (long) i);
            }
            if (v instanceof ObjectReference o) {
                List<Value> items = d.listItems(o);
                if (items != null && index instanceof Long i) {
                    if (i < 0 || i >= items.size()) throw new Exception("Index " + i + " is out of bounds (size " + items.size() + ")");
                    return d.toJava(items.get((int) (long) i));
                }
                List<Value[]> entries = d.mapEntries(o);
                if (entries != null) {
                    for (Value[] e : entries) {
                        if (same(d.toJava(e[0]), index)) return d.toJava(e[1]);
                    }
                    return null;
                }
            }
            throw new Exception("Can't index a " + d.typeName(v));
        }

        // name = value: a local, a captured var, or a top-level value
        void assign(String name, Object value) throws Exception {
            StackFrame f = d.frameOf(frame);
            LocalVariable best = null;
            try {
                for (LocalVariable v : f.visibleVariables()) {
                    if (name.equals(zynName(v.name())) && (best == null || zynOrder(v.name()) > zynOrder(best.name()))) best = v;
                }
            } catch (AbsentInformationException ignored) {
            }
            if (best != null) {
                Value current = f.getValue(best);
                if (current instanceof ObjectReference cell && cell.referenceType().name().equals("zyn.runtime.Ref")) {
                    Field field = cell.referenceType().fieldByName("value");
                    cell.setValue(field, boxed(value));
                } else {
                    f.setValue(best, mirror(value, best.type()));
                }
                return;
            }
            ReferenceType file = d.fileClass(f.location().declaringType());
            if (file instanceof ClassType c) {
                for (Field field : c.fields()) {
                    String n = field.name().endsWith("$") ? field.name().substring(0, field.name().length() - 1) : field.name();
                    if (field.isStatic() && n.equals(name)) {
                        Value current = c.getValue(field);
                        if (current instanceof ObjectReference cell && cell.referenceType().name().equals("zyn.runtime.Ref")) {
                            cell.setValue(cell.referenceType().fieldByName("value"), boxed(value));
                        } else {
                            c.setValue(field, mirror(value, field.type()));
                        }
                        return;
                    }
                }
            }
            throw new Exception("Unknown variable '" + name + "'");
        }

        Value mirror(Object value, Type type) throws Exception {
            VirtualMachine vm = d.vm;
            if (value == null) return null;
            if (type instanceof LongType && value instanceof Long l) return vm.mirrorOf(l);
            if (type instanceof IntegerType && value instanceof Long l) return vm.mirrorOf((int) (long) l);
            if (type instanceof DoubleType && value instanceof Number n) return vm.mirrorOf(n.doubleValue());
            if (type instanceof FloatType && value instanceof Number n) return vm.mirrorOf(n.floatValue());
            if (type instanceof BooleanType && value instanceof Boolean b) return vm.mirrorOf(b);
            if (type instanceof CharType && value instanceof Character c) return vm.mirrorOf(c);
            if (value instanceof String s) return vm.mirrorOf(s);
            if (value instanceof ObjectReference o) return o;
            if (type.name().equals("java.lang.Object")) return boxed(value);
            throw new Exception("That value doesn't fit a " + type.name());
        }

        // A value as an object in the program (Long.valueOf(...)): only when stopped at an event
        Value boxed(Object value) throws Exception {
            VirtualMachine vm = d.vm;
            if (value == null || value instanceof ObjectReference) return (Value) value;
            if (value instanceof String s) return vm.mirrorOf(s);
            if (d.stopSet == null) throw new Exception("Can't change this variable after a pause: stop at a breakpoint to change it");
            String box;
            String signature;
            Value primitive;
            if (value instanceof Long l) {
                box = "java.lang.Long";
                signature = "(J)Ljava/lang/Long;";
                primitive = vm.mirrorOf(l);
            } else if (value instanceof Double x) {
                box = "java.lang.Double";
                signature = "(D)Ljava/lang/Double;";
                primitive = vm.mirrorOf(x);
            } else if (value instanceof Boolean b) {
                box = "java.lang.Boolean";
                signature = "(Z)Ljava/lang/Boolean;";
                primitive = vm.mirrorOf(b);
            } else if (value instanceof Character c) {
                box = "java.lang.Character";
                signature = "(C)Ljava/lang/Character;";
                primitive = vm.mirrorOf(c);
            } else {
                throw new Exception("Can't store that value");
            }
            List<ReferenceType> types = vm.classesByName(box);
            if (types.isEmpty() || !(types.get(0) instanceof ClassType c)) throw new Exception("Can't store that value");
            Method valueOf = c.concreteMethodByName("valueOf", signature);
            return d.invoke(() -> c.invokeMethod(d.stopThread, valueOf, Collections.singletonList(primitive), ObjectReference.INVOKE_SINGLE_THREADED));
        }
    }
}
