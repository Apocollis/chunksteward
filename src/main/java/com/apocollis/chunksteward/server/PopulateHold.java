package com.apocollis.chunksteward.server;

import com.apocollis.chunksteward.config.ChunkStewardConfig;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Chunk Steward's own populate light hold (B3 of {@code light-as-a-final-stage}); it replaces the recorder Arcana Quest
 * Tweaks used to carry. While a server-thread populate runs, {@code Chunk.relightBlock} and {@code World.checkLight}
 * are recorded (the highest Y per column, and each checked position) instead of run, and the opening
 * {@code Chunk.checkLight} only marks the chunk terrain populated. The record is then queued ({@link PopulateHoldQueue})
 * and either replayed over later ticks or made obsolete by a worker light pass ({@link #dropPending}). A chunk with a
 * record is held: its {@code isLightPopulated} stays false, so vanilla does not send it, and {@code Chunk.checkLight}
 * is cancelled for it. Reading a height from a column with a record replays that column first.
 *
 * <p>Server thread only. The scope is thread-local, depth counted, and abandoned if a game tick passes (a populate that
 * threw never reached {@link #end}). Off unless {@code features.populateHold}.
 */
public final class PopulateHold {

    /** Mixed into {@code Chunk}: the pending record, and the flags the cancelled opening check has to set. */
    public interface Pending {
        Record chunksteward$pending();

        void chunksteward$setPending(Record record);

        void chunksteward$markTerrainPopulated();

        void chunksteward$relightBlockReplay(int x, int y, int z);
    }

    /** What one chunk still owes: dirty columns, light checks, and whether the opening full check is owed. */
    public static final class Record {
        final Chunk chunk;
        final Int2IntOpenHashMap columns = new Int2IntOpenHashMap();
        /** Which {@link #phase} recorded each dirty column last (counters only). */
        final Int2IntOpenHashMap phases = new Int2IntOpenHashMap();
        final LongArrayList checks = new LongArrayList();
        final LongOpenHashSet checkSet = new LongOpenHashSet();
        boolean needsCheck;
        boolean queued;
        boolean unloadRequested;
        long queuedTick;

        Record(Chunk chunk) {
            this.chunk = chunk;
            this.columns.defaultReturnValue(Integer.MIN_VALUE);
        }
    }

    private static final class Scope {
        final World world;
        final long worldTime;
        final ArrayDeque<Chunk> populating = new ArrayDeque<Chunk>();
        final Map<Chunk, Record> records = new IdentityHashMap<Chunk, Record>();

        Scope(World world) {
            this.world = world;
            this.worldTime = world.getTotalWorldTime();
        }
    }

    private static final ThreadLocal<Scope> SCOPE = new ThreadLocal<Scope>();
    /** Greater than zero while a replay runs on this thread, so its calls are not recorded again. */
    private static final ThreadLocal<int[]> REPLAY = new ThreadLocal<int[]>() {
        @Override
        protected int[] initialValue() {
            return new int[1];
        }
    };
    private static final int MAX_NESTED_HEIGHT_REPLAYS = 4;

    static final int TAKEN = 0;
    static final int IMMEDIATE = 1;
    static final int LIGHT_DROPPED = 2;
    static final int REPLAY_NEAR = 3;
    static final int REPLAY_OLD = 4;
    static final int REPLAY_DRAIN = 5;
    static final int REPLAY_FLUSH = 6;
    static final int FULL_CHECKS = 7;
    static final int REPLAY_NANOS = 8;
    static final int REPLAY_COLUMNS = 9;
    static final int REPLAY_CHECKS = 10;
    /** Columns taken off a record because the apply installed their final heights (the worker pass lights them). */
    static final int COLUMNS_CLEARED = 11;
    /** Height reads that had to replay a column's relight on the server thread, and what they cost. */
    static final int HEIGHT_REPLAYS = 12;
    static final int HEIGHT_REPLAY_NANOS = 13;
    /** Height-read replays by the phase that recorded the column: other, apply replay, inline stage, finish. */
    static final int HEIGHT_PHASE_OTHER = 14;
    static final int HEIGHT_PHASE_APPLY = 15;
    static final int HEIGHT_PHASE_INLINE = 16;
    static final int HEIGHT_PHASE_FINISH = 17;
    /** Records whose queue no longer held them, replayed when the chunk's light check found them. */
    static final int ORPHAN_REPLAYED = 18;
    private static final int STAT_COUNT = 19;

    /** Server thread only: what the apply is doing now (0 other, 1 replay, 2 inline stage, 3 finish), for the counters. */
    static int phase;
    private static final java.util.concurrent.atomic.AtomicLongArray STATS = new java.util.concurrent.atomic.AtomicLongArray(STAT_COUNT);

    static void count(int index) {
        STATS.incrementAndGet(index);
    }

    /** Status fragment for the interval that ends now, and a reset. */
    public static String reportAndReset() {
        long[] n = new long[STAT_COUNT];
        for (int i = 0; i < n.length; i++) {
            n[i] = STATS.getAndSet(i, 0L);
        }
        long replayed = n[REPLAY_NEAR] + n[REPLAY_OLD] + n[REPLAY_DRAIN] + n[REPLAY_FLUSH] + n[IMMEDIATE];
        return "populate hold: taken " + n[TAKEN] + ", replayed at once " + n[IMMEDIATE] + ", dropped by a light pass "
                + n[LIGHT_DROPPED] + ", replayed from the queue " + (replayed - n[IMMEDIATE]) + " (near " + n[REPLAY_NEAR]
                + ", old " + n[REPLAY_OLD] + ", drain " + n[REPLAY_DRAIN] + ", unload " + n[REPLAY_FLUSH] + "), full checks "
                + n[FULL_CHECKS] + ", columns " + n[REPLAY_COLUMNS] + ", checks " + n[REPLAY_CHECKS] + ", replay "
                + n[REPLAY_NANOS] / 1_000_000L + " ms, columns cleared at apply " + n[COLUMNS_CLEARED] + ", height-read replays "
                + n[HEIGHT_REPLAYS] + " (" + n[HEIGHT_REPLAY_NANOS] / 1_000_000L + " ms; recorded in other " + n[HEIGHT_PHASE_OTHER]
                + ", apply " + n[HEIGHT_PHASE_APPLY] + ", inline stage " + n[HEIGHT_PHASE_INLINE] + ", finish "
                + n[HEIGHT_PHASE_FINISH] + "), queued " + PopulateHoldQueue.pending() + ", orphans replayed " + n[ORPHAN_REPLAYED];
    }

    private PopulateHold() {
    }

    public static boolean enabled() {
        return ChunkStewardConfig.features.populateHold;
    }

    /** A populate on this thread has records open: not a moment to replay or apply anything. */
    static boolean scopeOpen() {
        return SCOPE.get() != null;
    }

    private static boolean serverThread(World world) {
        return world instanceof WorldServer && ((WorldServer) world).isCallingFromMinecraftThread();
    }

    // --- scope -----------------------------------------------------------------------------------------------

    /** Head of RTG-Plus {@code LatePopulatingChunk.doPopulate} and of vanilla's opening {@code checkLight} in populate. */
    public static void begin(World world, Chunk chunk) {
        if (world == null || chunk == null || world.isRemote || !enabled()) {
            return;
        }
        // A populate of an already populated chunk only generates structures; no light work to take out.
        if (chunk.isTerrainPopulated() || !serverThread(world)) {
            return;
        }
        open(world, chunk);
    }

    /** Staged populate: the rest of a chunk's populate runs at apply, with the chunk already marked terrain populated. */
    public static void beginResume(World world, Chunk chunk) {
        if (world == null || chunk == null || world.isRemote || !enabled() || !serverThread(world)) {
            return;
        }
        open(world, chunk);
    }

    private static void open(World world, Chunk chunk) {
        Scope s = SCOPE.get();
        if (s != null) {
            if (s.world == world && s.worldTime == world.getTotalWorldTime()) {
                s.populating.push(chunk);
                return;
            }
            SCOPE.remove();
            finish(s);
        }
        s = new Scope(world);
        s.populating.push(chunk);
        SCOPE.set(s);
    }

    /** Return of the populate: the last open chunk hands every record to the queue. */
    public static void end(Chunk chunk) {
        Scope s = SCOPE.get();
        if (s == null || s.populating.isEmpty() || s.populating.peek() != chunk) {
            return;
        }
        s.populating.pop();
        if (!s.populating.isEmpty()) {
            return;
        }
        SCOPE.remove();
        finish(s);
    }

    private static void finish(Scope s) {
        for (Record record : new ArrayList<Record>(s.records.values())) {
            PopulateHoldQueue.take(s.world, record);
        }
    }

    /**
     * A worker computed and installed this chunk's light and heights: whatever it owes is obsolete. Clears the record,
     * so the replay has nothing to do, and forgets it.
     */
    public static void dropPending(Chunk chunk) {
        Pending pending = (Pending) chunk;
        Record record = pending.chunksteward$pending();
        if (record == null) {
            return;
        }
        boolean release = record.unloadRequested;
        record.unloadRequested = false;
        count(LIGHT_DROPPED);
        record.columns.clear();
        record.checks.clear();
        record.checkSet.clear();
        record.needsCheck = false;
        Scope s = SCOPE.get();
        if (s != null) {
            s.records.remove(chunk);
        }
        pending.chunksteward$setPending(null);
        PopulateHoldQueue.forget(record);
        if (release && chunk.getWorld() instanceof WorldServer) {
            ChunkHolds.releaseNow(chunk.getWorld().provider.getDimension(), chunk.x, chunk.z);
        }
    }

    /**
     * Holds an unloading chunk while its populate light record is still pending so {@link LightQueue} can finish on
     * a worker instead of replaying vanilla light on the server thread. Remembers to release it when cleared.
     */
    public static boolean holdUnload(WorldServer world, Chunk chunk) {
        if (world == null || chunk == null || world.isRemote || !enabled()) {
            return false;
        }
        Record record = ((Pending) chunk).chunksteward$pending();
        if (record == null || !world.provider.canDropChunk(chunk.x, chunk.z)) {
            return false;
        }
        record.unloadRequested = true;
        return true;
    }

    static void clearUnloadRequested(Record record) {
        if (record != null) {
            record.unloadRequested = false;
        }
    }

    private static boolean stale(Scope s) {
        return s.worldTime != s.world.getTotalWorldTime();
    }

    private static Record recordFor(Scope s, Chunk chunk) {
        Pending pending = (Pending) chunk;
        Record record = pending.chunksteward$pending();
        if (record == null) {
            record = new Record(chunk);
            pending.chunksteward$setPending(record);
            s.records.put(chunk, record);
        }
        return record;
    }

    // --- recording hooks --------------------------------------------------------------------------------------

    /** Chunk hook. True when the relight was recorded and the real call must be skipped. */
    public static boolean onRelight(Chunk chunk, int x, int y, int z) {
        Scope s = SCOPE.get();
        if (s == null || REPLAY.get()[0] > 0 || stale(s) || chunk.getWorld() != s.world) {
            return false;
        }
        Record record = recordFor(s, chunk);
        record.columns.merge(x | (z << 4), y, Math::max);
        record.phases.put(x | (z << 4), phase);
        return true;
    }

    /** World hook. True when the check was recorded and the real call must be skipped. */
    public static boolean onCheck(World world, BlockPos pos) {
        Scope s = SCOPE.get();
        if (s == null || REPLAY.get()[0] > 0 || s.world != world || stale(s)) {
            return false;
        }
        Chunk chunk = world.getChunkProvider().getLoadedChunk(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) {
            return false;
        }
        Record record = recordFor(s, chunk);
        if (record.checkSet.add(pos.toLong())) {
            record.checks.add(pos.toLong());
        }
        return true;
    }

    /**
     * Head of {@code Chunk.checkLight()}. True when the call must be skipped: a held chunk must not walk 256 columns on
     * a stale height map and set light-populated early, and the populate's own opening check only marks the chunk
     * terrain populated (the real check is replayed from the queue).
     */
    public static boolean onCheckLight(Chunk chunk) {
        Pending pending = (Pending) chunk;
        Record held = pending.chunksteward$pending();
        if (orphaned(held)) {
            // Queued once, but the queue no longer has it (reset, lost map): replay now so the chunk gets its light.
            count(ORPHAN_REPLAYED);
            replay(held);
            return false;
        }
        if (held != null) {
            // A neighbour's populate touched this chunk first, so it already owes a record. Its own populate's opening
            // check still has to mark it terrain populated and owe the real check, or the replay never sets the flags:
            // the chunk stays unpopulated, is never sent, and is populated again every time it is asked.
            Scope own = SCOPE.get();
            if (own != null && REPLAY.get()[0] == 0 && !stale(own) && own.populating.peek() == chunk
                    && !chunk.isTerrainPopulated()) {
                held.needsCheck = true;
                pending.chunksteward$markTerrainPopulated();
            }
            return true;
        }
        Scope s = SCOPE.get();
        if (s == null || REPLAY.get()[0] > 0 || stale(s)) {
            return false;
        }
        if (s.populating.peek() != chunk || chunk.isTerrainPopulated()) {
            return false;
        }
        recordFor(s, chunk).needsCheck = true;
        pending.chunksteward$markTerrainPopulated();
        return true;
    }

    /** Height getters: replay the one column when it has a pending record, so the read sees the final height. */
    public static void onHeightRead(Chunk chunk, int x, int z) {
        Pending pending = (Pending) chunk;
        Record record = pending.chunksteward$pending();
        if (record == null) {
            return;
        }
        int key = (x & 15) | ((z & 15) << 4);
        int y = record.columns.remove(key);
        int recordedIn = record.phases.remove(key);
        if (y == Integer.MIN_VALUE) {
            return;
        }
        int[] depth = REPLAY.get();
        if (depth[0] > MAX_NESTED_HEIGHT_REPLAYS) {
            record.columns.put(key, y);
            return;
        }
        depth[0]++;
        long began = System.nanoTime();
        try {
            pending.chunksteward$relightBlockReplay(x & 15, y, z & 15);
        } finally {
            depth[0]--;
            STATS.incrementAndGet(HEIGHT_REPLAYS);
            STATS.incrementAndGet(HEIGHT_PHASE_OTHER + Math.max(0, Math.min(3, recordedIn)));
            STATS.addAndGet(HEIGHT_REPLAY_NANOS, System.nanoTime() - began);
        }
    }

    /**
     * The apply installed the final height of this column (separateLight), so the recorded per-column relight is not
     * needed to settle the height map; the light comes from the worker pass, or from the one full check the record owes
     * if that pass never installs. Removes the column and, for a chunk that is already terrain populated, owes that full
     * check. (A chunk that is not populated yet owes it from its own populate's opening check; marking it here would
     * populate it early.)
     */
    static void heightInstalled(Chunk chunk, int x, int z) {
        Record record = ((Pending) chunk).chunksteward$pending();
        if (record == null) {
            return;
        }
        record.phases.remove((x & 15) | ((z & 15) << 4));
        if (record.columns.remove((x & 15) | ((z & 15) << 4)) != Integer.MIN_VALUE) {
            count(COLUMNS_CLEARED);
            if (chunk.isTerrainPopulated()) {
                record.needsCheck = true;
            }
        }
    }

    // --- replay ----------------------------------------------------------------------------------------------

    /** Runs everything a record still owes, in the order the vanilla calls would have run. Server thread. */
    static void replay(Record record) {
        Chunk chunk = record.chunk;
        Pending pending = (Pending) chunk;
        if (pending.chunksteward$pending() == record) {
            pending.chunksteward$setPending(null);
        }
        boolean release = record.unloadRequested;
        record.unloadRequested = false;
        record.queued = false;
        World world = chunk.getWorld();
        int[] depth = REPLAY.get();
        long began = System.nanoTime();
        STATS.addAndGet(REPLAY_COLUMNS, record.columns.size());
        STATS.addAndGet(REPLAY_CHECKS, record.checks.size());
        if (record.needsCheck) {
            count(FULL_CHECKS);
        }
        depth[0]++;
        try {
            for (Int2IntOpenHashMap.Entry col : record.columns.int2IntEntrySet()) {
                int key = col.getIntKey();
                pending.chunksteward$relightBlockReplay(key & 15, col.getIntValue(), key >> 4);
            }
            record.columns.clear();
            for (int i = 0; i < record.checks.size(); i++) {
                world.checkLight(BlockPos.fromLong(record.checks.getLong(i)));
            }
            record.checks.clear();
            record.checkSet.clear();
            if (record.needsCheck) {
                record.needsCheck = false;
                chunk.checkLight();
            }
        } finally {
            depth[0]--;
            STATS.addAndGet(REPLAY_NANOS, System.nanoTime() - began);
            if (release && world instanceof WorldServer) {
                ChunkHolds.releaseNow(world.provider.getDimension(), chunk.x, chunk.z);
            }
        }
    }

    // --- queries ----------------------------------------------------------------------------------------------

    /** A record that was handed to the queue ({@code queued}) which the queue no longer holds. Server thread only. */
    static boolean orphaned(Record record) {
        return record != null && record.queued && !PopulateHoldQueue.owns(record);
    }

    /** True when this chunk holds a record that has not been replayed. */
    public static boolean isPending(Chunk chunk) {
        return chunk != null && ((Pending) chunk).chunksteward$pending() != null;
    }

    /** True when the chunk or any of its eight neighbours is waiting for its light (loaded chunks only). */
    public static boolean pendingNear(World world, int cx, int cz) {
        if (world == null || world.isRemote) {
            return false;
        }
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (isPending(StageGate.peek((net.minecraft.world.gen.ChunkProviderServer) ((WorldServer) world).getChunkProvider(),
                        cx + dx, cz + dz))) {
                    return true;
                }
            }
        }
        return false;
    }
}
