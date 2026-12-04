package com.apocollis.chunksteward.server;

import com.apocollis.chunksteward.config.ChunkStewardConfig;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;
import net.minecraftforge.event.world.ChunkEvent;
import net.minecraftforge.event.world.WorldEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * The drain for {@link PopulateHold}. A populated chunk whose light was recorded waits here, held unsent, until a
 * worker light pass installs its light ({@link PopulateHold#dropPending}) or its replay runs. A chunk within
 * {@code features.populateHoldImmediateChunks} of a player replays at populate return. Each tick the drain replays the
 * nearest chunks first within a small slice (more for chunks within {@code features.populateHoldNearChunks}), with a
 * floor of one chunk per tick, and none beyond the floor while the server is behind. With {@code features.separateLight}
 * a queued chunk first waits {@code features.populateHoldLightSettleTicks} (and while its light tile is still queued), so the worker pass can win; after
 * {@code features.populateHoldMaxAgeTicks} it replays regardless. Pending work also runs before the chunk is saved
 * (unload) and when its world unloads.
 */
public final class PopulateHoldQueue {
    private static final double SLICE_MS = 4.0;
    private static final double NEAR_SLICE_MS = 8.0;

    private static final Map<World, Map<Long, PopulateHold.Record>> QUEUES =
            Collections.synchronizedMap(new WeakHashMap<World, Map<Long, PopulateHold.Record>>());

    private PopulateHoldQueue() {
    }

    static int pending() {
        int n = 0;
        synchronized (QUEUES) {
            for (Map<Long, PopulateHold.Record> queue : QUEUES.values()) {
                synchronized (queue) {
                    n += queue.size();
                }
            }
        }
        return n;
    }

    /** Takes one chunk's record at populate return: replay now when a player is that close, else queue it. */
    static void take(World world, PopulateHold.Record record) {
        Chunk chunk = record.chunk;
        int immediate = ChunkStewardConfig.features.populateHoldImmediateChunks;
        PopulateHold.count(PopulateHold.TAKEN);
        if (immediate >= 0 && playerWithin(world, chunk.x, chunk.z, immediate)) {
            PopulateHold.count(PopulateHold.IMMEDIATE);
            PopulateHold.replay(record);
            return;
        }
        record.queued = true;
        record.queuedTick = world.getTotalWorldTime();
        Map<Long, PopulateHold.Record> queue;
        synchronized (QUEUES) {
            queue = QUEUES.get(world);
            if (queue == null) {
                queue = new LinkedHashMap<Long, PopulateHold.Record>();
                QUEUES.put(world, queue);
            }
        }
        synchronized (queue) {
            queue.put(ChunkPos.asLong(chunk.x, chunk.z), record);
        }
    }

    /**
     * True when the record is waiting in its world's queue. A record that was queued but is no longer here has no
     * owner: nothing will replay it, so the chunk's light check must not stay cancelled for it.
     */
    static boolean owns(PopulateHold.Record record) {
        Chunk chunk = record.chunk;
        Map<Long, PopulateHold.Record> queue = QUEUES.get(chunk.getWorld());
        if (queue == null) {
            return false;
        }
        synchronized (queue) {
            return queue.get(ChunkPos.asLong(chunk.x, chunk.z)) == record;
        }
    }

    /** The record became obsolete (a worker installed the light): it no longer waits for a replay. */
    static void forget(PopulateHold.Record record) {
        Chunk chunk = record.chunk;
        Map<Long, PopulateHold.Record> queue = QUEUES.get(chunk.getWorld());
        if (queue != null) {
            synchronized (queue) {
                if (queue.get(ChunkPos.asLong(chunk.x, chunk.z)) == record) {
                    queue.remove(ChunkPos.asLong(chunk.x, chunk.z));
                }
            }
        }
    }

    private static boolean playerWithin(World world, int chunkX, int chunkZ, int chunks) {
        if (chunks < 0) {
            return false;
        }
        for (EntityPlayer player : world.playerEntities) {
            if (Math.abs((MathHelper.floor(player.posX) >> 4) - chunkX) <= chunks
                    && Math.abs((MathHelper.floor(player.posZ) >> 4) - chunkZ) <= chunks) {
                return true;
            }
        }
        return false;
    }

    private static double nearestPlayerDistSq(World world, int cx, int cz) {
        double best = Double.MAX_VALUE;
        for (EntityPlayer player : world.playerEntities) {
            double dx = (MathHelper.floor(player.posX) >> 4) - cx;
            double dz = (MathHelper.floor(player.posZ) >> 4) - cz;
            best = Math.min(best, dx * dx + dz * dz);
        }
        return best == Double.MAX_VALUE ? 1.0e12 : best;
    }

    /** Server thread, once per tick per world (called from the world tick event). */
    private static void tick(World world) {
        Map<Long, PopulateHold.Record> queue = QUEUES.get(world);
        if (queue == null) {
            return;
        }
        List<PopulateHold.Record> records;
        synchronized (queue) {
            if (queue.isEmpty()) {
                return;
            }
            records = new ArrayList<PopulateHold.Record>(queue.values());
        }
        ChunkStewardConfig.Features features = ChunkStewardConfig.features;
        long now = world.getTotalWorldTime();
        int n = records.size();
        final double[] dist = new double[n];
        Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) {
            Chunk c = records.get(i).chunk;
            dist[i] = nearestPlayerDistSq(world, c.x, c.z);
            order[i] = i;
        }
        Arrays.sort(order, (a, b) -> Double.compare(dist[a], dist[b]));
        boolean behind = PacingView.loadFactor() < 1.0;
        long start = System.nanoTime();
        int units = 0;
        for (int slot = 0; slot < n; slot++) {
            PopulateHold.Record record = records.get(order[slot]);
            Chunk chunk = record.chunk;
            long age = now - record.queuedTick;
            boolean old = age > features.populateHoldMaxAgeTicks;
            boolean priority = playerWithin(world, chunk.x, chunk.z, features.populateHoldNearChunks);
            if (!old && features.enabled && features.separateLight) {
                int dim = world.provider.getDimension();
                boolean expectingWorkerLight = FeatureLane.holdsNear(dim, chunk.x, chunk.z)
                        || LightQueue.pendingNear(dim, chunk.x, chunk.z)
                        || LightAudit.postPendingNear(dim, chunk.x, chunk.z);
                if (LightGate.shouldWaitForLightPass(true, true, expectingWorkerLight, false, priority,
                        age, features.populateHoldNearSettleTicks, features.populateHoldLightSettleTicks)) {
                    continue;
                }
            }
            if (!old && units >= 1) {
                double limit = priority ? NEAR_SLICE_MS : SLICE_MS;
                if (behind || (System.nanoTime() - start) / 1_000_000.0 >= limit) {
                    if (!priority) {
                        break;
                    }
                    continue;
                }
            }
            synchronized (queue) {
                queue.remove(ChunkPos.asLong(chunk.x, chunk.z));
            }
            PopulateHold.count(old ? PopulateHold.REPLAY_OLD : priority ? PopulateHold.REPLAY_NEAR : PopulateHold.REPLAY_DRAIN);
            PopulateHold.replay(record);
            units++;
        }
    }

    private static void flushChunk(World world, Chunk chunk) {
        PopulateHold.Record record = ((PopulateHold.Pending) chunk).chunksteward$pending();
        if (record == null) {
            return;
        }
        Map<Long, PopulateHold.Record> queue = QUEUES.get(world);
        if (queue != null) {
            synchronized (queue) {
                queue.remove(ChunkPos.asLong(chunk.x, chunk.z));
            }
        }
        PopulateHold.clearUnloadRequested(record);
        PopulateHold.count(PopulateHold.REPLAY_FLUSH);
        PopulateHold.replay(record);
    }

    /** Replays every pending populate-light record in {@code world} before save or unload. */
    public static void flushWorld(World world) {
        Map<Long, PopulateHold.Record> queue = QUEUES.remove(world);
        if (queue == null) {
            return;
        }
        List<PopulateHold.Record> records;
        synchronized (queue) {
            records = new ArrayList<PopulateHold.Record>(queue.values());
            queue.clear();
        }
        for (PopulateHold.Record record : records) {
            PopulateHold.clearUnloadRequested(record);
            PopulateHold.count(PopulateHold.REPLAY_FLUSH);
            PopulateHold.replay(record);
        }
    }

    /** Replays every pending populate-light record across all loaded worlds before server-stop save. */
    public static void flushAll() {
        List<World> worlds;
        synchronized (QUEUES) {
            if (QUEUES.isEmpty()) {
                return;
            }
            worlds = new ArrayList<World>(QUEUES.keySet());
        }
        for (World world : worlds) {
            flushWorld(world);
        }
    }

    static void reset() {
        synchronized (QUEUES) {
            QUEUES.clear();
        }
    }

    @Mod.EventBusSubscriber(modid = "chunksteward")
    public static final class Events {
        @SubscribeEvent
        public static void onWorldTick(net.minecraftforge.fml.common.gameevent.TickEvent.WorldTickEvent event) {
            if (event.phase != net.minecraftforge.fml.common.gameevent.TickEvent.Phase.END || event.world == null
                    || event.world.isRemote) {
                return;
            }
            tick(event.world);
        }

        @SubscribeEvent
        public static void onChunkUnload(ChunkEvent.Unload event) {
            World world = event.getWorld();
            if (world != null && !world.isRemote) {
                flushChunk(world, event.getChunk());
            }
        }

        @SubscribeEvent
        public static void onWorldUnload(WorldEvent.Unload event) {
            World world = event.getWorld();
            if (world != null && !world.isRemote) {
                int dim = world.provider.getDimension();
                flushWorld(world);
                LightQueue.clear(dim);
                LightAudit.clear(dim);
            }
        }
    }
}
