package com.apocollis.chunksteward.server;

import com.apocollis.chunksteward.ChunkSteward;
import com.apocollis.chunksteward.config.ChunkStewardConfig;
import com.apocollis.chunksteward.mixin.AccessorPlayerChunkMapEntry;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.server.management.PlayerChunkMapEntry;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraft.world.gen.ChunkProviderServer;
import net.minecraftforge.common.DimensionManager;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Light audit of chunks that are already loaded ({@code /chunksteward light fix} and periodic background audits): a
 * terrain worker computes the light of a chunk's 2x2 window with the {@link com.apocollis.chunksteward.light.LightEngine}
 * and the server thread installs it where it differs from what the chunk holds, resending the changed sections to
 * players who have the chunk.
 *
 * <p>Unlike a feature job the chunks are live, so the work is optimistic: the server records each of the 4x4 window's
 * chunks' block-change counter when it queues the job, and installs only if every counter is the same when the worker
 * is done and every chunk is still the loaded one. A chunk that changed meanwhile is dropped and counted, and can be
 * audited again. Workers take an audit only when no terrain job or staged job is waiting.
 */
public final class LightAudit {
    private static final Object LOCK = new Object();
    private static final ArrayDeque<Job> QUEUE = new ArrayDeque<Job>();
    private static final List<Job> RUNNING_POST = new ArrayList<Job>();
    private static final ArrayDeque<Job> FINISHED = new ArrayDeque<Job>();
    static final AtomicInteger QUEUED = new AtomicInteger();
    private static final LightAuditGate GATE = new LightAuditGate();
    private static int lastPeriodicTick = Integer.MIN_VALUE / 2;

    private LightAudit() {
    }

    static final class Job {
        final WorldServer world;
        final int cx;
        final int cz;
        final Chunk[] window = new Chunk[FeatureWindow.readCount()];
        final int[] changes = new int[FeatureWindow.readCount()];
        volatile LightResult result;
        volatile boolean failed;
        /** A post-populate job: also computes every column height, and installs light populated (see {@link #submitPost}). */
        final boolean post;
        /** A periodic background audit: fingerprints the 4x4 window on clean/fixed install. */
        final boolean periodic;
        final long windowSignature;
        /** Tries already made for this tile (separate light pass). */
        int attempts;
        /** When the populate that asked for this light was applied. */
        long requestedNanos = System.nanoTime();

        Job(WorldServer world, int cx, int cz) {
            this(world, cx, cz, false, false, 0L);
        }

        Job(WorldServer world, int cx, int cz, boolean post) {
            this(world, cx, cz, post, false, 0L);
        }

        Job(WorldServer world, int cx, int cz, boolean post, boolean periodic, long windowSignature) {
            this.world = world;
            this.cx = cx;
            this.cz = cz;
            this.post = post;
            this.periodic = periodic;
            this.windowSignature = windowSignature;
        }
    }

    /** Server thread: queues the 2x2 windows (one per chunk pair) within {@code radius} chunks of the entity. */
    static int submit(WorldServer world, Entity near, int radius) {
        ChunkProviderServer provider = world.getChunkProvider();
        int px = near == null ? 0 : ((int) Math.floor(near.posX)) >> 4;
        int pz = near == null ? 0 : ((int) Math.floor(near.posZ)) >> 4;
        int queued = 0;
        int startX = (px - radius) & ~1;
        int startZ = (pz - radius) & ~1;
        for (int cx = startX; cx <= px + radius; cx += 2) {
            for (int cz = startZ; cz <= pz + radius; cz += 2) {
                Job job = new Job(world, cx, cz);
                if (!capture(provider, job)) {
                    continue;
                }
                synchronized (LOCK) {
                    QUEUE.addLast(job);
                }
                queued++;
            }
        }
        QUEUED.addAndGet(queued);
        TerrainPipeline.wakeWorkers();
        return queued;
    }

    /**
     * Server thread, after a staged populate whose light the worker did not install: queues the 2x2 write window of chunk
     * (cx, cz) for a worker to compute the light and every column height from the final blocks. Unlike an audit it
     * accepts chunks that are not light populated yet (Arcana Quest Tweaks holds them that way until its relight replays).
     * Returns false when a chunk of the 4x4 window is not loaded or another staged job holds it.
     */
    static boolean submitPost(WorldServer world, int cx, int cz) {
        return submitPost(world, cx, cz, 0, System.nanoTime()) != null;
    }

    /** As above, for the separate light pass: the job remembers its tries and when its populate was applied. */
    static Job submitPost(WorldServer world, int cx, int cz, int attempts, long requestedNanos) {
        Job job = new Job(world, cx, cz, true);
        job.attempts = attempts;
        job.requestedNanos = requestedNanos;
        if (!capture(world.getChunkProvider(), job)) {
            return null;
        }
        synchronized (LOCK) {
            QUEUE.addLast(job);
        }
        QUEUED.incrementAndGet();
        TerrainPipeline.wakeWorkers();
        return job;
    }

    /**
     * Worker thread: the next post-populate light job whose 4x4 window does not overlap an in-flight or unapplied post
     * job, ahead of terrain and staged work (a held chunk waits for it). Serializing overlapping windows ensures two
     * workers never treat each other's chunks as unlit at the same time and skip cross-border checks.
     */
    static Job takePostForWorker() {
        synchronized (LOCK) {
            for (Iterator<Job> it = QUEUE.iterator(); it.hasNext(); ) {
                Job job = it.next();
                if (!job.post || conflictsWithInFlightPost(job)) {
                    continue;
                }
                it.remove();
                RUNNING_POST.add(job);
                return job;
            }
        }
        return null;
    }

    private static boolean conflictsWithInFlightPost(Job job) {
        for (Job running : RUNNING_POST) {
            if (overlapsPost(job, running)) {
                return true;
            }
        }
        for (Job finished : FINISHED) {
            if (finished.post && overlapsPost(job, finished)) {
                return true;
            }
        }
        return false;
    }

    private static boolean overlapsPost(Job a, Job b) {
        return a.world.provider.getDimension() == b.world.provider.getDimension()
                && Math.abs(a.cx - b.cx) <= 2 && Math.abs(a.cz - b.cz) <= 2;
    }

    /** True when a post-populate light job covers chunk (cx, cz) or any of its eight neighbours. */
    static boolean postPendingNear(int dimension, int cx, int cz) {
        synchronized (LOCK) {
            for (Job job : QUEUE) {
                if (job.post && coversNear(job, dimension, cx, cz)) {
                    return true;
                }
            }
            for (Job job : RUNNING_POST) {
                if (coversNear(job, dimension, cx, cz)) {
                    return true;
                }
            }
            for (Job job : FINISHED) {
                if (job.post && coversNear(job, dimension, cx, cz)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean coversNear(Job job, int dimension, int cx, int cz) {
        return job.world.provider.getDimension() == dimension
                && cx >= job.cx - 1 && cx <= job.cx + 2
                && cz >= job.cz - 1 && cz <= job.cz + 2;
    }

    /** Drops queued jobs for an unloading dimension so workers do not compute light for it. */
    public static void clear(int dimension) {
        int removed = 0;
        synchronized (LOCK) {
            for (Iterator<Job> it = QUEUE.iterator(); it.hasNext(); ) {
                if (it.next().world.provider.getDimension() == dimension) {
                    it.remove();
                    removed++;
                }
            }
        }
        if (removed > 0) {
            QUEUED.addAndGet(-removed);
        }
        GATE.clear(dimension);
    }

    public static void reset() {
        synchronized (LOCK) {
            QUEUE.clear();
            RUNNING_POST.clear();
            FINISHED.clear();
        }
        QUEUED.set(0);
        GATE.reset();
        lastPeriodicTick = Integer.MIN_VALUE / 2;
    }

    /**
     * Server thread, tick end: when workers and the server are idle, queues a small batch of settled 2x2 tiles around
     * players whose 4x4 window fingerprint has not yet been audited cleanly. Uses {@link StageGate#peek} so pending
     * unloads are never cancelled.
     */
    static void periodicTick() {
        ChunkStewardConfig.Features features = ChunkStewardConfig.features;
        if (!LightAuditGate.shouldRun(features.lightAuditEnabled, TerrainPipeline.isPipelineActive(),
                TickMonitor.loadFactor(), TickMonitor.savePaused(), PacingView.generatingChunks(),
                TickMonitor.ticksSince(TickMonitor.lastSlowTick), QUEUED.get(), LightQueue.pending(),
                FeatureLane.queued(), TickMonitor.ticksSince(lastPeriodicTick), features.lightAuditIntervalTicks)) {
            return;
        }
        lastPeriodicTick = TickMonitor.tick;
        int radius = features.lightAuditRadiusChunks;
        int maxTiles = features.lightAuditTilesPerRun;
        int queued = 0;
        for (WorldServer world : DimensionManager.getWorlds()) {
            if (queued >= maxTiles) {
                break;
            }
            if (!Dimensions.applies(world.provider.getDimension()) || world.playerEntities.isEmpty()) {
                continue;
            }
            queued += submitPeriodicWorld(world, radius, maxTiles - queued);
        }
        if (queued > 0) {
            TerrainPipeline.wakeWorkers();
        }
    }

    private static int submitPeriodicWorld(WorldServer world, int radius, int limit) {
        if (limit <= 0) {
            return 0;
        }
        ChunkProviderServer provider = world.getChunkProvider();
        Set<Long> seenTiles = new HashSet<Long>();
        List<int[]> candidates = new ArrayList<int[]>();
        for (EntityPlayer player : world.playerEntities) {
            int px = MathHelper.floor(player.posX) >> 4;
            int pz = MathHelper.floor(player.posZ) >> 4;
            int minTx = LightGate.tile(px - radius);
            int maxTx = LightGate.tile(px + radius);
            int minTz = LightGate.tile(pz - radius);
            int maxTz = LightGate.tile(pz + radius);
            for (int tx = minTx; tx <= maxTx; tx++) {
                for (int tz = minTz; tz <= maxTz; tz++) {
                    if (!seenTiles.add(ChunkPos.asLong(tx, tz))) {
                        continue;
                    }
                    int distSq = minTilePlayerDistSq(world, tx, tz);
                    candidates.add(new int[] {tx, tz, distSq});
                }
            }
        }
        if (candidates.isEmpty()) {
            return 0;
        }
        Collections.sort(candidates, new Comparator<int[]>() {
            @Override
            public int compare(int[] a, int[] b) {
                return Integer.compare(a[2], b[2]);
            }
        });
        int queued = 0;
        for (int[] tile : candidates) {
            if (queued >= limit) {
                break;
            }
            Job job = capturePeriodic(provider, world, tile[0], tile[1]);
            if (job == null) {
                continue;
            }
            synchronized (LOCK) {
                QUEUE.addLast(job);
            }
            QUEUED.incrementAndGet();
            queued++;
        }
        return queued;
    }

    private static int minTilePlayerDistSq(WorldServer world, int tx, int tz) {
        int centerX = LightGate.first(tx);
        int centerZ = LightGate.first(tz);
        int best = Integer.MAX_VALUE;
        for (EntityPlayer player : world.playerEntities) {
            int dx = (MathHelper.floor(player.posX) >> 4) - centerX;
            int dz = (MathHelper.floor(player.posZ) >> 4) - centerZ;
            int d = dx * dx + dz * dz;
            if (d < best) {
                best = d;
            }
        }
        return best;
    }

    private static Job capturePeriodic(ChunkProviderServer provider, WorldServer world, int tx, int tz) {
        int dimension = world.provider.getDimension();
        int cx = LightGate.first(tx);
        int cz = LightGate.first(tz);
        Chunk[] window = new Chunk[FeatureWindow.readCount()];
        int[] changes = new int[FeatureWindow.readCount()];
        for (int dx = FeatureWindow.READ_LOW; dx <= FeatureWindow.READ_HIGH; dx++) {
            for (int dz = FeatureWindow.READ_LOW; dz <= FeatureWindow.READ_HIGH; dz++) {
                Chunk chunk = StageGate.peek(provider, cx + dx, cz + dz);
                if (chunk == null || !chunk.isTerrainPopulated() || !chunk.isLightPopulated()
                        || FeatureLane.holds(dimension, chunk.x, chunk.z)
                        || PopulateHold.isPending(chunk)) {
                    return null;
                }
                int i = FeatureWindow.index(cx, cz, chunk.x, chunk.z);
                window[i] = chunk;
                changes[i] = ((ChunkChanges) chunk).chunksteward$changes();
            }
        }
        long sig = LightAuditGate.windowSignature(changes);
        if (GATE.isSeen(dimension, tx, tz, sig)) {
            return null;
        }
        Job job = new Job(world, cx, cz, false, true, sig);
        System.arraycopy(window, 0, job.window, 0, window.length);
        System.arraycopy(changes, 0, job.changes, 0, changes.length);
        return job;
    }

    private static void dropPost(Job job, int reason) {
        FeatureStats.count(reason);
        FeatureStats.count(FeatureStats.POST_LIGHT_DROPPED);
        if (ChunkStewardConfig.features.separateLight) {
            LightQueue.requeue(job);
        }
    }

    private static boolean capture(ChunkProviderServer provider, Job job) {
        int dimension = job.world.provider.getDimension();
        for (int dx = FeatureWindow.READ_LOW; dx <= FeatureWindow.READ_HIGH; dx++) {
            for (int dz = FeatureWindow.READ_LOW; dz <= FeatureWindow.READ_HIGH; dz++) {
                Chunk chunk = provider.getLoadedChunk(job.cx + dx, job.cz + dz);
                if (chunk == null || (!job.post && (!chunk.isTerrainPopulated() || !chunk.isLightPopulated()))
                        || FeatureLane.holds(dimension, chunk.x, chunk.z)) {
                    return false;
                }
                int i = FeatureWindow.index(job.cx, job.cz, chunk.x, chunk.z);
                job.window[i] = chunk;
                job.changes[i] = ((ChunkChanges) chunk).chunksteward$changes();
            }
        }
        return true;
    }

    static boolean hasQueued() {
        synchronized (LOCK) {
            return !QUEUE.isEmpty();
        }
    }

    /** Audit and post-populate light jobs queued, running on a worker, or finished and not yet applied. */
    static int inFlight() {
        return QUEUED.get();
    }

    /** Worker thread: the next audit, or null. */
    static Job takeForWorker() {
        synchronized (LOCK) {
            return QUEUE.pollFirst();
        }
    }

    /** Worker thread: computes the window's light from the live chunks. */
    static void execute(final Job job) {
        try {
            job.result = LightAdapter.compute(job.world, new LightAdapter.Source() {
                @Override
                public IBlockState state(int x, int y, int z) {
                    return job.window[FeatureWindow.index(job.cx, job.cz, x >> 4, z >> 4)].getBlockState(x, y, z);
                }

                @Override
                public Chunk chunk(int chunkX, int chunkZ) {
                    return job.window[FeatureWindow.index(job.cx, job.cz, chunkX, chunkZ)];
                }
            }, job.cx, job.cz, ChunkStewardConfig.features.lightBoundaryChecks, null, job.post);
        } catch (Throwable error) {
            job.failed = true;
        } finally {
            synchronized (LOCK) {
                if (job.post) {
                    RUNNING_POST.remove(job);
                }
                FINISHED.addLast(job);
            }
        }
    }

    /** Server thread, tick end: applies finished audits within a small budget (at least one). */
    static void onTickEnd() {
        if (QUEUED.get() == 0) {
            return;
        }
        long deadline = System.nanoTime() + 3_000_000L;
        boolean first = true;
        while (true) {
            Job job;
            synchronized (LOCK) {
                if (FINISHED.isEmpty() || (!first && System.nanoTime() > deadline)) {
                    return;
                }
                job = FINISHED.pollFirst();
            }
            first = false;
            QUEUED.decrementAndGet();
            apply(job);
        }
    }

    private static void apply(Job job) {
        if (job.post) {
            applyPost(job);
            return;
        }
        if (job.failed || job.result == null) {
            FeatureStats.count(FeatureStats.AUDIT_FAILED);
            return;
        }
        ChunkProviderServer provider = job.world.getChunkProvider();
        int dimension = job.world.provider.getDimension();
        for (Chunk chunk : job.window) {
            int i = FeatureWindow.index(job.cx, job.cz, chunk.x, chunk.z);
            if (StageGate.peek(provider, chunk.x, chunk.z) != chunk
                    || ((ChunkChanges) chunk).chunksteward$changes() != job.changes[i]
                    || FeatureLane.holds(dimension, chunk.x, chunk.z)
                    || (job.periodic && PopulateHold.isPending(chunk))) {
                FeatureStats.count(FeatureStats.AUDIT_CHANGED);
                return;
            }
        }
        LightResult light = job.result;
        long changedChunks = 0;
        for (int dx = 0; dx < 2; dx++) {
            for (int dz = 0; dz < 2; dz++) {
                Chunk chunk = job.window[FeatureWindow.index(job.cx, job.cz, job.cx + dx, job.cz + dz)];
                int mask = LightStage.installArrays(chunk, light, dz * 2 + dx);
                if (mask != 0) {
                    changedChunks++;
                    chunk.markDirty();
                    resend(job.world, chunk, mask);
                }
            }
        }
        int tileX = LightGate.tile(job.cx);
        int tileZ = LightGate.tile(job.cz);
        if (changedChunks == 0) {
            FeatureStats.count(FeatureStats.AUDIT_CLEAN);
            if (job.periodic) {
                GATE.record(dimension, tileX, tileZ, job.windowSignature);
            }
            return;
        }
        if (job.world.provider.hasSkyLight()) {
            for (long packed : light.skyBoundary) {
                job.world.checkLightFor(EnumSkyBlock.SKY, BlockPos.fromLong(packed));
            }
        }
        for (long packed : light.blockBoundary) {
            job.world.checkLightFor(EnumSkyBlock.BLOCK, BlockPos.fromLong(packed));
        }
        FeatureStats.count(FeatureStats.AUDIT_FIXED);
        FeatureStats.countMany(FeatureStats.AUDIT_CHUNKS, changedChunks);
        if (job.periodic) {
            GATE.record(dimension, tileX, tileZ, job.windowSignature);
            GATE.invalidateCardinalNeighbors(dimension, tileX, tileZ);
        }
    }

    /**
     * A post-populate job: installs the worker's heights and light when no chunk of the window changed since the
     * job was queued, marks the chunks light populated, and tells mods that deferred light work for them (Arcana Quest
     * Tweaks' relight queue) it is obsolete.
     */
    private static void applyPost(Job job) {
        if (job.failed || job.result == null) {
            dropPost(job, FeatureStats.DROP_FAILED);
            return;
        }
        ChunkProviderServer provider = job.world.getChunkProvider();
        boolean unloaded = false;
        boolean held = false;
        boolean own = false;
        boolean ring = false;
        for (Chunk chunk : job.window) {
            int i = FeatureWindow.index(job.cx, job.cz, chunk.x, chunk.z);
            if (provider.getLoadedChunk(chunk.x, chunk.z) != chunk) {
                unloaded = true;
            } else if (FeatureLane.holds(job.world.provider.getDimension(), chunk.x, chunk.z)) {
                held = true;
            } else if (((ChunkChanges) chunk).chunksteward$changes() != job.changes[i]) {
                if (chunk.x >= job.cx && chunk.x <= job.cx + 1 && chunk.z >= job.cz && chunk.z <= job.cz + 1) {
                    own = true;
                } else {
                    ring = true;
                }
            }
        }
        if (unloaded || held || own || ring) {
            dropPost(job, unloaded ? FeatureStats.DROP_UNLOADED : held ? FeatureStats.DROP_HELD
                    : own ? FeatureStats.DROP_OWN : FeatureStats.DROP_RING);
            return;
        }
        LightResult light = job.result;
        for (int dx = 0; dx < 2; dx++) {
            for (int dz = 0; dz < 2; dz++) {
                Chunk chunk = job.window[FeatureWindow.index(job.cx, job.cz, job.cx + dx, job.cz + dz)];
                int mask = LightStage.installFull(chunk, light, dz * 2 + dx, dx == 0 && dz == 0);
                PopulateScopes.lightInstalled(job.world, chunk);
                if (mask != 0) {
                    resend(job.world, chunk, mask);
                }
            }
        }
        int boundaryChecks = 0;
        if (job.world.provider.hasSkyLight()) {
            for (long packed : light.skyBoundary) {
                job.world.checkLightFor(EnumSkyBlock.SKY, BlockPos.fromLong(packed));
                boundaryChecks++;
            }
        }
        for (long packed : light.blockBoundary) {
            job.world.checkLightFor(EnumSkyBlock.BLOCK, BlockPos.fromLong(packed));
            boundaryChecks++;
        }
        FeatureStats.count(FeatureStats.POST_LIGHT_INSTALLED);
        if (job.attempts > 0) {
            FeatureStats.count(FeatureStats.RETRY_INSTALLED);
        }
        FeatureStats.countMany(FeatureStats.LIGHT_BOUNDARY, boundaryChecks);
        FeatureStats.lightLag(System.nanoTime() - job.requestedNanos);
    }

    /**
     * The server sends light only inside chunk data. A chunk a player already has gets its changed sections again by
     * marking 64 blocks of each changed section as changed, which makes {@code PlayerChunkMapEntry} send those sections'
     * data (a plain block-change packet carries no light). The mask is set by storage index, so sections below Y 0 are
     * resent too.
     */
    private static void resend(WorldServer world, Chunk chunk, int sectionMask) {
        PlayerChunkMapEntry entry = world.getPlayerChunkMap().getEntry(chunk.x, chunk.z);
        if (entry == null || !entry.isSentToPlayers()) {
            return;
        }
        // blockChanged registers the entry for its next update; the mask and count are then set directly, because a
        // block position maps to a section bit by Y, and the bits of the packet are storage array indexes (a Depths
        // world has sections below Y 0).
        entry.blockChanged(0, 0, 0);
        AccessorPlayerChunkMapEntry access = (AccessorPlayerChunkMapEntry) entry;
        access.chunksteward$changeMask(access.chunksteward$changeMask() | sectionMask);
        access.chunksteward$changes(64);
    }

    static List<String> describe() {
        List<String> lines = new ArrayList<String>();
        synchronized (LOCK) {
            lines.add("light audit: " + QUEUED.get() + " queued or running, " + QUEUE.size() + " waiting for a worker, "
                    + FINISHED.size() + " waiting to be applied");
        }
        lines.add("  fixed " + FeatureStats.total(FeatureStats.AUDIT_FIXED) + " windows (" + FeatureStats.total(FeatureStats.AUDIT_CHUNKS)
                + " chunks changed), already right " + FeatureStats.total(FeatureStats.AUDIT_CLEAN) + ", dropped because a chunk changed "
                + FeatureStats.total(FeatureStats.AUDIT_CHANGED) + ", failed " + FeatureStats.total(FeatureStats.AUDIT_FAILED));
        ChunkSteward.LOGGER.debug("light audit status requested");
        return lines;
    }
}
