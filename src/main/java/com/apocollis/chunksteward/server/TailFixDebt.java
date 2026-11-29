package com.apocollis.chunksteward.server;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * RTG's tail {@code fixLightingAround} that was skipped for a staged chunk because a worker light pass was going to
 * light it. Each skip is a debt for that chunk: settled when light is installed for the chunk, and if it is still open
 * after the limit the skipped fix runs after all, so RTG's overhang repair is never lost to a dropped or abandoned pass.
 * Pure bookkeeping, no Minecraft or RTG types; server thread only.
 */
final class TailFixDebt {
    static final int CAP = 4096;

    private static final class Key {
        final int dimension;
        final int x;
        final int z;

        Key(int dimension, int x, int z) {
            this.dimension = dimension;
            this.x = x;
            this.z = z;
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof Key)) {
                return false;
            }
            Key key = (Key) other;
            return dimension == key.dimension && x == key.x && z == key.z;
        }

        @Override
        public int hashCode() {
            return (dimension * 31 + x) * 31 + z;
        }
    }

    private final Map<Key, Integer> open = new LinkedHashMap<Key, Integer>();

    void owe(int dimension, int x, int z, int tick) {
        Key key = new Key(dimension, x, z);
        open.remove(key);
        open.put(key, tick);
        Iterator<Key> oldest = open.keySet().iterator();
        while (open.size() > CAP && oldest.hasNext()) {
            oldest.next();
            oldest.remove();
        }
    }

    /** Light was installed for the chunk: its debt is paid. True when there was one. */
    boolean settle(int dimension, int x, int z) {
        return open.remove(new Key(dimension, x, z)) != null;
    }

    /** The debts open for at least {@code limit} ticks as {dimension, x, z}, removed from the book. */
    List<int[]> overdue(int tick, int limit) {
        List<int[]> due = new ArrayList<int[]>();
        if (open.isEmpty()) {
            return due;
        }
        for (Iterator<Map.Entry<Key, Integer>> it = open.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Key, Integer> entry = it.next();
            if (tick - entry.getValue() >= limit) {
                Key key = entry.getKey();
                due.add(new int[] {key.dimension, key.x, key.z});
                it.remove();
            }
        }
        return due;
    }

    int size() {
        return open.size();
    }

    void clear() {
        open.clear();
    }
}
