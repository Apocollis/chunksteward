package com.apocollis.chunksteward.server;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Chunks around one that a caller other than the player throttle asked the server thread for (a mod preparing a
 * footprint, a teleport command). Such callers ask for one chunk after another, so the neighbours are queued as
 * speculative worker jobs and the next requests find a finished chunk instead of generating on the server thread.
 * Pure bookkeeping; {@link TerrainPipeline#rank} reads it.
 */
final class CallerHints {
    static final int CAP = 512;

    private final Map<PipelineKey, Long> cells = new LinkedHashMap<PipelineKey, Long>();
    private int lastDimension;
    private int lastX;
    private int lastZ;

    /** Records the square of {@code radius} around the chunk, centre excluded, until {@code nowNanos + ttlNanos}. */
    synchronized void note(int dimension, int x, int z, int radius, long nowNanos, long ttlNanos) {
        if (radius <= 0) {
            return;
        }
        lastDimension = dimension;
        lastX = x;
        lastZ = z;
        long until = nowNanos + ttlNanos;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                PipelineKey key = new PipelineKey(dimension, x + dx, z + dz);
                cells.remove(key);
                cells.put(key, until);
            }
        }
        Iterator<PipelineKey> oldest = cells.keySet().iterator();
        while (cells.size() > CAP && oldest.hasNext()) {
            oldest.next();
            oldest.remove();
        }
    }

    /** Live cells nearest the last noted chunk first, at most {@code limit}, skipping those {@code skip} rejects. */
    synchronized List<int[]> collect(int limit, long nowNanos, Skip skip) {
        List<int[]> found = new ArrayList<int[]>();
        if (limit <= 0 || cells.isEmpty()) {
            return found;
        }
        Iterator<Map.Entry<PipelineKey, Long>> it = cells.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<PipelineKey, Long> entry = it.next();
            PipelineKey key = entry.getKey();
            if (entry.getValue() < nowNanos || skip.skip(key.dimension, key.x, key.z)) {
                it.remove();
                continue;
            }
            found.add(new int[] {key.dimension, key.x, key.z});
        }
        final int centreDimension = lastDimension;
        final int centreX = lastX;
        final int centreZ = lastZ;
        found.sort((a, b) -> Long.compare(distance(a, centreDimension, centreX, centreZ),
                distance(b, centreDimension, centreX, centreZ)));
        return found.size() > limit ? new ArrayList<int[]>(found.subList(0, limit)) : found;
    }

    synchronized int size() {
        return cells.size();
    }

    synchronized void clear() {
        cells.clear();
    }

    private static long distance(int[] cell, int dimension, int x, int z) {
        long dx = cell[1] - x;
        long dz = cell[2] - z;
        return (cell[0] == dimension ? 0L : 1L << 40) + dx * dx + dz * dz;
    }

    interface Skip {
        /** True when the chunk needs no job (already loaded, generated or finished); it is forgotten. */
        boolean skip(int dimension, int x, int z);
    }
}
