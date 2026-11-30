package demo;

/** Handlers get events. A Zyn class can implement it, or a Zyn lambda can be one. */
public interface Handler {
    void handle(Event e);

    default String name() {
        return "a handler";
    }
}
