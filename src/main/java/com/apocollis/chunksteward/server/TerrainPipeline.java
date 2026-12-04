package com.apocollis.chunksteward.server;

import com.apocollis.chunksteward.ChunkSteward;
import com.apocollis.chunksteward.config.ChunkStewardConfig;
import com.apocollis.chunksteward.depths.DepthsBridge;
import com.apocollis.chunksteward.mixin.AccessorPlayerChunkMap;
import com.apocollis.chunksteward.mixin.AccessorPlayerChunkMapEntry;
import com.sun.management.OperatingSystemMXBean;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.biome.BiomeProvider;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.gen.IChunkGenerator;
import net.minecraft.server.management.PlayerChunkMapEntry;
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.fml.common.Loader;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * Terrain pipeline. A listed generator runs off the server thread in every dimension that uses that class.
 * An empty {@code allowedGenerators} list starts nothing.
 */
public final class TerrainPipeline {
    private static final Object LOCK = new Object();
    private static final Thread[] NO_THREADS = new Thread[0];
    private static final PipelineJob[] NO_JOBS = new PipelineJob[0];

    private static final PipelineTable TABLE = new PipelineTable();
    private static final PipelineCpuGuard GUARD = new PipelineCpuGuard();
    private static final ConcurrentHashMap<PipelineKey, Chunk> CHUNKS = new ConcurrentHashMap<PipelineKey, Chunk>();
    private static final Set<String> DISALLOWED = ConcurrentHashMap.newKeySet();
    private static final ConcurrentHashMap<String, Integer> FAILURES = new ConcurrentHashMap<String, Integer>();
    private static final List<ConcurrentHashMap<Integer, IChunkGenerator>> GENERATORS = new ArrayList<ConcurrentHashMap<Integer, IChunkGenerator>>();
    private static final List<ConcurrentHashMap<Integer, BiomeProvider>> BIOMES = new ArrayList<ConcurrentHashMap<Integer, BiomeProvider>>();

    private static volatile boolean killed;
    private static volatile boolean run;
    private static volatile boolean loliBlocked;
    private static volatile int pausedDimension = Integer.MIN_VALUE;
    private static volatile PipelineJob[] snapshot = NO_JOBS;
    /** Chunk sets other mods asked for through {@code ChunkStewardAPI.requestTerrain} (version 8). */
    private static final ApiTerrainRequests API_REQUESTS = new ApiTerrainRequests();
    private static final ApiTerrainRequests.View API_VIEW = new ApiTerrainRequests.View() {
        @Override
        public boolean done(int dimension, int x, int z) {
            WorldServer world = DimensionManager.getWorld(dimension);
            return world == null || GeneratedCache.known(dimension, x, z)
                    || StageGate.peek(world.getChunkProvider(), x, z) != null;
        }

        @Override
        public boolean ready(int dimension, int x, int z) {
            return TerrainPipeline.ready(DimensionManager.getWorld(dimension), x, z);
        }
    };
    private static final ConcurrentLinkedDeque<PipelineKey> SPECULATIVE_READY = new ConcurrentLinkedDeque<PipelineKey>();
    private static double installEma;
    private static boolean installPrimed;
    private static final AtomicInteger CURSOR = new AtomicInteger();
    private static Thread[] threads = NO_THREADS;
    private static boolean[] retire = new boolean[0];
    private static boolean loggedUnsupported;

    private static final double RATIO_ALPHA = 0.02;

    private static boolean sampling;
    private static long wallStart;
    private static long cpuStart;
    private static long wallAccum;
    private static double ratioEma;
    private static boolean ratioPrimed;
    private static boolean threadCpu;
    private static boolean systemCpu;
    private static boolean signalLogged;
    private static ThreadMXBean threadBean;
    private static OperatingSystemMXBean osBean;

    private TerrainPipeline() {
    }

    /** True while workers may take terrain for a listed generator and the cap is above 0. */
    static boolean isPipelineActive() {
        return run && !killed && !loliBlocked && GUARD.cap() > 0;
    }

    /**
     * Staged populate may use the workers for this world: the pipeline runs, the worker cap is above 0, the world is
     * served and its generator has a copy on every worker.
     */
    static boolean featuresAvailable(WorldServer world) {
        if (world == null || !isPipelineActive() || !serving(world)) {
            return false;
        }
        int dimension = world.provider.getDimension();
        int count = Math.min(GUARD.cap(), GENERATORS.size());
        if (count <= 0) {
            return false;
        }
        for (int slot = 0; slot < count; slot++) {
            if (!GENERATORS.get(slot).containsKey(dimension)) {
                return false;
            }
        }
        return true;
    }

    /** The generator copy worker {@code slot} runs for {@code dimension}, or null. */
    static IChunkGenerator workerGenerator(int slot, int dimension) {
        return slot >= 0 && slot < GENERATORS.size() ? GENERATORS.get(slot).get(dimension) : null;
    }

    /** The biome provider copy worker {@code slot} uses for {@code dimension}, or null. */
    static BiomeProvider workerBiome(int slot, int dimension) {
        return slot >= 0 && slot < BIOMES.size() ? BIOMES.get(slot).get(dimension) : null;
    }

    /** Wakes parked workers, so a staged job does not wait for the next poll. */
    static void wakeWorkers() {
        for (Thread thread : threads) {
            LockSupport.unpark(thread);
        }
    }

    static int queueSize() {
        return TABLE.count(PipelineJob.QUEUED)
                + TABLE.count(PipelineJob.CLAIMED_WORKER)
                + TABLE.count(PipelineJob.CLAIMED_MAIN)
                + TABLE.readyCount();
    }

    static double averageInstallMs() {
        return installPrimed ? installEma : 0.0;
    }

    static boolean chunkReady(int dimension, int x, int z) {
        WorldServer world = DimensionManager.getWorld(dimension);
        return world != null && ready(world, x, z);
    }

    /**
     * Preload and stage 2 should not generate this chunk on the server thread. A finished result still installs
     * through {@code provideChunk}. False when speculative production is off or this world is not being served.
     */
    static boolean deferSpeculative(World world, int x, int z) {
        if (!ChunkStewardConfig.pipeline.speculative || !serving(world)) {
            return false;
        }
        return !ready(world, x, z);
    }

    // ---- spawn prep (see SpawnPrep) ---------------------------------------------------------------------------------

    /** Starts the workers and their generator copies before the first tick. False when this world is not served. */
    static boolean startForPrep(WorldServer world) {
        synchronized (LOCK) {
            startIfEngaged();
            if (!run) {
                return false;
            }
            ensureGenerators();
            return serving(world);
        }
    }

    static long installedCount() {
        return TABLE.installed.get();
    }

    /** True when a prep chunk needs no job: loaded, on disk, or a worker result already waits. */
    static boolean prepSkip(WorldServer world, int x, int z) {
        int dimension = world.provider.getDimension();
        return API_VIEW.done(dimension, x, z) || ready(world, x, z);
    }

    /**
     * What {@link #rank} does for a tick, for the prep loop: these chunks, in order, become the ranked window, with their
     * biome snapshots taken now. Server thread, no tick needed.
     */
    static void prepRank(int dimension, List<int[]> window) {
        synchronized (LOCK) {
            if (!run || GUARD.cap() <= 0) {
                return;
            }
            Set<PipelineKey> keep = new HashSet<PipelineKey>();
            List<PipelineJob> ranked = new ArrayList<PipelineJob>(window.size());
            for (int[] target : window) {
                if (keep.add(new PipelineKey(dimension, target[0], target[1]))) {
                    ranked.add(enqueue(dimension, target[0], target[1], false));
                }
            }
            TABLE.dropQueuedExcept(keep);
            snapshot = ranked.toArray(NO_JOBS);
            takeBiomeSnapshots(snapshot);
            CURSOR.set(0);
            wakeWorkers();
        }
    }

    /**
     * The state reset at "server starting", which fires after the spawn prep. The workers, their generator copies and the
     * job table stay (spawn prep started them; leftover jobs are dropped by the first ranking and results for loaded
     * chunks by the sweep); what belongs to the session's timing and requests starts clean. {@link #reset} is the full one.
     */
    static void resetForNewSession() {
        synchronized (LOCK) {
            HINTS.clear();
            API_REQUESTS.clear();
            installEma = 0.0;
            installPrimed = false;
            pausedDimension = Integer.MIN_VALUE;
            sampling = false;
            wallAccum = 0L;
            ratioEma = 0.0;
            ratioPrimed = false;
        }
    }

    /**
     * {@code ChunkStewardAPI.requestTerrain}: the workers generate these chunks of one dimension, first one first. Returns
     * the request id, or 0 when the pipeline does not serve the dimension, the config refuses, or every chunk is loaded or
     * on disk already. Server thread.
     */
    static int requestTerrain(int dimension, long[] chunks) {
        ChunkStewardConfig.Pipeline pipeline = ChunkStewardConfig.pipeline;
        if (!pipeline.acceptApiTerrain || chunks == null || chunks.length == 0 || !run) {
            return 0;
        }
        WorldServer world = DimensionManager.getWorld(dimension);
        if (world == null || !serving(world)) {
            return 0;
        }
        boolean wanted = false;
        for (long packed : chunks) {
            if (!API_VIEW.done(dimension, net.minecraft.util.math.ChunkPos.getX(packed),
                    net.minecraft.util.math.ChunkPos.getZ(packed))) {
                wanted = true;
                break;
            }
        }
        if (!wanted) {
            return 0;
        }
        return API_REQUESTS.add(dimension, chunks, System.nanoTime(), pipeline.apiRequestSeconds * 1_000_000_000L,
                pipeline.apiMaxChunks, pipeline.apiMaxChunks * 4);
    }

    static void releaseTerrain(int id) {
        API_REQUESTS.release(id);
    }

    static PipelineTable table() {
        return TABLE;
    }

    static void reset() {
        synchronized (LOCK) {
            killed = false;
            stopWorkers();
            TABLE.clear();
            CHUNKS.clear();
            SPECULATIVE_READY.clear();
            HINTS.clear();
            API_REQUESTS.clear();
            installEma = 0.0;
            installPrimed = false;
            GENERATORS.clear();
            BIOMES.clear();
            DISALLOWED.clear();
            FAILURES.clear();
            snapshot = NO_JOBS;
            CURSOR.set(0);
            pausedDimension = Integer.MIN_VALUE;
            PipelinePasses.reset();
            GUARD.reset(1);
            sampling = false;
            wallAccum = 0L;
            ratioEma = 0.0;
            ratioPrimed = false;
        }
    }

    static void pause(int dimension) {
        pausedDimension = dimension;
    }

    /** True while a verify holds this dimension. Stage 2 and preload skip it so the server thread is not a third writer. */
    static boolean isPaused(int dimension) {
        return pausedDimension == dimension;
    }

    static void resume(int dimension) {
        if (pausedDimension == dimension) {
            pausedDimension = Integer.MIN_VALUE;
        }
    }

    static void allow(String className) {
        DISALLOWED.remove(className);
    }

    static void disallow(String className) {
        DISALLOWED.add(className);
    }

    public static void onDimensionUnloaded(int dimension) {
        FeatureLane.drain(dimension);
        synchronized (LOCK) {
            TABLE.bumpEpoch(dimension);
            dropChunks(dimension);
            for (ConcurrentHashMap<Integer, IChunkGenerator> generators : GENERATORS) {
                generators.remove(dimension);
            }
            for (ConcurrentHashMap<Integer, BiomeProvider> biomes : BIOMES) {
                biomes.remove(dimension);
            }
        }
    }

    /** Session kill switch. The config switch is unchanged. */
    static void setKilled(boolean value) {
        synchronized (LOCK) {
            killed = value;
            if (value) {
                stopWorkers();
            } else {
                startIfEngaged();
            }
        }
    }

    static boolean killed() {
        return killed;
    }

    /** Called from the server thread at tick start. Does nothing while the pipeline is idle. */
    private static int sweepTicks;

    static void onTickStart() {
        synchronized (LOCK) {
            if (!engaged()) {
                if (run) {
                    stopWorkers();
                }
                sampling = false;
                return;
            }
            startIfEngaged();
            if (run) {
                if ((++sweepTicks & 127) == 0) {
                    TABLE.sweep(15_000_000_000L);
                }
                if (sweepTicks % 20 == 0 && ChunkStewardConfig.pipeline.sweepReady) {
                    sweepReady();
                }
                ensureGenerators();
                rank();
                watchdog();
                replaceRetired();
            }
            if (!run || loliBlocked || TickMonitor.savePaused()) {
                sampling = false;
                return;
            }
            sampling = true;
            wallStart = System.nanoTime();
            cpuStart = threadCpu ? threadBean.getCurrentThreadCpuTime() : 0L;
        }
    }

    /** Called from the server thread at tick end, before the status log. */
    static void onTickEnd() {
        synchronized (LOCK) {
            if (!sampling) {
                return;
            }
            sampling = false;
            long wall = System.nanoTime() - wallStart;
            if (wall <= 0L) {
                return;
            }
            wallAccum += wall;
            if (threadCpu) {
                long cpu = threadBean.getCurrentThreadCpuTime() - cpuStart;
                smooth(cpu <= 0L ? 0.0 : cpu / (double) wall);
            }
            if (wallAccum < 1_000_000_000L) {
                return;
            }
            if (!threadCpu && systemCpu) {
                double load = osBean.getCpuLoad();
                if (load >= 0.0) {
                    smooth(load);
                }
            }
            stepGuard();
            wallAccum = 0L;
        }
    }

    private static void smooth(double sample) {
        if (!ratioPrimed) {
            ratioEma = sample;
            ratioPrimed = true;
        } else {
            ratioEma += RATIO_ALPHA * (sample - ratioEma);
        }
    }

    static String summary() {
        ChunkStewardConfig.Pipeline pipeline = ChunkStewardConfig.pipeline;
        if (loliBlocked) {
            return "pipeline off (LoliASM makeEventsSingletons)";
        }
        if (!pipeline.enabled) {
            return "pipeline off (config)";
        }
        if (killed) {
            return "pipeline off this session";
        }
        if (!PipelineGate.hasGenerator(pipeline.allowedGenerators)) {
            return "pipeline idle (no generators listed)";
        }
        return "pipeline workers " + threads.length + ", cap " + GUARD.cap()
                + ", queued " + TABLE.count(PipelineJob.QUEUED)
                + ", in flight " + (TABLE.count(PipelineJob.CLAIMED_WORKER) + TABLE.count(PipelineJob.CLAIMED_MAIN))
                + ", ready " + TABLE.readyCount()
                + ", stolen " + TABLE.stolen.get()
                + ", installed " + TABLE.installed.get()
                + ", discarded " + TABLE.discarded.get() + " (" + TABLE.discardSummary(null) + PipelinePreparers.statusSuffix(null) + ")"
                + ", failed " + TABLE.failed.get()
                + "; verify " + PipelineVerify.status();
    }

    /** The status-log fragment for the pipeline's interval, or null when the pipeline is not running. */
    static String reportAndReset() {
        if (!run || killed || loliBlocked) {
            return null;
        }
        String line = PipelineStats.reportAndReset(TABLE, threads.length, GUARD.cap(), TABLE.count(PipelineJob.QUEUED),
                TABLE.count(PipelineJob.CLAIMED_WORKER) + TABLE.count(PipelineJob.CLAIMED_MAIN), TABLE.readyCount(),
                threads.length);
        String api = API_REQUESTS.reportAndReset();
        return api == null ? line : line + "; " + api;
    }

    private static boolean engaged() {
        ChunkStewardConfig.Pipeline pipeline = ChunkStewardConfig.pipeline;
        return PipelineGate.engages(pipeline.enabled, killed, PipelineGate.hasGenerator(pipeline.allowedGenerators));
    }

    private static void startIfEngaged() {
        if (run || !engaged()) {
            return;
        }
        checkLoli();
        if (loliBlocked) {
            return;
        }
        prepareSignal();
        int count = PipelineGate.resolveWorkers(ChunkStewardConfig.pipeline.workers,
                Runtime.getRuntime().availableProcessors());
        GUARD.reset(count);
        GENERATORS.clear();
        BIOMES.clear();
        for (int slot = 0; slot < count; slot++) {
            GENERATORS.add(new ConcurrentHashMap<Integer, IChunkGenerator>());
            BIOMES.add(new ConcurrentHashMap<Integer, BiomeProvider>());
        }
        retire = new boolean[count];
        run = true;
        threads = new Thread[count];
        for (int slot = 0; slot < count; slot++) {
            threads[slot] = startWorker(slot);
        }
        ChunkSteward.LOGGER.info("pipeline workers started ({}); a listed generator runs off the server thread", count);
    }

    private static void stopWorkers() {
        run = false;
        Thread[] running = threads;
        threads = NO_THREADS;
        for (Thread thread : running) {
            LockSupport.unpark(thread);
        }
        long deadline = System.nanoTime() + 2_000_000_000L;
        for (Thread thread : running) {
            long leftMs = (deadline - System.nanoTime()) / 1_000_000L;
            if (leftMs <= 0L) {
                break;
            }
            try {
                thread.join(leftMs);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        sampling = false;
    }

    private static void prepareSignal() {
        String mode = ChunkStewardConfig.pipeline.cpuGuard;
        if (mode == null) {
            mode = "thread";
        }
        threadCpu = false;
        systemCpu = false;
        if ("off".equalsIgnoreCase(mode)) {
            return;
        }
        if (!"system".equalsIgnoreCase(mode)) {
            ThreadMXBean bean = ManagementFactory.getThreadMXBean();
            if (bean.isCurrentThreadCpuTimeSupported()) {
                if (!bean.isThreadCpuTimeEnabled()) {
                    bean.setThreadCpuTimeEnabled(true);
                }
                threadBean = bean;
                threadCpu = true;
                return;
            }
        }
        java.lang.management.OperatingSystemMXBean base = ManagementFactory.getOperatingSystemMXBean();
        if (base instanceof OperatingSystemMXBean) {
            osBean = (OperatingSystemMXBean) base;
            systemCpu = osBean.getCpuLoad() >= 0.0;
        }
        if (!systemCpu && !signalLogged) {
            signalLogged = true;
            ChunkSteward.LOGGER.info("pipeline cpu guard has no usable signal; it stays off");
        }
    }

    private static void stepGuard() {
        if (!threadCpu && !systemCpu) {
            return;
        }
        ChunkStewardConfig.Pipeline pipeline = ChunkStewardConfig.pipeline;
        if (!ratioPrimed) {
            return;
        }
        boolean hot;
        boolean clear;
        if (threadCpu) {
            hot = ratioEma < pipeline.cpuGuardRatio;
            clear = ratioEma >= pipeline.cpuGuardRatio + 0.05;
        } else {
            hot = ratioEma > pipeline.cpuGuardLoad;
            clear = ratioEma <= pipeline.cpuGuardLoad - 0.05;
        }
        GUARD.tick(System.currentTimeMillis(), hot, clear,
                pipeline.cpuGuardResumeSeconds * 1000L, pipeline.cpuGuardSeconds * 1000L);
    }

    /**
     * Called from a whitelisted generator's {@code generateChunk}. A worker or verify thread runs the body. On the server
     * thread a finished worker chunk is installed, and a queued chunk is claimed for synchronous generation.
     */
    public static Chunk takeGenerated(IChunkGenerator generator, int x, int z) {
        if (PipelineMarker.worker() || PipelineMarker.verify()) {
            return null;
        }
        World world = PipelineGenerators.worldOf(generator);
        if (world == null || !serving(world)) {
            return null;
        }
        int dimension = world.provider.getDimension();
        SpawnPrep.onGenerate(dimension, x, z);
        PipelineKey key = new PipelineKey(dimension, x, z);
        String tag = GenCause.current();
        if (tag == null) {
            noteCaller(dimension, x, z);
        }
        Chunk installed = install(world, generator, dimension, x, z, key);
        if (installed != null) {
            GenSource.record(dimension, x, z, GenSource.WORKER);
            return installed;
        }
        GenSource.record(dimension, x, z, GenSource.SERVER);
        PipelineJob job = TABLE.jobAt(dimension, x, z);
        String why = job == null ? "no job queued"
                : (job.state.get() == PipelineJob.CLAIMED_WORKER ? "worker still running, stolen back"
                : (job.state.get() == PipelineJob.QUEUED ? "not started by a worker" : "job state " + job.state.get()));
        PipelineStats.mainGenerated(dimension, x, z,
                why + (demanded.contains(key) ? " (was ranked)" : " (not ranked)"),
                GenCause.label(tag, tag == null ? new Throwable().getStackTrace() : null));
        if (job != null && job.state.get() == PipelineJob.CLAIMED_WORKER) {
            long deadline = System.nanoTime() + ChunkStewardConfig.pipeline.stealWaitMs * 1_000_000L;
            while (job.state.get() == PipelineJob.CLAIMED_WORKER && System.nanoTime() < deadline) {
                LockSupport.parkNanos(1_000_000L);
            }
            installed = install(world, generator, dimension, x, z, key);
            if (installed != null) {
                GenSource.record(dimension, x, z, GenSource.WORKER);
                return installed;
            }
            TABLE.steal(job);
            return null;
        }
        if (job == null || job.state.get() != PipelineJob.QUEUED) {
            job = TABLE.submit(dimension, x, z);
        }
        TABLE.claimMain(job);
        return null;
    }

    private static final CallerHints HINTS = new CallerHints();

    /** An untagged caller (not the player throttle, preload or pregen) asked for this chunk: queue its neighbours. */
    private static void noteCaller(int dimension, int x, int z) {
        ChunkStewardConfig.Pipeline pipeline = ChunkStewardConfig.pipeline;
        if (pipeline.speculative && pipeline.callerHintRadius > 0) {
            HINTS.note(dimension, x, z, pipeline.callerHintRadius, System.nanoTime(),
                    pipeline.callerHintSeconds * 1_000_000_000L);
        }
    }

    private static boolean hintNotNeeded(int dimension, int x, int z) {
        WorldServer world = DimensionManager.getWorld(dimension);
        return world == null || GeneratedCache.known(dimension, x, z) || ready(world, x, z)
                || StageGate.peek(world.getChunkProvider(), x, z) != null;
    }

    static boolean serving(World world) {
        if (!run || killed || loliBlocked || GUARD.cap() <= 0 || world == null) {
            return false;
        }
        int dimension = world.provider.getDimension();
        if (dimension == pausedDimension || !Dimensions.applies(dimension)) {
            return false;
        }
        IChunkGenerator generator = PipelineGenerators.of(world);
        if (!PipelineGenerators.supported(generator) || !PipelineGenerators.listed(generator)) {
            noteUnsupported(generator);
            return false;
        }
        return !DISALLOWED.contains(generator.getClass().getName());
    }

    /** Depths' handler is about to run on the server for a chunk a worker finished without its Depths pass. */
    public static void noteDepthsOnServer(World world, int x, int z) {
        if (world == null) {
            return;
        }
        int dimension = world.provider.getDimension();
        PipelineJob job = TABLE.readyAt(dimension, x, z);
        if (job != null && !job.depthsDone && job.state.get() == PipelineJob.DONE && job.epoch == TABLE.epoch(dimension)) {
            PipelineStats.depthsOnServer(dimension, x, z);
        }
    }

    /** True when a finished worker chunk waits for this chunk and the worker also ran Depths Update's pass on it. */
    public static boolean readyWithDepthsPass(World world, int x, int z) {
        if (world == null) {
            return false;
        }
        PipelineJob job = TABLE.readyAt(world.provider.getDimension(), x, z);
        return job != null && job.depthsDone && job.state.get() == PipelineJob.DONE
                && job.epoch == TABLE.epoch(job.dimension);
    }

    /**
     * Installs a finished worker chunk directly for {@link com.apocollis.chunksteward.depths.DepthsBridge#tryInstall}
     * without calling {@code generator.generateChunk} or claiming a fallback on the server thread.
     */
    public static Chunk takeDepthsChunk(IChunkGenerator generator, World world, int x, int z) {
        if (PipelineMarker.worker() || PipelineMarker.verify() || generator == null || !serving(world)) {
            return null;
        }
        int dimension = world.provider.getDimension();
        PipelineKey key = new PipelineKey(dimension, x, z);
        if (GenCause.current() == null) {
            noteCaller(dimension, x, z);
        }
        Chunk installed = install(world, generator, dimension, x, z, key);
        if (installed != null) {
            GenSource.record(dimension, x, z, GenSource.WORKER);
        }
        return installed;
    }

    public static void noteDepthsSkipped() {
        PipelineStats.depthsSkipped();
    }

    /** When a worker last finished a chunk. */
    private static volatile long lastDoneNanos = System.nanoTime();

    /**
     * Whether the starvation guard may have the server thread generate this chunk, which costs about 100 ms with a
     * Depths world. Not while the pipeline is working on it (a job that has waited under three seconds) or is making
     * progress (a worker finished a chunk in the last five). A chunk with no job yet is not starving either: ranking
     * queues the nearest chunks first, and vanilla's order is not ours. A trace showed 85 of 1,740 chunks generated
     * this way, all "no job queued", about eight seconds of server thread.
     */
    static boolean mayStarve(World world, int x, int z) {
        if (world == null) {
            return true;
        }
        long now = System.nanoTime();
        PipelineJob job = TABLE.jobAt(world.provider.getDimension(), x, z);
        if (job != null && job.state.get() <= PipelineJob.CLAIMED_WORKER && now - job.createdNanos < 3_000_000_000L) {
            return false;
        }
        return now - lastDoneNanos > 5_000_000_000L;
    }

    /** True when workers run for this world and the CPU guard allows at least one: a queued chunk will be taken soon. */
    static boolean canWait(World world) {
        return run && GUARD.cap() > 0 && serving(world);
    }

    static boolean ready(World world, int x, int z) {
        if (world == null) {
            return false;
        }
        int dimension = world.provider.getDimension();
        PipelineJob job = TABLE.readyAt(dimension, x, z);
        return job != null && job.epoch == TABLE.epoch(dimension) && job.state.get() == PipelineJob.DONE
                && CHUNKS.containsKey(new PipelineKey(dimension, x, z));
    }

    private static Chunk install(World world, IChunkGenerator generator, int dimension, int x, int z, PipelineKey key) {
        PipelineJob job = TABLE.readyAt(dimension, x, z);
        if (job == null || job.epoch != TABLE.epoch(dimension) || job.state.get() != PipelineJob.DONE) {
            return null;
        }
        Chunk chunk = CHUNKS.get(key);
        if (chunk == null) {
            return null;
        }
        if (job.context != null && !PipelinePreparers.valid(job.context, job.contextFailed, world, x, z)) {
            CHUNKS.remove(key, chunk);
            TABLE.discardReady(dimension, x, z, PipelineTable.D_INVALID);
            SPECULATIVE_READY.remove(key);
            return null;
        }
        if (job.biomeSamples != null && ChunkStewardConfig.pipeline.biomeCheck) {
            short[] server = BiomeCheck.sample(world.getBiomeProvider(), x, z);
            PipelineStats.biomeChecked();
            if (BiomeCheck.firstDifference(job.biomeSamples, server) >= 0) {
                PipelineStats.biomeMismatch(job, server);
                CHUNKS.remove(key, chunk);
                TABLE.discardReady(dimension, x, z, PipelineTable.D_BIOME);
                SPECULATIVE_READY.remove(key);
                return null;
            }
        }
        long started = System.nanoTime();
        try {
            generator.recreateStructures(chunk, x, z);
        } catch (RuntimeException failed) {
            CHUNKS.remove(key, chunk);
            ChunkSteward.LOGGER.warn("pipeline install failed at {}, {} in {}", x, z, dimension, failed);
            return null;
        }
        if (!CHUNKS.remove(key, chunk)) {
            return null;
        }
        TABLE.takeReady(dimension, x, z);
        SPECULATIVE_READY.remove(key);
        noteInstall(System.nanoTime() - started);
        PipelineStats.installed(job);
        API_REQUESTS.installed(dimension, x, z);
        return chunk;
    }

    private static void noteInstall(long nanos) {
        double ms = nanos / 1.0e6;
        if (!installPrimed) {
            installEma = ms;
            installPrimed = true;
        } else {
            installEma += 0.2 * (ms - installEma);
        }
    }

    private static void ensureGenerators() {
        PipelinePasses.ensureLoaded();
        for (WorldServer world : DimensionManager.getWorlds()) {
            if (!serving(world) && !listedPassed(world)) {
                continue;
            }
            if (world.provider.getDimension() == pausedDimension) {
                continue;
            }
            IChunkGenerator main = PipelineGenerators.of(world);
            if (!PipelineGenerators.supported(main) || !PipelineGenerators.listed(main)) {
                noteUnsupported(main);
                continue;
            }
            int dimension = world.provider.getDimension();
            for (int slot = 0; slot < GENERATORS.size(); slot++) {
                if (GENERATORS.get(slot).containsKey(dimension)) {
                    continue;
                }
                PipelineMarker.constructing(true);
                BiomeProvider biome;
                IChunkGenerator copy;
                try {
                    biome = PipelineGenerators.copyBiome(world);
                    copy = PipelineGenerators.copy(world, main, biome);
                } finally {
                    PipelineMarker.constructing(false);
                }
                if (biome == null || copy == null) {
                    noteUnsupported(main);
                    break;
                }
                String different = BiomeCheck.compareProviders(world.getBiomeProvider(), biome);
                if (different != null && ChunkStewardConfig.pipeline.biomeSnapshot) {
                    ChunkSteward.LOGGER.warn("pipeline: worker {}'s own copy of the biome provider {} differs from the server's "
                            + "in dimension {} ({}); workers use biome snapshots from the server's provider instead",
                            slot, biome.getClass().getName(), dimension, different);
                } else if (different != null) {
                    ChunkSteward.LOGGER.error("pipeline off for dimension {}: the worker's copy of the biome provider {} does "
                            + "not give the server's biomes ({}). The generator stays on the server thread.", dimension,
                            biome.getClass().getName(), different);
                    noteUnsupported(main);
                    break;
                }
                if (different == null) {
                    ChunkSteward.LOGGER.info("pipeline: worker {} biome provider {} matches the server's in dimension {}", slot,
                            biome.getClass().getSimpleName(), dimension);
                }
                GENERATORS.get(slot).put(dimension, copy);
                BIOMES.get(slot).put(dimension, biome);
            }
        }
    }

    /** Listed and supported, including while the cap is 0 or verify has this dimension paused. */
    private static boolean listedPassed(World world) {
        IChunkGenerator generator = PipelineGenerators.of(world);
        return PipelineGenerators.supported(generator) && PipelineGenerators.listed(generator);
    }

    private static void noteUnsupported(IChunkGenerator generator) {
        if (loggedUnsupported || generator == null || PipelineGenerators.supported(generator)) {
            return;
        }
        if (!PipelineGenerators.listed(generator)) {
            return;
        }
        loggedUnsupported = true;
        ChunkSteward.LOGGER.info("pipeline is not generating {}; no copy for this generator",
                generator.getClass().getName());
    }

    /** Every chunk a player is waiting for, as of the last ranking. */
    private static volatile Set<PipelineKey> demanded = new HashSet<PipelineKey>();

    /**
     * Drops finished results nothing will take, so a full ready map cannot hold the workers off. A result whose chunk is
     * already loaded (loaded from disk, generated by the server thread, or by a cascade) is of no use; neither is one for
     * a chunk no player waits for any more (after a teleport) once it is old. A flight log after a 875-block teleport had
     * the map pinned at its cap for the rest of the session, every worker parked, and the server thread generating and
     * populating everything itself.
     */
    private static void sweepReady() {
        Set<PipelineKey> wanted = demanded;
        long now = System.nanoTime();
        for (PipelineJob job : TABLE.readyJobs()) {
            PipelineKey key = new PipelineKey(job.dimension, job.x, job.z);
            WorldServer world = DimensionManager.getWorld(job.dimension);
            // peek, not getLoadedChunk: that clears unloadQueued and would cancel a pending unload of the chunk.
            boolean loaded = world != null && StageGate.peek(world.getChunkProvider(), job.x, job.z) != null;
            long idleLimit = job.speculative ? 120_000_000_000L : 15_000_000_000L;
            boolean stale = loaded || (!wanted.contains(key) && job.doneNanos != 0L && now - job.doneNanos > idleLimit);
            if (stale && job.state.get() == PipelineJob.DONE) {
                CHUNKS.remove(key);
                TABLE.discardReady(job.dimension, job.x, job.z,
                        loaded ? PipelineTable.D_LOADED : PipelineTable.D_IDLE);
                SPECULATIVE_READY.remove(key);
            }
        }
    }

    /** Most urgent chunks ranked at once, over the normal window. */
    private static final int MAX_URGENT_RANKED = 64;

    private static void rank() {
        if (!run || GUARD.cap() <= 0) {
            snapshot = NO_JOBS;
            CURSOR.set(0);
            return;
        }
        List<Scored> found = new ArrayList<Scored>();
        for (WorldServer world : DimensionManager.getWorlds()) {
            if (!serving(world)) {
                continue;
            }
            int dimension = world.provider.getDimension();
            List<PlayerChunkMapEntry> entries = ((AccessorPlayerChunkMap) world.getPlayerChunkMap())
                    .chunksteward$getEntriesWithoutChunks();
            for (PlayerChunkMapEntry entry : entries) {
                if (entry.getChunk() != null || ((AccessorPlayerChunkMapEntry) entry).chunksteward$loading()) {
                    continue;
                }
                double score = DirectionalOrder.demandScore(entry);
                if (ChunkThrottle.urgent(entry)) {
                    score -= 1.0e18;
                }
                found.add(new Scored(dimension, entry.getPos().x, entry.getPos().z, score));
            }
        }
        found.sort(Comparator.comparingDouble(scored -> scored.score));
        Set<PipelineKey> wanted = new HashSet<PipelineKey>();
        for (Scored scored : found) {
            wanted.add(new PipelineKey(scored.dimension, scored.x, scored.z));
        }
        ApiTerrainRequests.Wanted apiWanted = null;
        if (!API_REQUESTS.empty()) {
            ChunkStewardConfig.Pipeline pipeline = ChunkStewardConfig.pipeline;
            apiWanted = API_REQUESTS.collect(pipeline.apiWindow, pipeline.apiMaxReady, System.nanoTime(), API_VIEW);
            // A result a mod asked for must outlive the idle sweep while its request lives.
            wanted.addAll(apiWanted.keep);
        }
        demanded = wanted;
        int limit = Math.max(1, ChunkStewardConfig.pipeline.maxInFlight);
        // Every chunk inside the emergency radius is ranked, not only the first maxInFlight: at flight speed that radius
        // holds more chunks than the window, and the rest were generated on the server thread with no job queued.
        int urgent = 0;
        for (Scored scored : found) {
            if (scored.score < -5.0e17) {
                urgent++;
            }
        }
        int players = Math.min(found.size(), Math.max(limit, Math.min(urgent, MAX_URGENT_RANKED)));
        Set<PipelineKey> keep = new HashSet<PipelineKey>();
        List<PipelineJob> ranked = new ArrayList<PipelineJob>(limit);
        for (int i = 0; i < players; i++) {
            Scored scored = found.get(i);
            ranked.add(enqueue(scored.dimension, scored.x, scored.z, false));
            keep.add(new PipelineKey(scored.dimension, scored.x, scored.z));
        }
        // Mod requests rank after the players and ahead of speculative work. They have their own window, so a long run of
        // player chunks cannot starve a footprint the mod is loading right now.
        int api = 0;
        if (apiWanted != null) {
            for (int[] target : apiWanted.queue) {
                if (!keep.add(new PipelineKey(target[0], target[1], target[2]))) {
                    continue;
                }
                ranked.add(enqueue(target[0], target[1], target[2], false));
                api++;
            }
        }
        int used = players + api;
        if (ChunkStewardConfig.pipeline.speculative && used < limit) {
            List<int[]> extra = new ArrayList<int[]>();
            int room = limit - used;
            extra.addAll(HINTS.collect(room, System.nanoTime(), TerrainPipeline::hintNotNeeded));
            if (extra.size() < room) {
                IdlePreload.collectSpeculative(extra, room);
            }
            if (extra.size() < room) {
                Stage2Pregen.collectSpeculative(extra, room - extra.size());
            }
            int kept = PipelineRank.speculativeKept(used, extra.size(), limit);
            for (int i = 0; i < extra.size() && ranked.size() < used + kept; i++) {
                int[] target = extra.get(i);
                PipelineKey key = new PipelineKey(target[0], target[1], target[2]);
                if (!keep.add(key)) {
                    continue;
                }
                ranked.add(enqueue(target[0], target[1], target[2], true));
            }
        }
        TABLE.dropQueuedExcept(keep);
        snapshot = ranked.toArray(NO_JOBS);
        takeBiomeSnapshots(snapshot);
        CURSOR.set(0);
    }

    /** True while a ranked job still waits for its biome snapshot, so idle workers look again soon. */
    private static volatile boolean snapshotsPending;

    /**
     * Server thread. The ranked jobs in order get a {@link BiomeSnapshot} from the server's own biome provider, within
     * {@code pipeline.biomeSnapshotMs} (at least one per tick); a worker does not start a job that has none.
     */
    private static void takeBiomeSnapshots(PipelineJob[] ranked) {
        if (!ChunkStewardConfig.pipeline.biomeSnapshot) {
            snapshotsPending = false;
            return;
        }
        long deadline = System.nanoTime() + ChunkStewardConfig.pipeline.biomeSnapshotMs * 1_000_000L;
        int radius = ChunkStewardConfig.pipeline.biomeSnapshotRadius;
        boolean first = true;
        boolean pending = false;
        for (PipelineJob job : ranked) {
            if (job.biomeSnapshot != null || job.state.get() != PipelineJob.QUEUED) {
                continue;
            }
            if (!first && System.nanoTime() > deadline) {
                pending = true;
                break;
            }
            WorldServer world = DimensionManager.getWorld(job.dimension);
            if (world == null) {
                continue;
            }
            first = false;
            long started = System.nanoTime();
            try {
                job.biomeSnapshot = BiomeSnapshot.take(world.getBiomeProvider(), job.x, job.z, radius);
                PipelineStats.snapshotTaken(System.nanoTime() - started);
            } catch (RuntimeException failed) {
                ChunkSteward.LOGGER.warn("pipeline biome snapshot failed at {}, {} in {}", job.x, job.z, job.dimension, failed);
            }
        }
        snapshotsPending = pending;
    }

    private static PipelineJob enqueue(int dimension, int x, int z, boolean speculative) {
        PipelineJob job = TABLE.submit(dimension, x, z);
        job.speculative = speculative;
        if (!speculative) {
            SPECULATIVE_READY.remove(new PipelineKey(dimension, x, z));
        }
        if (job.context == null) {
            WorldServer world = DimensionManager.getWorld(dimension);
            if (world != null) {
                PreparerCore.Prepared prepared = PipelinePreparers.prepare(world, x, z);
                if (prepared != null) {
                    job.contextFailed = prepared.failed;
                    job.context = prepared.contexts;
                }
            }
        }
        return job;
    }

    /** Drops the oldest speculative ready chunk so a player job can take its place. */
    private static boolean evictOldestSpeculative() {
        for (int i = 0; i < SPECULATIVE_READY.size(); i++) {
            PipelineKey key = SPECULATIVE_READY.pollFirst();
            if (key == null) {
                return false;
            }
            PipelineJob job = TABLE.readyAt(key.dimension, key.x, key.z);
            if (job == null || !job.speculative) {
                continue;
            }
            CHUNKS.remove(key);
            TABLE.discardReady(key.dimension, key.x, key.z, PipelineTable.D_EVICTED);
            return true;
        }
        return false;
    }

    private static void watchdog() {
        long limit = ChunkStewardConfig.pipeline.jobTimeoutSeconds * 1_000_000_000L;
        long now = System.nanoTime();
        for (PipelineJob job : TABLE.claimedByWorkers()) {
            if (job.claimedNanos == 0L || now - job.claimedNanos < limit) {
                continue;
            }
            if (!TABLE.steal(job)) {
                continue;
            }
            CHUNKS.remove(new PipelineKey(job.dimension, job.x, job.z));
            if (job.workerSlot >= 0 && job.workerSlot < retire.length) {
                retire[job.workerSlot] = true;
            }
            TABLE.failed.incrementAndGet();
            noteFailure(job);
        }
    }

    private static void noteFailure(PipelineJob job) {
        WorldServer world = DimensionManager.getWorld(job.dimension);
        IChunkGenerator generator = world == null ? null : PipelineGenerators.of(world);
        if (generator == null) {
            return;
        }
        String className = generator.getClass().getName();
        int count = FAILURES.merge(className, 1, Integer::sum);
        if (count >= ChunkStewardConfig.pipeline.maxFailures) {
            disallow(className);
            ChunkSteward.LOGGER.warn("pipeline disabled {} after {} failures", className, count);
        }
    }

    private static void replaceRetired() {
        for (int slot = 0; slot < threads.length; slot++) {
            if (!retire[slot] || threads[slot].isAlive()) {
                continue;
            }
            retire[slot] = false;
            threads[slot] = startWorker(slot);
        }
    }

    private static void dropChunks(int dimension) {
        for (PipelineKey key : new ArrayList<PipelineKey>(CHUNKS.keySet())) {
            if (key.dimension == dimension) {
                CHUNKS.remove(key);
            }
        }
    }

    private static void checkLoli() {
        if (loliBlocked) {
            return;
        }
        try {
            java.nio.file.Path cfg = Loader.instance().getConfigDir().toPath().resolve("loliasm.cfg");
            if (!Files.isRegularFile(cfg)) {
                return;
            }
            String text = new String(Files.readAllBytes(cfg), StandardCharsets.UTF_8);
            if (text.contains("makeEventsSingletons=true")) {
                loliBlocked = true;
                ChunkSteward.LOGGER.warn("pipeline off: LoliASM makeEventsSingletons is true");
            }
        } catch (IOException failed) {
            ChunkSteward.LOGGER.warn("pipeline could not read loliasm.cfg", failed);
        }
    }

    private static Thread startWorker(int slot) {
        Thread thread = new Thread(new Worker(slot), "chunksteward-terrain-" + slot);
        thread.setDaemon(true);
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        thread.setContextClassLoader(ChunkSteward.class.getClassLoader());
        thread.start();
        return thread;
    }

    private static final class Scored {
        final int dimension;
        final int x;
        final int z;
        final double score;

        Scored(int dimension, int x, int z, double score) {
            this.dimension = dimension;
            this.x = x;
            this.z = z;
            this.score = score;
        }
    }

    private static final class Worker implements Runnable {
        private final int slot;
        private int lightTurn;

        Worker(int slot) {
            this.slot = slot;
        }

        @Override
        public void run() {
            while (run && (slot >= retire.length || !retire[slot])) {
                PipelineJob[] jobs = snapshot;
                int cap = GUARD.cap();
                // A chunk held for its light pass waits for it: take one ahead of terrain work every other turn.
                if (slot < cap && ((++lightTurn & 1) == 0 || jobs.length == 0) && runPostLight()) {
                    continue;
                }
                if (slot >= cap || jobs.length == 0) {
                    if (slot < cap && runFeature()) {
                        continue;
                    }
                    LockSupport.parkNanos(FeatureLane.hasQueued() || snapshotsPending ? 1_000_000L : 50_000_000L);
                    continue;
                }
                int index = CURSOR.getAndIncrement();
                if (index < 0 || index >= jobs.length) {
                    // Every ranked terrain job is claimed: staged populate may use this worker.
                    if (runFeature()) {
                        continue;
                    }
                    LockSupport.parkNanos(FeatureLane.hasQueued() || snapshotsPending ? 1_000_000L : 50_000_000L);
                    continue;
                }
                PipelineJob job = jobs[index];
                if (job.biomeSnapshot == null && ChunkStewardConfig.pipeline.biomeSnapshot) {
                    // Its biomes are taken on the server thread at the start of the tick; the next ranking has them.
                    continue;
                }
                int ready = TABLE.readyCount();
                int readyCap = ChunkStewardConfig.pipeline.maxReady;
                int headroom = ChunkStewardConfig.pipeline.readyHeadroom;
                // A chunk a player waits for may run past the cap: the cap holds back preload, not the player.
                if (ready >= readyCap
                        && (job.speculative || (!evictOldestSpeculative() && ready >= readyCap + headroom))) {
                    // Held off by a full ready map: staged populate does not need a free slot.
                    if (headroom > 0 && runFeature()) {
                        continue;
                    }
                    LockSupport.parkNanos(50_000_000L);
                    continue;
                }
                if (!TABLE.claimWorker(job)) {
                    continue;
                }
                job.claimedNanos = System.nanoTime();
                job.workerSlot = slot;
                PipelineStats.claimed(job);
                generate(job);
            }
        }

        /** Runs one post-populate light job when one is waiting. */
        private boolean runPostLight() {
            LightAudit.Job audit = LightAudit.takePostForWorker();
            if (audit == null) {
                return false;
            }
            long started = System.nanoTime();
            LightAudit.execute(audit);
            PipelineStats.feature(slot, null, System.nanoTime() - started);
            return true;
        }

        /** Runs one staged populate job when one is waiting. */
        private boolean runFeature() {
            FeatureJob job = FeatureLane.takeForWorker();
            if (job == null) {
                LightAudit.Job audit = LightAudit.takeForWorker();
                if (audit == null) {
                    return false;
                }
                long auditStarted = System.nanoTime();
                LightAudit.execute(audit);
                PipelineStats.feature(slot, null, System.nanoTime() - auditStarted);
                return true;
            }
            long started = System.nanoTime();
            FeatureLane.execute(job, slot);
            PipelineStats.feature(slot, job, System.nanoTime() - started);
            return true;
        }

        private void generate(PipelineJob job) {
            IChunkGenerator generator = GENERATORS.get(slot).get(job.dimension);
            BiomeProvider biome = BIOMES.get(slot).get(job.dimension);
            WorldServer world = DimensionManager.getWorld(job.dimension);
            if (generator == null || biome == null || world == null) {
                TABLE.fail(job);
                noteFailure(job);
                return;
            }
            Chunk[] held = new Chunk[1];
            Object depthsToken = null;
            long started = System.nanoTime();
            boolean ok = false;
            PipelineMarker.set(true, false);
            BiomeProvider used = job.biomeSnapshot != null ? new SnapshotBiomeProvider(job.biomeSnapshot, biome) : biome;
            PipelineMarker.biome(used, job.dimension);
            PipelineMarker.context(job.context);
            try {
                if (DepthsBridge.enabled()) {
                    depthsToken = DepthsBridge.begin(world, generator);
                    try {
                        held[0] = generator.generateChunk(job.x, job.z);
                    } finally {
                        DepthsBridge.end(depthsToken);
                    }
                } else {
                    BedrockShim.run(world, () -> held[0] = generator.generateChunk(job.x, job.z));
                }
                if (held[0] == null) {
                    throw new IllegalStateException("generateChunk returned null");
                }
                if (depthsToken != null) {
                    job.depthsDone = DepthsBridge.finish(depthsToken, world, held[0], job.x, job.z, slot);
                }
                PipelineKey key = new PipelineKey(job.dimension, job.x, job.z);
                CHUNKS.put(key, held[0]);
                job.doneNanos = System.nanoTime();
                lastDoneNanos = job.doneNanos;
                if (ChunkStewardConfig.pipeline.biomeCheck && job.biomeSnapshot == null) {
                    job.biomeSamples = BiomeCheck.sample(used, job.x, job.z);
                }
                ok = true;
                if (!TABLE.publish(job)) {
                    CHUNKS.remove(key, held[0]);
                } else if (job.speculative) {
                    SPECULATIVE_READY.add(key);
                }
            } catch (Throwable failed) {
                TABLE.fail(job);
                noteFailure(job);
                ChunkSteward.LOGGER.warn("pipeline worker failed at {}, {} in {}", job.x, job.z, job.dimension, failed);
            } finally {
                PipelineMarker.clear();
                job.biomeSnapshot = null;
                PipelineStats.generated(slot, job, System.nanoTime() - started, ok);
            }
        }
    }
}
