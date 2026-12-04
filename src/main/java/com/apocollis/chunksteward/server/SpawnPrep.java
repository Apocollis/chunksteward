package com.apocollis.chunksteward.server;

import com.apocollis.chunksteward.ChunkSteward;
import com.apocollis.chunksteward.config.ChunkStewardConfig;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.List;
import java.util.concurrent.locks.LockSupport;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.DimensionManager;

/**
 * "Preparing spawn area" on the worker pipeline. Vanilla generates a 25 x 25 start region in
 * {@code MinecraftServer.initialWorldChunkLoad} before the first tick, so nothing ran on the workers: they start from the
 * first tick and ranking only runs per tick.
 *
 * <p>Terrain: the workers start before the loop, and each chunk the loop generates queues the next
 * {@code pipeline.spawnPrepWindow} chunks of the known order ({@link SpawnPrepOrder}), so the loop installs finished
 * terrain instead of generating it.
 *
 * <p>Populate and light ({@code pipeline.spawnPrepFeatures}): staged populate and the worker light pass need the server
 * thread to be known and their results applied from the tick end. Neither exists during prep, so this class marks the
 * thread, keeps a private tick counter and, when no populate is running on the thread, runs the apply steps a tick would
 * ({@link #pump}). At the end it waits for the staged jobs and light passes (up to {@code spawnPrepSettleSeconds}),
 * finishes what is left inline and replays the held light, so the spawn is as finished as it was when everything ran inline.
 * Server thread only.
 */
public final class SpawnPrep {
    private static final long PUMP_NANOS = 25_000_000L;

    private static volatile boolean active;
    private static boolean features;
    private static boolean pumping;
    private static WorldServer world;
    private static int dimension;
    private static long[] order = new long[0];
    private static final Long2IntOpenHashMap INDEX = new Long2IntOpenHashMap();
    private static int lastIndex;
    private static int pseudoTick;
    private static long lastPump;
    private static long startNanos;
    private static long installedAtStart;

    private static final SpawnPrepOrder.Skip SKIP = new SpawnPrepOrder.Skip() {
        @Override
        public boolean skip(int x, int z) {
            return TerrainPipeline.prepSkip(world, x, z);
        }
    };

    private SpawnPrep() {
    }

    /** True while the prep loop runs and this class owns the borrowed tick state. */
    public static boolean active() {
        return active;
    }

    /** Head of {@code initialWorldChunkLoad}. Never throws: a failure leaves the prep exactly as vanilla. */
    public static void begin(MinecraftServer server) {
        active = false;
        features = false;
        try {
            ChunkStewardConfig.Pipeline cfg = ChunkStewardConfig.pipeline;
            if (!cfg.spawnPrep) {
                return;
            }
            WorldServer overworld = DimensionManager.getWorld(0);
            if (overworld == null || !TerrainPipeline.startForPrep(overworld)) {
                return;
            }
            BlockPos spawn = overworld.getSpawnPoint();
            world = overworld;
            dimension = 0;
            order = SpawnPrepOrder.positions(spawn.getX(), spawn.getZ());
            INDEX.clear();
            INDEX.defaultReturnValue(-1);
            for (int i = 0; i < order.length; i++) {
                INDEX.put(order[i], i);
            }
            lastIndex = -1;
            pseudoTick = 0;
            lastPump = 0L;
            startNanos = System.nanoTime();
            installedAtStart = TerrainPipeline.installedCount();
            features = cfg.spawnPrepFeatures;
            if (features) {
                TickMonitor.beginPrep();
            }
            active = true;
            ChunkSteward.LOGGER.info("spawn prep: workers running for the start region ({} chunks, window {}, populate and light {})",
                    order.length, cfg.spawnPrepWindow, features ? "on the workers too" : "inline");
            queueAhead(-1);
        } catch (RuntimeException failed) {
            active = false;
            ChunkSteward.LOGGER.warn("spawn prep: could not start, the prep runs as in vanilla", failed);
        }
    }

    /** From {@link TerrainPipeline#takeGenerated} on the server thread: a prep chunk is about to be generated. */
    static void onGenerate(int dim, int x, int z) {
        if (!active || dim != dimension) {
            return;
        }
        try {
            int index = INDEX.get(ChunkLong.pack(x, z));
            if (index >= 0 && index != lastIndex) {
                lastIndex = index;
                queueAhead(index);
            }
            if (features) {
                pump(false);
            }
        } catch (RuntimeException failed) {
            ChunkSteward.LOGGER.warn("spawn prep step failed at {}, {}", x, z, failed);
        }
    }

    private static void queueAhead(int index) {
        List<int[]> next = SpawnPrepOrder.window(order, index, ChunkStewardConfig.pipeline.spawnPrepWindow, SKIP);
        if (!next.isEmpty()) {
            TerrainPipeline.prepRank(dimension, next);
        }
    }

    /**
     * What a tick end does for staged work, run from the prep loop. Only between populates: a real tick never applies a
     * staged job in the middle of one.
     */
    private static void pump(boolean force) {
        if (pumping) {
            return;
        }
        long now = System.nanoTime();
        if (!force && now - lastPump < PUMP_NANOS) {
            return;
        }
        if (StageGate.inPopulate() || PopulateHold.scopeOpen()) {
            return;
        }
        pumping = true;
        lastPump = now;
        try {
            TickMonitor.prepTick(++pseudoTick);
            FeatureLane.onTickStart();
            FeatureLane.onTickEnd();
            LightQueue.onTickEnd();
            LightAudit.onTickEnd();
            TailFix.onTickEnd();
            PopulateQueue.drain();
            PopulateHoldQueue.tick(world);
        } finally {
            pumping = false;
        }
    }

    private static boolean settled() {
        return FeatureLane.queued() == 0 && LightAudit.inFlight() == 0 && PopulateQueue.size() == 0;
    }

    /** Return of {@code initialWorldChunkLoad}. */
    public static void end(MinecraftServer server) {
        if (!active) {
            return;
        }
        long loopNanos = System.nanoTime() - startNanos;
        long settleStart = System.nanoTime();
        boolean timedOut = false;
        try {
            if (features) {
                long limit = settleStart + ChunkStewardConfig.pipeline.spawnPrepSettleSeconds * 1_000_000_000L;
                while (!settled() && server.isServerRunning()) {
                    if (System.nanoTime() > limit) {
                        timedOut = true;
                        break;
                    }
                    pump(true);
                    LockSupport.parkNanos(2_000_000L);
                }
                FeatureLane.drainAll();
                pump(true);
                // Light the held records now: their chunks are the spawn area and are sent as soon as the player joins.
                PopulateHoldQueue.flushWorld(world);
            }
        } catch (RuntimeException failed) {
            ChunkSteward.LOGGER.warn("spawn prep: settling failed, the rest finishes on normal ticks", failed);
        } finally {
            active = false;
            if (features) {
                TickMonitor.endPrep();
            }
        }
        long installed = TerrainPipeline.installedCount() - installedAtStart;
        ChunkSteward.LOGGER.info("spawn prep: {} chunks asked, {} installed from the workers, loop {} s, settle {} s{}",
                order.length, installed, String.format("%.1f", loopNanos / 1.0e9),
                String.format("%.1f", (System.nanoTime() - settleStart) / 1.0e9),
                timedOut ? " (timed out; the rest finishes on normal ticks)" : "");
    }
}
