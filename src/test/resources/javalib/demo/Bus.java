package demo;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/** Calls @Listen methods that take one Event, the way event systems find handlers. */
public class Bus {
    private final List<Object> listeners = new ArrayList<>();
    private final List<Handler> handlers = new ArrayList<>();

    public void register(Object listener) {
        listeners.add(listener);
    }

    public void add(Handler h) {
        handlers.add(h);
    }

    public int fire(Event e) throws Exception {
        int calls = 0;
        for (Object l : listeners) {
            for (Method m : l.getClass().getDeclaredMethods()) {
                if (m.isAnnotationPresent(Listen.class) && m.getParameterCount() == 1 && m.getParameterTypes()[0] == Event.class) {
                    m.invoke(l, e);
                    calls++;
                }
            }
        }
        for (Handler h : handlers) {
            h.handle(e);
            calls++;
        }
        return calls;
    }

    public static <T, R> List<R> mapAll(List<T> items, Function<T, R> f) {
        List<R> out = new ArrayList<>();
        for (T item : items) out.add(f.apply(item));
        return out;
    }

    public static String describe(Shape s) {
        return s.describe();
    }
}
