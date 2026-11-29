package com.apocollis.chunksteward.server;

import com.apocollis.chunksteward.config.ChunkStewardConfig;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Counters for staged populate, shown in the status log: how many jobs went to a worker, how many fell back to the
 * server thread and why, how often a populate could not be staged at all, how long jobs ran and waited, and which mod
 * class was behind the aborts. Counted per status interval and since the session started.
 */
public final class FeatureStats {
    static final int SUBMITTED = 0;
    static final int WORKER_OK = 1;
    static final int APPLIED = 2;
    static final int INLINE_TILE = 3;
    static final int INLINE_WINDOW = 4;
    static final int INLINE_UNSUPPORTED = 5;
    static final int INLINE_TIMEOUT = 6;
    static final int INLINE_ERROR = 7;
    static final int DECLINED_QUEUE = 8;
    static final int DECLINED_UNLOADED = 9;
    static final int DECLINED_BUSY = 10;
    /** A mod-generator segment that ran on a worker and was applied. */
    static final int GEN_STAGED = 11;
    /** A mod-generator segment that ran on the server thread (demoted or server-only generators, or a fallback). */
    static final int GEN_INLINE = 12;
    static final int GEN_DEMOTED = 13;
    /** A second populate of a chunk object that already populated, blocked. */
    static final int REPEAT_BLOCKED = 14;
    static final int LIGHT_BOUNDARY = 15;
    static final int AUDIT_FIXED = 16;
    static final int AUDIT_CLEAN = 17;
    static final int AUDIT_CHANGED = 18;
    static final int AUDIT_FAILED = 19;
    static final int AUDIT_CHUNKS = 20;
    /** A finished job passed over for a tick because a worker held the decoration lock it needs. */
    static final int DEFERRED = 21;
    /** A job applied ahead of an older one that could not go yet (unfinished, or waiting for the decoration lock). */
    static final int AHEAD = 22;
    /** A post-populate light job installed (the worker's light and heights for a window). */
    static final int POST_LIGHT_INSTALLED = 23;
    /** A post-populate light job dropped because a chunk changed, unloaded or failed. */
    static final int POST_LIGHT_DROPPED = 24;
    /** A tile of chunks handed to a worker for the separate light pass. */
    static final int LIGHT_PASSES = 25;
    /** A dropped light pass queued again. */
    static final int POST_LIGHT_RETRIED = 26;
    /** A chunk's light installed from a worker result (any path). */
    static final int LIGHT_CHUNK_INSTALLS = 27;
    /** Of those, a chunk that had no light yet; installs minus this is repeat light on a chunk already lit. */
    static final int LIGHT_CHUNK_FIRST = 28;
    /** RTG's tail light fix skipped for a staged chunk because a worker light pass will light it. */
    static final int TAIL_FIX_SKIPPED = 29;
    /** Of those, one whose light did not arrive in time, so the fix ran after all. */
    static final int TAIL_FIX_LATE = 30;
    /** Why a separate light pass was dropped (they add up to the dropped count). */
    static final int DROP_FAILED = 31;
    static final int DROP_UNLOADED = 32;
    static final int DROP_HELD = 33;
    /** A chunk of the tile's own 2x2 changed light-relevantly while the pass ran or waited. */
    static final int DROP_OWN = 34;
    /** Only a chunk of the outer read ring changed. */
    static final int DROP_RING = 35;
    /** A tile that never became runnable (a chunk of its window was not loaded) was given up. */
    static final int DROP_ABANDONED = 36;
    /** A pass that installed on a retry, and a dropped pass that had used all its tries. */
    static final int RETRY_INSTALLED = 37;
    static final int RETRY_EXHAUSTED = 38;
    private static final int COUNTERS = 39;

    private static final AtomicLongArray INTERVAL = new AtomicLongArray(COUNTERS);
    private static final AtomicLongArray TOTAL = new AtomicLongArray(COUNTERS);
    private static final AtomicLong APPLY_NANOS = new AtomicLong();
    private static final AtomicLong APPLY_JOBS = new AtomicLong();
    private static final AtomicLong WORK_NANOS = new AtomicLong();
    private static final AtomicLong WORK_JOBS = new AtomicLong();
    private static final AtomicLong WAIT_NANOS = new AtomicLong();
    private static final AtomicLong WAIT_JOBS = new AtomicLong();
    private static final Map<String, long[]> CULPRITS = new HashMap<String, long[]>();
    private static final Map<String, long[]> REASONS = new HashMap<String, long[]>();
    private static final Map<String, long[]> GEN_WORK = new HashMap<String, long[]>();
    private static final Set<String> SEEN = new HashSet<String>();

    private FeatureStats() {
    }

    static void count(int id) {
        INTERVAL.incrementAndGet(id);
        TOTAL.incrementAndGet(id);
    }

    static void countMany(int id, long n) {
        INTERVAL.addAndGet(id, n);
        TOTAL.addAndGet(id, n);
    }

    static long total(int id) {
        return TOTAL.get(id);
    }

    static void work(long nanos) {
        WORK_NANOS.addAndGet(nanos);
        WORK_JOBS.incrementAndGet();
    }

    /** Server thread time one staged job's apply took (replay, the rest of populate, the server-side generators). */
    static void applyTime(long nanos) {
        APPLY_NANOS.addAndGet(nanos);
        APPLY_JOBS.incrementAndGet();
    }

    /** Apply segments: scope, replay, light, decoWait, inline, finish. */
    static final int APPLY_SEGMENTS = 6;
    private static final AtomicLongArray APPLY_PARTS = new AtomicLongArray(APPLY_SEGMENTS);
    private static final AtomicLong JOURNAL_WRITES = new AtomicLong();
    private static final AtomicLong JOURNAL_DISTINCT = new AtomicLong();
    private static final AtomicLong STALE_JOBS = new AtomicLong();
    private static final AtomicLong STALE_CHUNKS = new AtomicLong();
    private static final AtomicLong DEFER_MAX = new AtomicLong();
    private static final AtomicLong LAG_NANOS = new AtomicLong();
    private static final AtomicLong LAG_COUNT = new AtomicLong();
    private static final AtomicLong LAG_MAX = new AtomicLong();

    /** Time from a populate being applied to its light being installed, for a separate light pass. */
    static void lightLag(long nanos) {
        LAG_NANOS.addAndGet(nanos);
        LAG_COUNT.incrementAndGet();
        long seen;
        while (nanos > (seen = LAG_MAX.get()) && !LAG_MAX.compareAndSet(seen, nanos)) {
            // retry
        }
    }

    /** A job applied after waiting {@code ticks} server ticks for the decoration lock. */
    static void deferredFor(int ticks) {
        long seen;
        while (ticks > (seen = DEFER_MAX.get()) && !DEFER_MAX.compareAndSet(seen, ticks)) {
            // retry
        }
    }

    /** One job's apply segments in nanoseconds, in the order above. */
    static void applyBreakdown(long[] nanos) {
        for (int i = 0; i < APPLY_SEGMENTS; i++) {
            APPLY_PARTS.addAndGet(i, nanos[i]);
        }
    }

    /** The whole journal of a job whose writes were replayed. */
    static void journalWrites(int total, int distinct) {
        JOURNAL_WRITES.addAndGet(total);
        JOURNAL_DISTINCT.addAndGet(distinct);
    }

    /** A job whose window had {@code chunks} light-relevant changes between submit and apply. */
    static void windowStale(int chunks) {
        if (chunks > 0) {
            STALE_JOBS.incrementAndGet();
            STALE_CHUNKS.addAndGet(chunks);
        }
    }

    /**
     * The apply breakdown fragment: the six segment averages in ms, {@code other} (the apply time outside them), the
     * journal's writes against distinct positions, and jobs whose window saw a light-relevant change (including the
     * lane's own earlier replays into a neighbour). Empty when no job applied.
     */
    static String formatApply(long[] parts, long jobs, long totalNanos, long writes, long distinct,
                              long staleJobs, long staleChunks) {
        if (jobs == 0) {
            return "";
        }
        long sum = 0L;
        for (int i = 0; i < APPLY_SEGMENTS; i++) {
            sum += parts[i];
        }
        return " (scope " + avgMs(parts[0], jobs) + ", replay " + avgMs(parts[1], jobs)
                + ", light " + avgMs(parts[2], jobs) + ", decoWait " + avgMs(parts[3], jobs)
                + ", inline " + avgMs(parts[4], jobs) + ", finish " + avgMs(parts[5], jobs)
                + ", other " + avgMs(totalNanos - sum, jobs) + "); journal writes " + writes
                + ", distinct " + distinct + "; light-relevant stale windows " + staleJobs
                + " (chunks " + staleChunks + ")";
    }

    static void waited(long nanos) {
        WAIT_NANOS.addAndGet(nanos);
        WAIT_JOBS.incrementAndGet();
    }

    /** A mod class that caused an abort or an error; reported by count. */
    static void culprit(String name) {
        if (name == null) {
            return;
        }
        synchronized (CULPRITS) {
            long[] cell = CULPRITS.get(name);
            if (cell == null) {
                CULPRITS.put(name, cell = new long[1]);
            }
            cell[0]++;
        }
    }

    /**
     * The first {@code limit} frames of a stack as indented lines, leaving out the leading Chunk Steward frames (the
     * hook that aborted) so the first line is the call that reached it.
     */
    static String formatStack(StackTraceElement[] stack, int limit) {
        StringBuilder out = new StringBuilder();
        int shown = 0;
        boolean leading = true;
        for (StackTraceElement frame : stack) {
            if (leading && frame.getClassName().startsWith("com.apocollis.chunksteward.")) {
                continue;
            }
            leading = false;
            if (shown++ == limit) {
                break;
            }
            out.append("\n    at ").append(frame);
        }
        return out.toString();
    }

    /** The most distinct reason + class pairs kept, so a stream of odd reasons cannot grow the map. */
    private static final int MAX_REASONS = 200;

    /**
     * A stable key for a fallback reason: the text before the first {@code " at "} (coordinates differ per job), cut to
     * 80 characters. {@code "write outside the window at 1,2,3"} becomes {@code "write outside the window"} and
     * {@code "tile entity block charm:crate at 1,2,3"} becomes {@code "tile entity block charm:crate"}.
     */
    static String reasonKey(String reason) {
        if (reason == null) {
            return "no result";
        }
        int at = reason.indexOf(" at ");
        String key = at > 0 ? reason.substring(0, at) : reason;
        return key.length() > 80 ? key.substring(0, 80) : key;
    }

    /** A job fell back for {@code reason}, caused by the class {@code culprit} (null when unknown). */
    static void reason(String reason, String culprit) {
        String key = reasonKey(reason) + " <- " + (culprit == null ? "unknown" : shortName(culprit));
        synchronized (REASONS) {
            long[] cell = REASONS.get(key);
            if (cell == null) {
                if (REASONS.size() >= MAX_REASONS) {
                    return;
                }
                REASONS.put(key, cell = new long[1]);
            }
            cell[0]++;
        }
    }

    /** Worker time a mod generator class used this interval. */
    static void generatorWork(String name, long nanos) {
        synchronized (GEN_WORK) {
            long[] cell = GEN_WORK.get(name);
            if (cell == null) {
                GEN_WORK.put(name, cell = new long[2]);
            }
            cell[0] += nanos;
            cell[1]++;
        }
    }

    /** True the first time this key is seen in the session; used to log each distinct problem once. */
    static boolean firstSeen(String key) {
        synchronized (SEEN) {
            return SEEN.size() < 80 && SEEN.add(key);
        }
    }

    /** The counter a fallback reason belongs to. */
    static int categoryOf(String reason) {
        if (reason == null) {
            return INLINE_ERROR;
        }
        if (reason.startsWith("tile entity")) {
            return INLINE_TILE;
        }
        if (reason.startsWith("read outside") || reason.startsWith("write outside")) {
            return INLINE_WINDOW;
        }
        if (reason.startsWith("unsupported") || reason.startsWith("direct chunk write")) {
            return INLINE_UNSUPPORTED;
        }
        return INLINE_ERROR;
    }

    /**
     * The first stack frame outside Minecraft, Forge, Chunk Steward and the JDK: the mod code that made the call the
     * worker could not allow. Null when every frame is one of those.
     */
    static String culpritOf(StackTraceElement[] stack) {
        for (StackTraceElement frame : stack) {
            String cls = frame.getClassName();
            if (cls.startsWith("net.minecraft.") || cls.startsWith("net.minecraftforge.")
                    || cls.startsWith("com.apocollis.chunksteward.") || cls.startsWith("java.")
                    || cls.startsWith("jdk.") || cls.startsWith("sun.") || cls.startsWith("org.spongepowered.")
                    || cls.startsWith("com.google.")) {
                continue;
            }
            int dollar = cls.indexOf('$');
            return dollar > 0 ? cls.substring(0, dollar) : cls;
        }
        return null;
    }

    /** One status-log fragment for the interval that ends now, and a reset of the interval counters. */
    public static String reportAndReset() {
        if (!ChunkStewardConfig.features.enabled) {
            return "staged populate off";
        }
        long[] n = new long[COUNTERS];
        for (int i = 0; i < COUNTERS; i++) {
            n[i] = INTERVAL.getAndSet(i, 0L);
        }
        long workJobs = WORK_JOBS.getAndSet(0L);
        long workNanos = WORK_NANOS.getAndSet(0L);
        long waitJobs = WAIT_JOBS.getAndSet(0L);
        long waitNanos = WAIT_NANOS.getAndSet(0L);
        long applyNanos = APPLY_NANOS.getAndSet(0L);
        long applyJobs = APPLY_JOBS.getAndSet(0L);
        long[] applyParts = new long[APPLY_SEGMENTS];
        for (int i = 0; i < APPLY_SEGMENTS; i++) {
            applyParts[i] = APPLY_PARTS.getAndSet(i, 0L);
        }
        long inline = n[INLINE_TILE] + n[INLINE_WINDOW] + n[INLINE_UNSUPPORTED] + n[INLINE_TIMEOUT] + n[INLINE_ERROR];
        long declined = n[DECLINED_QUEUE] + n[DECLINED_UNLOADED] + n[DECLINED_BUSY];
        StringBuilder out = new StringBuilder("staged populate: queued ").append(FeatureLane.queued())
                .append(", submitted ").append(n[SUBMITTED])
                .append(", on worker ").append(n[WORKER_OK])
                .append(", applied ").append(n[APPLIED])
                .append(", inline ").append(inline)
                .append(" (tile entity ").append(n[INLINE_TILE])
                .append(", outside window ").append(n[INLINE_WINDOW])
                .append(", unsupported ").append(n[INLINE_UNSUPPORTED])
                .append(", timeout ").append(n[INLINE_TIMEOUT])
                .append(", error ").append(n[INLINE_ERROR])
                .append("), repeat populates blocked ").append(n[REPEAT_BLOCKED])
                .append(", not staged ").append(declined)
                .append(" (queue full ").append(n[DECLINED_QUEUE])
                .append(", chunk not loaded ").append(n[DECLINED_UNLOADED])
                .append(", busy ").append(n[DECLINED_BUSY]).append(')');
        if (ChunkStewardConfig.features.modGenerators) {
            out.append("; mod generators staged ").append(n[GEN_STAGED])
                    .append(", inline ").append(n[GEN_INLINE])
                    .append(", demoted ").append(n[GEN_DEMOTED])
                    .append(" (").append(GeneratorPolicy.demotedCount()).append(" in session)");
        }
        if (ChunkStewardConfig.features.postPopulateLight || ChunkStewardConfig.features.separateLight) {
            long lagJobs = LAG_COUNT.getAndSet(0L);
            long lagNanos = LAG_NANOS.getAndSet(0L);
            out.append("; light pass: queued ").append(LightQueue.pending())
                    .append(", submitted ").append(n[LIGHT_PASSES])
                    .append(", installed ").append(n[POST_LIGHT_INSTALLED])
                    .append(", dropped ").append(n[POST_LIGHT_DROPPED])
                    .append(" (retried ").append(n[POST_LIGHT_RETRIED]).append(')')
                    .append(", boundary checks ").append(n[LIGHT_BOUNDARY])
                    .append(", populate to light avg ").append(avgMs(lagNanos, lagJobs))
                    .append(" ms max ").append(String.format("%.0f", LAG_MAX.getAndSet(0L) / 1.0e6)).append(" ms");
            out.append("; light pass drops: worker failed ").append(n[DROP_FAILED])
                    .append(", unloaded ").append(n[DROP_UNLOADED])
                    .append(", held by a staged job ").append(n[DROP_HELD])
                    .append(", own chunks changed ").append(n[DROP_OWN])
                    .append(", outer ring only ").append(n[DROP_RING])
                    .append(", abandoned ").append(n[DROP_ABANDONED])
                    .append("; retries installed ").append(n[RETRY_INSTALLED])
                    .append(", out of tries ").append(n[RETRY_EXHAUSTED]);
            out.append("; light chunk installs ").append(n[LIGHT_CHUNK_INSTALLS])
                    .append(" (first lights ").append(n[LIGHT_CHUNK_FIRST]).append(')');
        }
        if (n[TAIL_FIX_SKIPPED] > 0 || n[TAIL_FIX_LATE] > 0) {
            out.append("; rtg tail light fix skipped ").append(n[TAIL_FIX_SKIPPED])
                    .append(", run later ").append(n[TAIL_FIX_LATE]);
        }
        if (ChunkStewardConfig.features.populateHold) {
            out.append("; ").append(PopulateHold.reportAndReset());
        }
        out.append("; worker avg ").append(avgMs(workNanos, workJobs))
                .append(" ms over ").append(workJobs)
                .append(", wait avg ").append(avgMs(waitNanos, waitJobs)).append(" ms over ").append(waitJobs)
                .append(", apply on the server thread avg ").append(avgMs(applyNanos, applyJobs)).append(" ms")
                .append(formatApply(applyParts, applyJobs, applyNanos, JOURNAL_WRITES.getAndSet(0L),
                        JOURNAL_DISTINCT.getAndSet(0L), STALE_JOBS.getAndSet(0L), STALE_CHUNKS.getAndSet(0L)))
                .append("; deferred applies ").append(n[DEFERRED]).append(" (longest wait ")
                .append(DEFER_MAX.getAndSet(0L)).append(" ticks), applied ahead ").append(n[AHEAD])
                .append("; session: submitted ").append(TOTAL.get(SUBMITTED))
                .append(", on worker ").append(TOTAL.get(WORKER_OK))
                .append(", inline ").append(TOTAL.get(INLINE_TILE) + TOTAL.get(INLINE_WINDOW)
                        + TOTAL.get(INLINE_UNSUPPORTED) + TOTAL.get(INLINE_TIMEOUT) + TOTAL.get(INLINE_ERROR));
        out.append(SpawnerPause.reportAndReset());
        String culprits = top(CULPRITS, 3, false, true);
        if (!culprits.isEmpty()) {
            out.append("; aborts by class (session) ").append(culprits);
        }
        String reasons = top(REASONS, 5, false, false);
        if (!reasons.isEmpty()) {
            out.append("; abort reasons (session) ").append(reasons);
        }
        String generators = top(GEN_WORK, 3, true, true);
        if (!generators.isEmpty()) {
            out.append("; worker time by generator ").append(generators);
        }
        synchronized (GEN_WORK) {
            GEN_WORK.clear();
        }
        return out.toString();
    }

    private static String avgMs(long nanos, long count) {
        return count == 0 ? "-" : String.format("%.1f", nanos / 1.0e6 / count);
    }

    /** The {@code limit} largest entries of a map of long cells, as "name x count" or "name ms". */
    private static String top(final Map<String, long[]> map, int limit, final boolean millis, boolean shorten) {
        List<Map.Entry<String, long[]>> rows;
        synchronized (map) {
            rows = new ArrayList<Map.Entry<String, long[]>>(map.size());
            for (Map.Entry<String, long[]> entry : map.entrySet()) {
                rows.add(new java.util.AbstractMap.SimpleEntry<String, long[]>(entry.getKey(), entry.getValue().clone()));
            }
        }
        Collections.sort(rows, new java.util.Comparator<Map.Entry<String, long[]>>() {
            @Override
            public int compare(Map.Entry<String, long[]> a, Map.Entry<String, long[]> b) {
                return Long.compare(b.getValue()[0], a.getValue()[0]);
            }
        });
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < rows.size() && i < limit; i++) {
            if (i > 0) {
                out.append(", ");
            }
            Map.Entry<String, long[]> row = rows.get(i);
            out.append(shorten ? shortName(row.getKey()) : row.getKey()).append(' ');
            if (millis) {
                out.append(String.format("%.0f ms/%d", row.getValue()[0] / 1.0e6, row.getValue()[1]));
            } else {
                out.append('x').append(row.getValue()[0]);
            }
        }
        return out.toString();
    }

    private static String shortName(String className) {
        int dot = className.lastIndexOf('.');
        String simple = dot < 0 ? className : className.substring(dot + 1);
        int second = dot > 0 ? className.lastIndexOf('.', dot - 1) : -1;
        return second < 0 ? simple : className.substring(second + 1);
    }
}
