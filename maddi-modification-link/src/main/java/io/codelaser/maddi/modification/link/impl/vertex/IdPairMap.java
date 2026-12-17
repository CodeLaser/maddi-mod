package io.codelaser.maddi.modification.link.impl.vertex;

import java.util.Arrays;

/** From two ids to an id, without a string or an object per question; -1 when absent. */
final class IdPairMap {
    private static final long FREE = -1L;

    private long[] keys = new long[256];
    private int[] values = new int[256];
    private int size;

    IdPairMap() {
        Arrays.fill(keys, FREE);
    }

    private static long key(int a, int b) {
        return (long) a << 32 | b & 0xFFFFFFFFL;
    }

    private static int slot(long key, int length) {
        long h = key * 0x9E3779B97F4A7C15L;
        return (int) (h ^ h >>> 32) & length - 1;
    }

    /** both ids at least 0 */
    int get(int a, int b) {
        long key = key(a, b);
        for (int i = slot(key, keys.length); ; i = i + 1 & keys.length - 1) {
            if (keys[i] == key) return values[i];
            if (keys[i] == FREE) return -1;
        }
    }

    void put(int a, int b, int value) {
        if (2 * (size + 1) > keys.length) grow();
        insert(key(a, b), value);
    }

    private void insert(long key, int value) {
        int i = slot(key, keys.length);
        while (keys[i] != FREE && keys[i] != key) i = i + 1 & keys.length - 1;
        if (keys[i] == FREE) size++;
        keys[i] = key;
        values[i] = value;
    }

    private void grow() {
        long[] oldKeys = keys;
        int[] oldValues = values;
        keys = new long[2 * oldKeys.length];
        values = new int[keys.length];
        Arrays.fill(keys, FREE);
        size = 0;
        for (int i = 0; i < oldKeys.length; i++) if (oldKeys[i] != FREE) insert(oldKeys[i], oldValues[i]);
    }
}
