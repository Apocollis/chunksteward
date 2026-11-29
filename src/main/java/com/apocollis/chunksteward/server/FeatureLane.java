package com.apocollis.chunksteward.server;

import com.apocollis.chunksteward.ChunkSteward;
import com.apocollis.chunksteward.config.ChunkStewardConfig;
import net.minecraft.block.BlockFalling;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.WorldServer;
import net.minecraft.world.biome.BiomeProvider;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.gen.ChunkProviderServer;
import net.minecraft.world.gen.IChunkGenerator;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Staged populate. A chunk's populate reaches a stage (RTG's decorations), and instead of running it the populate hands
 * it here as a {@link FeatureJob}. A terrain worker runs the job when no terrain job is waiting, one job at a time,
 * against {@link FeatureScope}: nothing in the loaded chunks changes while it runs. The server thread then, at tick
 * end and in the order the jobs were created, applies what the job recorded through the real {@code World.setBlockState}
 * and runs the rest of that chunk's populate. A job that aborts (a read or write outside its window, a tile entity, an
 * entity, a scheduled tick) is run inline on the server thread instead, with the same result as an unstaged populate.
 *
 * <p>Until a job is applied its chunk is held: not populated for the client, not unloaded, saved as not populated,
 * and no populate whose window overlaps its window starts ({@link #conflicts}). That keeps the order of an unstaged
 * populate, where each chunk's populate finishes before the next one starts.
 *
 * <p>Off by default ({@code features.enabled}). All state changes happen under {@link #LOCK}; the server thread alone
 * applies jobs.
 */
public final class FeatureLane {
    private static final Object LOCK = new Object();
    private static final ArrayDeque<FeatureJob> QUEUE = new ArrayDeque<FeatureJob>();
    /** Mutual exclusion for the decoration objects, which are shared and keep per-call state. */
    private static final ReentrantLock DECO = new ReentrantLock();
    private static final ApplyDeferral.LockProbe DECO_PROBE = new ApplyDeferral.LockProbe() {
        @Override
        public boolean tryLock() {
            return DECO.tryLock();
        }
    };
    private static FeatureJob running;
    private static long nextSeq;
    private static volatile int held;

    private FeatureLane() {
    }

    // ---- server thread: submit and decide ---------------------------------------------------------------------

    /** True when staged populate is switched on and the pipeline can run it for this world. */
    public static boolean available(WorldServer world) {
        return ChunkStewardConfig.features.enabled && TerrainPipeline.featuresAvailable(world);
    }

    /**
     * Server thread. Hands the stages to a worker and returns the job, or returns null when the caller must run them
     * inline now: staged populate is off or unavailable, the queue is full, a chunk of the read window is not loaded,
     * or this chunk already has a job.
     */
    public static FeatureJob submit(WorldServer world, int x, int z, List<FeatureStage> stages, Runnable finish) {
        if (!available(world) || Thread.currentThread() != TickMonitor.serverThread) {
            return null;
        }
        if (PipelineMarker.worker() || PipelineMarker.verify()) {
            return null;
        }
        ChunkProviderServer provider = world.getChunkProvider();
        Chunk[] window = new Chunk[FeatureWindow.readCount()];
        for (int dx = FeatureWindow.READ_LOW; dx <= FeatureWindow.READ_HIGH; dx++) {
            for (int dz = FeatureWindow.READ_LOW; dz <= FeatureWindow.READ_HIGH; dz++) {
                Chunk chunk = provider.getLoadedChunk(x + dx, z + dz);
                if (chunk == null) {
                    FeatureStats.count(FeatureStats.DECLINED_UNLOADED);
                    return null;
                }
                window[FeatureWindow.index(x, z, x + dx, z + dz)] = chunk;
            }
        }
        settleHeights(window);
        FeatureJob job;
        synchronized (LOCK) {
            if (QUEUE.size() >= ChunkStewardConfig.features.maxQueued) {
                FeatureStats.count(FeatureStats.DECLINED_QUEUE);
                return null;
            }
            int dimension = world.provider.getDimension();
            for (FeatureJob other : QUEUE) {
                if (other.holds(dimension, x, z)) {
                    FeatureStats.count(FeatureStats.DECLINED_BUSY);
                    return null;
                }
            }
            job = new FeatureJob(world, x, z, nextSeq++, window, stages, finish);
            QUEUE.addLast(job);
            held = QUEUE.size();
        }
        FeatureStats.count(FeatureStats.SUBMITTED);
        PipelineTrace.event("feature_submit", job.dimension, x, z, "queued " + held);
        TerrainPipeline.wakeWorkers();
        return job;
    }

    /**
     * Reads every column height of the window once, on the server thread. A mod that defers light work (Arcana Quest
     * Tweaks) replays a column's pending work when its height is read, so after this the height maps the worker reads
     * are final and the worker never triggers a replay.
     */
    private static void settleHeights(Chunk[] window) {
        for (Chunk chunk : window) {
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    chunk.getHeightValue(x, z);
                }
            }
        }
    }

    /** True when staged populate is on and the feature queue has room, so another populate will most likely go to a worker. */
    static boolean accepting() {
        return FeatureWindow.accepting(ChunkStewardConfig.features.enabled, held, ChunkStewardConfig.features.maxQueued);
    }

    public static ReentrantLock decoLock() {
        return DECO;
    }

    /** A populate of chunk (x, z) must wait: its window overlaps a chunk whose staged work is not applied yet. */
    public static boolean conflicts(int dimension, int x, int z) {
        if (held == 0) {
            return false;
        }
        synchronized (LOCK) {
            for (FeatureJob job : QUEUE) {
                if (job.dimension == dimension && FeatureWindow.conflict(job.x, job.z, x, z)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The chunk's staged work is not applied yet: it must not be sent, unloaded or saved as populated. */
    public static boolean holds(int dimension, int x, int z) {
        if (held == 0) {
            return false;
        }
        synchronized (LOCK) {
            for (FeatureJob job : QUEUE) {
                if (job.holds(dimension, x, z)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** True when any queued staged job's 2x2 write window overlaps chunk (x, z) or one of its eight neighbours. */
    public static boolean holdsNear(int dimension, int x, int z) {
        if (held == 0) {
            return false;
        }
        synchronized (LOCK) {
            for (FeatureJob job : QUEUE) {
                if (job.dimension == dimension && FeatureWindow.inRead(job.x, job.z, x, z)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** A populate of a chunk object that already populated was blocked ({@code RtgFeatures.repeatedPopulate}). */
    public static void countRepeat() {
        FeatureStats.count(FeatureStats.REPEAT_BLOCKED);
    }

    /** The first mod frame of a stack, for log lines. */
    public static String callerOf(StackTraceElement[] stack) {
        String culprit = FeatureStats.culpritOf(stack);
        return culprit != null ? culprit : "(no mod frame)";
    }

    public static int queued() {
        return held;
    }

    // ---- worker ----------------------------------------------------------------------------------------------

    /** True when a worker has a job to take. Lets the worker loop sleep shorter. */
    static boolean hasQueued() {
        if (held == 0) {
            return false;
        }
        synchronized (LOCK) {
            if (running != null) {
                return false;
            }
            for (FeatureJob job : QUEUE) {
                if (job.state.get() == FeatureJob.QUEUED) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Worker thread, when no terrain job is waiting: the first queued job, or null. One job runs at a time. */
    static FeatureJob takeForWorker() {
        if (held == 0) {
            return null;
        }
        synchronized (LOCK) {
            if (running != null) {
                return null;
            }
            for (FeatureJob job : QUEUE) {
                if (job.state.compareAndSet(FeatureJob.QUEUED, FeatureJob.RUNNING)) {
                    running = job;
                    return job;
                }
            }
        }
        return null;
    }

    /** Worker thread: runs the job's stages against a scope, then publishes the outcome. */
    static void execute(FeatureJob job, int slot) {
        IChunkGenerator generator = TerrainPipeline.workerGenerator(slot, job.dimension);
        BiomeProvider biome = TerrainPipeline.workerBiome(slot, job.dimension);
        String failure = null;
        FeatureScope scope = null;
        if (generator == null || biome == null) {
            failure = "no worker generator for dimension " + job.dimension;
        } else {
            scope = new FeatureScope(job.world, job.x, job.z, job.window);
            scope.perWorldStorage = job.perWorldStorage;
            job.scope = scope;
            PipelineMarker.set(true, false);
            PipelineMarker.biome(biome, job.dimension);
            boolean decoLock = needsDecorationLock(job);
            if (decoLock) {
                DECO.lock();
            }
            long started = System.nanoTime();
            try {
                scope.begin();
                int finished = 0;
                for (FeatureStage stage : job.stages) {
                    stage.run(generator);
                    if (scope.abortReason() != null) {
                        break;
                    }
                    // A later stage that aborts leaves these stages' writes valid: the server applies them and runs
                    // only the stages after them inline.
                    job.doneWrites = scope.journal.size();
                    job.doneChecks = scope.journal.checkCount();
                    job.doneStages = ++finished;
                }
                failure = scope.abortReason();
            } catch (FeatureAbort abort) {
                failure = abort.getMessage();
            } catch (Throwable error) {
                failure = scope.abortReason() != null ? scope.abortReason() : "error: " + error;
                if (scope.abortReason() == null) {
                    job.culprit = FeatureStats.culpritOf(error.getStackTrace());
                }
            } finally {
                job.workNanos = System.nanoTime() - started;
                scope.end();
                if (decoLock) {
                    DECO.unlock();
                }
                PipelineMarker.clear();
            }
            if (failure != null && scope.culprit() != null) {
                job.culprit = scope.culprit();
            }
        }
        job.failure = failure;
        if (failure == null) {
            FeatureStats.count(FeatureStats.WORKER_OK);
        }
        job.state.compareAndSet(FeatureJob.RUNNING, failure == null ? FeatureJob.DONE : FeatureJob.FAILED);
        synchronized (LOCK) {
            if (running == job) {
                running = null;
            }
        }
    }

    private static boolean needsDecorationLock(FeatureJob job) {
        for (FeatureStage stage : job.stages) {
            if (stage.needsDecorationLock()) {
                return true;
            }
        }
        return false;
    }

    // ---- server thread: apply ----------------------------------------------------------------------------------

    /** Tick start: give up on jobs that cannot finish (no workers, or waiting too long). */
    static void onTickStart() {
        if (held == 0) {
            return;
        }
        long limit = ChunkStewardConfig.features.maxWaitSeconds * 1_000_000_000L;
        long now = System.nanoTime();
        synchronized (LOCK) {
            for (FeatureJob job : QUEUE) {
                int state = job.state.get();
                if (state != FeatureJob.QUEUED && state != FeatureJob.RUNNING) {
                    continue;
                }
                if (!TerrainPipeline.featuresAvailable(job.world) || now - job.createdNanos > limit) {
                    abandon(job);
                }
            }
        }
    }

    /** Counts the ticks {@link #onTickEnd} ran, so a job passed over twice in one tick is deferred once. */
    private static long applyTick;

    /**
     * Tick end: apply finished jobs, oldest first, within {@code features.promoteMs} (at least one). A job that cannot
     * go yet (a worker still runs it, or a worker holds the decoration lock its inline stages need) does not hold back
     * a later job whose window does not overlap it; see {@link ApplyDeferral}.
     */
    static void onTickEnd() {
        if (held == 0) {
            return;
        }
        applyTick++;
        long deadline = System.nanoTime() + ChunkStewardConfig.features.promoteMs * 1_000_000L;
        boolean first = true;
        while (true) {
            FeatureJob job;
            boolean lockHeld;
            synchronized (LOCK) {
                if (QUEUE.isEmpty() || !first && System.nanoTime() > deadline) {
                    return;
                }
                int n = QUEUE.size();
                FeatureJob[] jobs = QUEUE.toArray(new FeatureJob[n]);
                int[] dimension = new int[n];
                int[] x = new int[n];
                int[] z = new int[n];
                int[] deferrals = new int[n];
                boolean[] finished = new boolean[n];
                boolean[] needsLock = new boolean[n];
                for (int i = 0; i < n; i++) {
                    FeatureJob candidate = jobs[i];
                    dimension[i] = candidate.dimension;
                    x[i] = candidate.x;
                    z[i] = candidate.z;
                    deferrals[i] = candidate.deferrals;
                    finished[i] = isFinished(candidate);
                    needsLock[i] = finished[i] && needsInlineLock(candidate);
                }
                boolean[] deferred = new boolean[n];
                boolean[] locked = new boolean[1];
                // A job whose inline stages need the decoration lock must not park the server thread behind a worker:
                // it stays in place (nothing applied yet), up to ApplyDeferral.MAX_DEFERRALS ticks.
                int chosen = ApplyDeferral.pick(n, dimension, x, z, finished, needsLock, deferrals,
                        ApplyDeferral.MAX_DEFERRALS, DECO_PROBE, deferred, locked);
                for (int i = 0; i < n; i++) {
                    if (deferred[i] && jobs[i].deferTick != applyTick) {
                        jobs[i].deferTick = applyTick;
                        jobs[i].deferrals++;
                        FeatureStats.count(FeatureStats.DEFERRED);
                    }
                }
                if (chosen < 0) {
                    return;
                }
                job = jobs[chosen];
                lockHeld = locked[0];
                if (chosen > 0) {
                    FeatureStats.count(FeatureStats.AHEAD);
                }
                QUEUE.remove(job);
                held = QUEUE.size();
            }
            first = false;
            apply(job, lockHeld);
        }
    }

    /** Server thread: finish every job now, inline where a worker has not produced a result. Server stop, dimension unload. */
    public static void drainAll() {
        drain(Integer.MIN_VALUE, true);
    }

    /** As {@link #drainAll()} for one dimension. */
    public static void drain(int dimension) {
        drain(dimension, false);
    }

    private static void drain(int dimension, boolean everything) {
        while (true) {
            FeatureJob job;
            synchronized (LOCK) {
                job = null;
                for (Iterator<FeatureJob> it = QUEUE.iterator(); it.hasNext(); ) {
                    FeatureJob candidate = it.next();
                    if (everything || candidate.dimension == dimension) {
                        job = candidate;
                        break;
                    }
                }
                if (job == null) {
                    return;
                }
                if (!isFinished(job)) {
                    abandon(job);
                }
                QUEUE.remove(job);
                held = QUEUE.size();
            }
            apply(job);
        }
    }

    private static boolean isFinished(FeatureJob job) {
        int state = job.state.get();
        return state == FeatureJob.DONE || state == FeatureJob.FAILED || state == FeatureJob.ABANDONED;
    }

    private static void abandon(FeatureJob job) {
        while (true) {
            int state = job.state.get();
            if (state != FeatureJob.QUEUED && state != FeatureJob.RUNNING) {
                return;
            }
            if (job.state.compareAndSet(state, FeatureJob.ABANDONED)) {
                return;
            }
        }
    }

    /** Applies one finished job: the recorded writes (or the stages inline), then the rest of the chunk's populate. */
    private static void apply(FeatureJob job) {
        apply(job, false);
    }

    /** {@code lockHeld}: the server thread already holds {@link #DECO} for this job's inline stages (see onTickEnd). */
    private static void apply(FeatureJob job, boolean lockHeld) {
        long applyStarted = System.nanoTime();
        try {
            applyJob(job, lockHeld);
        } finally {
            FeatureStats.applyTime(System.nanoTime() - applyStarted);
        }
    }

    /** How many leading stages the worker completed: all of them for a done job, none for an abandoned one. */
    private static int stagesDone(FeatureJob job) {
        int state = job.state.get();
        // A job the worker finished (failed) keeps the stages that completed; an abandoned job may still be running.
        return state == FeatureJob.DONE ? job.stages.size()
                : (state == FeatureJob.FAILED && job.scope != null ? job.doneStages : 0);
    }

    /** True when applying this job runs stages inline that use the shared decoration objects. */
    private static boolean needsInlineLock(FeatureJob job) {
        return stagesDone(job) < job.stages.size() && needsDecorationLock(job);
    }

    private static void applyJob(FeatureJob job, boolean lockHeld) {
        Chunk center = job.center();
        int state = job.state.get();
        boolean fallBack = state != FeatureJob.DONE;
        int from = stagesDone(job);
        if (job.deferrals > 0) {
            FeatureStats.deferredFor(job.deferrals);
        }
        boolean holding = lockHeld;
        FeatureStats.waited(System.nanoTime() - job.createdNanos);
        PipelineTrace.event("feature_apply", job.dimension, job.x, job.z, "waited "
                + (System.nanoTime() - job.createdNanos) / 1_000_000L + "ms worker " + job.workNanos / 1_000_000L + "ms "
                + (state == FeatureJob.DONE ? "ok" : "inline " + (job.failure == null ? "gave up" : job.failure.replace(',', ';'))));
        if (job.workNanos > 0L) {
            FeatureStats.work(job.workNanos);
        }
        if (fallBack) {
            noteAbort(job);
        }
        for (int i = 0; i < from; i++) {
            if (job.stages.get(i) instanceof GeneratorStage) {
                FeatureStats.count(FeatureStats.GEN_STAGED);
            }
        }
        boolean previousFalling = BlockFalling.fallInstantly;
        BlockFalling.fallInstantly = true;
        // Before PopulateScopes and the replay: the replay's own setBlockState calls bump the change counters.
        int stale = from > 0 ? job.staleChunks() : 0;
        long[] seg = new long[FeatureStats.APPLY_SEGMENTS];
        long mark = System.nanoTime();
        PopulateScopes.begin(job.world, center);
        seg[0] = System.nanoTime() - mark;
        try {
            if (from > 0) {
                mark = System.nanoTime();
                PopulateHold.phase = 1;
                replay(job, state == FeatureJob.DONE ? Integer.MAX_VALUE : job.doneWrites,
                        state == FeatureJob.DONE ? Integer.MAX_VALUE : job.doneChecks);
                seg[1] = System.nanoTime() - mark;
                FeatureStats.windowStale(stale);
                if (ChunkStewardConfig.features.separateLight && state == FeatureJob.DONE && job.scope != null) {
                    installHeights(job);
                }
                if (job.scope != null) {
                    FeatureStats.journalWrites(job.scope.journal.size(), job.scope.journal.distinctWrites());
                }
            }
            if (from < job.stages.size()) {
                boolean decoLock = needsDecorationLock(job);
                if (decoLock && !holding) {
                    mark = System.nanoTime();
                    DECO.lock();
                    holding = true;
                    seg[3] = System.nanoTime() - mark;
                }
                mark = System.nanoTime();
                try {
                    for (int i = from; i < job.stages.size(); i++) {
                        PopulateHold.phase = 2;
                        job.stages.get(i).runInline();
                    }
                } finally {
                    seg[4] = System.nanoTime() - mark;
                    if (holding) {
                        DECO.unlock();
                        holding = false;
                    }
                }
            }
            mark = System.nanoTime();
            PopulateHold.phase = 3;
            job.finish.run();
            seg[5] = System.nanoTime() - mark;
            FeatureStats.count(FeatureStats.APPLIED);
        } catch (Throwable error) {
            ChunkSteward.LOGGER.error("staged populate failed at chunk {},{} in dimension {}",
                    job.x, job.z, job.dimension, error);
        } finally {
            if (holding) {
                // The job failed before its inline stages ran: release the lock tryLock took in onTickEnd.
                DECO.unlock();
            }
            mark = System.nanoTime();
            PopulateHold.phase = 0;
            PopulateScopes.end(job.world, center);
            seg[0] += System.nanoTime() - mark;
            BlockFalling.fallInstantly = previousFalling;
            FeatureStats.applyBreakdown(seg);
            if (PipelineTrace.enabled()) {
                PipelineTrace.event("feature_apply_done", job.dimension, job.x, job.z, "scope " + seg[0] / 1000L
                        + "us replay " + seg[1] / 1000L + "us light " + seg[2] / 1000L + "us decoWait " + seg[3] / 1000L
                        + "us inline " + seg[4] / 1000L + "us finish " + seg[5] / 1000L + "us stale " + stale);
            }
        }
        requestPostLight(job);
    }

    /**
     * Queues the chunk's 2x2 write window for a separate worker light pass (default), or an immediate post-populate
     * worker light job when {@code features.separateLight} is off and {@code features.postPopulateLight} is enabled.
     */
    private static void requestPostLight(FeatureJob job) {
        if (ChunkStewardConfig.features.separateLight) {
            LightQueue.request(job.world, job.x, job.z);
            return;
        }
        if (!ChunkStewardConfig.features.postPopulateLight) {
            return;
        }
        try {
            LightAudit.submitPost(job.world, job.x, job.z);
        } catch (Throwable error) {
            ChunkSteward.LOGGER.warn("post-populate light not queued at chunk {},{}", job.x, job.z, error);
        }
    }

    /**
     * Separate light pass: the job has no light stage, so the final heights of the columns it wrote are installed with the
     * replay (neighbouring populates read heights). The light comes later from {@link LightQueue}.
     */
    private static void installHeights(FeatureJob job) {
        final java.util.List<int[]> columns = new java.util.ArrayList<int[]>();
        job.scope.forEachHeight(new FeatureScope.HeightConsumer() {
            @Override
            public void accept(int x, int z, int height) {
                columns.add(new int[] {x, z, height});
            }
        });
        LightResult heights = new LightResult(job.x, job.z, 0, 0);
        heights.heightX = new int[columns.size()];
        heights.heightZ = new int[columns.size()];
        heights.heightY = new int[columns.size()];
        for (int c = 0; c < columns.size(); c++) {
            heights.heightX[c] = columns.get(c)[0];
            heights.heightZ[c] = columns.get(c)[1];
            heights.heightY[c] = columns.get(c)[2];
        }
        for (int dx = 0; dx < 2; dx++) {
            for (int dz = 0; dz < 2; dz++) {
                LightStage.installHeights(job.window[FeatureWindow.index(job.x, job.z, job.x + dx, job.z + dz)], heights, dz * 2 + dx);
            }
        }
        // The heights are final: the hold's per-column relight for them would only run again when something reads the height.
        if (PopulateHold.enabled()) {
            for (int[] column : columns) {
                int cx = column[0] >> 4;
                int cz = column[1] >> 4;
                if (cx >= job.x && cx <= job.x + 1 && cz >= job.z && cz <= job.z + 1) {
                    PopulateHold.heightInstalled(job.window[FeatureWindow.index(job.x, job.z, cx, cz)], column[0], column[1]);
                }
            }
        }
    }

    /** Replays the first {@code writes} writes and {@code checks} light checks the worker recorded. */
    private static void replay(FeatureJob job, int writes, int checks) {
        FeatureJournal<net.minecraft.block.state.IBlockState> journal = job.scope.journal;
        WorldServer world = job.world;
        int count = 0;
        for (FeatureJournal.Write<net.minecraft.block.state.IBlockState> write : journal.writes()) {
            if (count++ >= writes) {
                break;
            }
            if (write.fluid != null) {
                FluidReplay.replay(world, BlockPos.fromLong(write.pos), write.state, write.fluid, write.fluidCheck, write.flags);
            } else {
                world.setBlockState(BlockPos.fromLong(write.pos), write.state, write.flags);
            }
        }
        for (long pos : journal.checks(checks)) {
            world.checkLight(BlockPos.fromLong(pos));
        }
    }

    /** Counts why the job fell back, strikes the generator behind it, and logs each distinct reason once. */
    private static void noteAbort(FeatureJob job) {
        String reason = job.failure != null ? job.failure
                : (job.state.get() == FeatureJob.ABANDONED ? "gave up waiting" : "no result");
        int category = job.failure == null ? FeatureStats.INLINE_TIMEOUT : FeatureStats.categoryOf(job.failure);
        FeatureStats.count(category);
        FeatureStats.culprit(job.culprit);
        FeatureStats.reason(reason, job.culprit);
        FeatureScope scope = job.scope;
        if (scope != null && category != FeatureStats.INLINE_ERROR && scope.culpritGenerator() != null) {
            GeneratorPolicy.strike(scope.culpritGenerator(), reason);
        }
        if (ChunkStewardConfig.features.logAborts && scope != null && scope.abortStack() != null
                && FeatureStats.firstSeen("stack/" + FeatureStats.reasonKey(reason) + "/" + job.culprit)) {
            ChunkSteward.LOGGER.info("staged populate abort path: {} (caused by {}){}", FeatureStats.reasonKey(reason),
                    job.culprit, scope.abortStack());
        }
        if (ChunkStewardConfig.features.logAborts && FeatureStats.firstSeen(category + "/" + job.culprit)) {
            ChunkSteward.LOGGER.info("staged populate at chunk {},{} ran inline: {}{}", job.x, job.z, reason,
                    job.culprit != null ? " (caused by " + job.culprit + ")" : "");
        }
    }

    static String summary() {
        if (!ChunkStewardConfig.features.enabled) {
            return "staged populate off";
        }
        return "staged populate queued " + held + ", submitted " + FeatureStats.total(FeatureStats.SUBMITTED)
                + ", applied " + FeatureStats.total(FeatureStats.APPLIED);
    }

    /** For tests and status: a snapshot of the queue positions. */
    static List<int[]> snapshot() {
        List<int[]> out = new ArrayList<int[]>();
        synchronized (LOCK) {
            for (FeatureJob job : QUEUE) {
                out.add(new int[] {job.dimension, job.x, job.z, job.state.get()});
            }
        }
        return out;
    }
}
