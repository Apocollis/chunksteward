package com.apocollis.chunksteward.server;

import com.apocollis.chunksteward.config.ChunkStewardConfig;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraftforge.common.DimensionManager;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The separate light pass ({@code features.separateLight}): a populated chunk is lit once, after its blocks are final,
 * instead of inside every populate job that overlaps it. A populate applied on the server thread asks for the 2x2 tiles
 * its write window touches ({@link LightGate}); this queue holds each tile until the gate opens (the 3x3 chunks that write
 * the tile are loaded, populated and not held by a staged job) or the chunk has waited {@code features.lightWaitTicks},
 * then hands it to {@link LightAudit#submitPost} for a worker. A pass the server drops because a chunk changed meanwhile
 * comes back here, up to {@code features.lightRetries} tries.
 *
 * <p>Server thread only, except {@link #pending()}.
 */
public final class LightQueue {
    private static final class Entry {
        final WorldServer world;
        final int tileX;
        final int tileZ;
        final long requestedNanos;
        final int firstTick;
        final int attempts;

        Entry(WorldServer world, int tileX, int tileZ, long requestedNanos, int firstTick, int attempts) {
            this.world = world;
            this.tileX = tileX;
            this.tileZ = tileZ;
            this.requestedNanos = requestedNanos;
            this.firstTick = firstTick;
            this.attempts = attempts;
        }
    }

    private static final Map<Long, Entry> PENDING = new LinkedHashMap<Long, Entry>();
    private static final int PER_TICK = 48;

    private LightQueue() {
    }

    private static long key(int dimension, int tileX, int tileZ) {
        return ((long) dimension << 52) ^ (((long) tileX & 0x3FFFFFFL) << 26) ^ ((long) tileZ & 0x3FFFFFFL);
    }

    static int pending() {
        synchronized (PENDING) {
            return PENDING.size();
        }
    }

    /** Drops queued tiles belonging to an unloading dimension. */
    public static void clear(int dimension) {
        synchronized (PENDING) {
            for (Iterator<Map.Entry<Long, Entry>> it = PENDING.entrySet().iterator(); it.hasNext(); ) {
                if (it.next().getValue().world.provider.getDimension() == dimension) {
                    it.remove();
                }
            }
        }
    }

    /** Clears all queued tiles on server stop or session reset. */
    public static void reset() {
        synchronized (PENDING) {
            PENDING.clear();
        }
    }

    /** True when a tile that holds the chunk or one of its eight neighbours still waits for its worker light pass. */
    static boolean pendingNear(int dimension, int cx, int cz) {
        synchronized (PENDING) {
            if (PENDING.isEmpty()) {
                return false;
            }
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (PENDING.containsKey(key(dimension, LightGate.tile(cx + dx), LightGate.tile(cz + dz)))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** A populate of chunk (cx, cz) was applied: its write window's tiles need light. */
    static void request(WorldServer world, int cx, int cz) {
        int dimension = world.provider.getDimension();
        long now = System.nanoTime();
        synchronized (PENDING) {
            for (int[] tile : LightGate.tilesTouched(cx, cz)) {
                long key = key(dimension, tile[0], tile[1]);
                if (!PENDING.containsKey(key)) {
                    PENDING.put(key, new Entry(world, tile[0], tile[1], now, TickMonitor.tick, 0));
                }
            }
        }
    }

    /** A dropped pass: tried again unless it has used its tries or the world unloaded. */
    static void requeue(LightAudit.Job job) {
        int dimension = job.world.provider.getDimension();
        if (DimensionManager.getWorld(dimension) != job.world
                || !LightGate.shouldRetry(job.attempts + 1, ChunkStewardConfig.features.lightRetries)) {
            FeatureStats.count(FeatureStats.RETRY_EXHAUSTED);
            return;
        }
        int tileX = LightGate.tile(job.cx);
        int tileZ = LightGate.tile(job.cz);
        FeatureStats.count(FeatureStats.POST_LIGHT_RETRIED);
        synchronized (PENDING) {
            PENDING.put(key(dimension, tileX, tileZ),
                    new Entry(job.world, tileX, tileZ, job.requestedNanos, TickMonitor.tick, job.attempts + 1));
        }
    }

    /** Server thread, tick end: hands the tiles whose gate is open (or that waited long enough) to the workers. */
    static void onTickEnd() {
        List<Map.Entry<Long, Entry>> due;
        synchronized (PENDING) {
            if (PENDING.isEmpty()) {
                return;
            }
            due = new ArrayList<Map.Entry<Long, Entry>>(Math.min(PENDING.size(), PER_TICK * 4));
            for (Iterator<Map.Entry<Long, Entry>> it = PENDING.entrySet().iterator(); it.hasNext() && due.size() < PER_TICK * 4; ) {
                due.add(it.next());
            }
        }
        int wait = ChunkStewardConfig.features.lightWaitTicks;
        int submitted = 0;
        for (Map.Entry<Long, Entry> row : due) {
            Entry entry = row.getValue();
            int age = TickMonitor.tick - entry.firstTick;
            boolean gone = DimensionManager.getWorld(entry.world.provider.getDimension()) != entry.world;
            boolean run = !gone && LightGate.shouldRun(gateOpen(entry), age, wait);
            boolean done = gone;
            if (run) {
                LightAudit.Job job = LightAudit.submitPost(entry.world, LightGate.first(entry.tileX),
                        LightGate.first(entry.tileZ), entry.attempts, entry.requestedNanos);
                if (job != null) {
                    FeatureStats.count(FeatureStats.LIGHT_PASSES);
                    done = true;
                    submitted++;
                } else if (LightGate.shouldAbandon(age, wait)) {
                    FeatureStats.count(FeatureStats.DROP_ABANDONED);
                    FeatureStats.count(FeatureStats.POST_LIGHT_DROPPED);
                    done = true;
                }
            }
            if (done) {
                synchronized (PENDING) {
                    PENDING.remove(row.getKey(), entry);
                }
            }
            if (submitted >= PER_TICK) {
                break;
            }
        }
    }

    /** Every chunk of the 3x3 that writes the tile is loaded, populated and not held by a staged job. */
    private static boolean gateOpen(Entry entry) {
        WorldServer world = entry.world;
        int dimension = world.provider.getDimension();
        int x0 = LightGate.first(entry.tileX) - 1;
        int z0 = LightGate.first(entry.tileZ) - 1;
        boolean all = true;
        boolean held = false;
        for (int dx = 0; dx < 3 && all; dx++) {
            for (int dz = 0; dz < 3; dz++) {
                Chunk chunk = StageGate.peek(world.getChunkProvider(), x0 + dx, z0 + dz);
                if (chunk == null || !chunk.isTerrainPopulated()) {
                    all = false;
                    break;
                }
            }
        }
        // The pass reads the 4x4 window, one ring more than writes the tile: a staged job holding any of it would drop the
        // pass at apply (258 of 393 drops in the 2026-11-24 23:29 flight were this).
        int first = LightGate.first(entry.tileX);
        int firstZ = LightGate.first(entry.tileZ);
        for (int dx = FeatureWindow.READ_LOW; dx <= FeatureWindow.READ_HIGH && !held; dx++) {
            for (int dz = FeatureWindow.READ_LOW; dz <= FeatureWindow.READ_HIGH; dz++) {
                if (FeatureLane.holds(dimension, first + dx, firstZ + dz)) {
                    held = true;
                    break;
                }
            }
        }
        return LightGate.blocksFinal(all, held);
    }
}
