package com.apocollis.chunksteward.server;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Pure gating and 4x4 window change-fingerprint cache for periodic background {@link LightAudit} scans. Kept free of
 * Minecraft types so it can be unit-tested directly.
 */
final class LightAuditGate {
    static final int MAX_SEEN = 4096;
    static final int SLOW_TICK_COOLDOWN_TICKS = 20;

    private static final class TileKey {
        final int dimension;
        final int tileX;
        final int tileZ;

        TileKey(int dimension, int tileX, int tileZ) {
            this.dimension = dimension;
            this.tileX = tileX;
            this.tileZ = tileZ;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof TileKey)) {
                return false;
            }
            TileKey other = (TileKey) obj;
            return dimension == other.dimension && tileX == other.tileX && tileZ == other.tileZ;
        }

        @Override
        public int hashCode() {
            int h = dimension;
            h = 31 * h + tileX;
            h = 31 * h + tileZ;
            return h;
        }
    }

    private final Map<TileKey, Long> seen = new LinkedHashMap<TileKey, Long>(128, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<TileKey, Long> eldest) {
            return size() > MAX_SEEN;
        }
    };

    static boolean shouldRun(boolean enabled, boolean pipelineActive, double loadFactor, boolean savePaused,
                             boolean generatingChunks, int ticksSinceSlowTick, int queuedAudits,
                             int lightQueuePending, int featureQueueSize, int ticksSinceLastRun,
                             int intervalTicks) {
        return enabled
                && pipelineActive
                && loadFactor >= 1.0
                && !savePaused
                && !generatingChunks
                && ticksSinceSlowTick > SLOW_TICK_COOLDOWN_TICKS
                && queuedAudits == 0
                && lightQueuePending == 0
                && featureQueueSize == 0
                && ticksSinceLastRun >= intervalTicks;
    }

    /** Deterministic 64-bit fingerprint of all 16 chunk change counters in a 4x4 read window. */
    static long windowSignature(int[] changes16) {
        long h = 0x9E3779B97F4A7C15L;
        for (int i = 0; i < changes16.length; i++) {
            long x = (changes16[i] & 0xFFFFFFFFL) + ((long) (i + 1) * 0xBF58476D1CE4E5B9L);
            x = (x ^ (x >>> 30)) * 0xBF58476D1CE4E5B9L;
            x = (x ^ (x >>> 27)) * 0x94D049BB133111EBL;
            h ^= x ^ (x >>> 31);
            h = Long.rotateLeft(h, 27) * 0x9E3779B97F4A7C15L + 0x517CC1B727220A95L;
        }
        h ^= h >>> 33;
        h *= 0xFF51AFD7ED558CCDL;
        h ^= h >>> 33;
        return h;
    }

    synchronized boolean isSeen(int dimension, int tileX, int tileZ, long signature) {
        Long cached = seen.get(new TileKey(dimension, tileX, tileZ));
        return cached != null && cached.longValue() == signature;
    }

    synchronized void record(int dimension, int tileX, int tileZ, long signature) {
        seen.put(new TileKey(dimension, tileX, tileZ), Long.valueOf(signature));
    }

    synchronized void invalidateCardinalNeighbors(int dimension, int tileX, int tileZ) {
        seen.remove(new TileKey(dimension, tileX - 1, tileZ));
        seen.remove(new TileKey(dimension, tileX + 1, tileZ));
        seen.remove(new TileKey(dimension, tileX, tileZ - 1));
        seen.remove(new TileKey(dimension, tileX, tileZ + 1));
    }

    synchronized void clear(int dimension) {
        for (Iterator<TileKey> it = seen.keySet().iterator(); it.hasNext(); ) {
            if (it.next().dimension == dimension) {
                it.remove();
            }
        }
    }

    synchronized void reset() {
        seen.clear();
    }

    synchronized int size() {
        return seen.size();
    }
}
