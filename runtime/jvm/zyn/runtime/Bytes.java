package zyn.runtime;

import java.util.Arrays;

/** Zyn's Bytes: binary data that never changes. Prints as Bytes(68 69 ff). */
public final class Bytes {
    final byte[] data;

    /** Takes [data] as it is: the caller doesn't change it afterwards. */
    public Bytes(byte[] data) {
        this.data = data;
    }

    /** A copy of the bytes, for Java code that wants a byte[]. */
    public byte[] toByteArray() {
        return data.clone();
    }

    public int size() {
        return data.length;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Bytes b && Arrays.equals(data, b.data);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(data);
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("Bytes(");
        for (int i = 0; i < data.length; i++) {
            if (i > 0) sb.append(' ');
            sb.append(Character.forDigit((data[i] >> 4) & 15, 16)).append(Character.forDigit(data[i] & 15, 16));
        }
        return sb.append(')').toString();
    }
}
