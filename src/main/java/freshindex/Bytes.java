package freshindex;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;

/** A growing byte array, little-endian. */
final class Bytes {
    private static final VarHandle INT = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    byte[] array;
    int size;

    Bytes(int capacity) {
        array = new byte[capacity];
    }

    private int reserve(int n) {
        int at = size;
        size = Math.addExact(size, n);
        if (size > array.length) array = Arrays.copyOf(array, (int) Math.min(Integer.MAX_VALUE - 8, Math.max(size, array.length * 3L / 2 + 8)));
        return at;
    }

    void putInt(int v) {
        int at = reserve(4);
        INT.set(array, at, v);
    }

    void putLong(long v) {
        int at = reserve(8);
        LONG.set(array, at, v);
    }

    void put(byte[] source, int length) {
        int at = reserve(length);
        System.arraycopy(source, 0, array, at, length);
    }

    /** Seven bits per byte, low bits first; the top bit says that more follow. */
    void putVarint(int v) {
        while ((v & ~0x7F) != 0) {
            int at = reserve(1);
            array[at] = (byte) (v | 0x80);
            v >>>= 7;
        }
        int at = reserve(1);
        array[at] = (byte) v;
    }
}
