package zyn.runtime;

import java.util.Iterator;
import java.util.NoSuchElementException;

/** An Int range like 0..10, 0..<10 or (0..10).step(2). Stored inclusively, like the interpreter's. */
public final class Range implements Iterable<Long> {
    public final long first;
    public final long last;
    public final long step;

    public Range(long first, long last, long step) {
        this.first = first;
        this.last = last;
        this.step = step;
    }

    public boolean contains(long x) {
        boolean inBounds = step > 0 ? (x >= first && x <= last) : (x <= first && x >= last);
        return inBounds && (x - first) % step == 0;
    }

    @Override
    public Iterator<Long> iterator() {
        return new Iterator<>() {
            private long next = first;
            private boolean done = step > 0 ? first > last : first < last;

            @Override public boolean hasNext() { return !done; }

            @Override
            public Long next() {
                if (done) throw new NoSuchElementException();
                long value = next;
                // Stop before stepping past the end, so ranges near the largest Int don't overflow
                if (step > 0 ? value > last - step : value < last - step) done = true;
                else next = value + step;
                return value;
            }
        };
    }

    @Override public boolean equals(Object o) {
        return o instanceof Range r && r.first == first && r.last == last && r.step == step;
    }

    @Override public int hashCode() { return Long.hashCode(first) * 31 + Long.hashCode(last) * 7 + Long.hashCode(step); }

    @Override public String toString() { return step == 1 ? first + ".." + last : first + ".." + last + " step " + step; }
}
