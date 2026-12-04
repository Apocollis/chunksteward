package com.apocollis.chunksteward.server;

import com.apocollis.chunksteward.ChunkSteward;

/**
 * Clears every piece of state that is tied to one server session: tick numbers (the integrated server restarts its tick
 * counter at 0 every time a world is entered), queues, holds, per-player state and the known-generated chunk cache
 * (which belongs to one save). Without this, a stale "last save tick" or "last generated tick" from the previous world
 * makes every comparison against the new, smaller tick counter come out wrong: the server believes a save is in
 * progress, the throttle credit drains instead of accruing, and the starvation guard never fires.
 *
 * <p>Called when a server starts and stops, and defensively from {@link TickMonitor#onTickStart} whenever the tick counter
 * goes backwards or a different thread starts ticking.
 */
public final class SessionState {
    private SessionState() {
    }

    /**
     * Start-of-session and mid-session reset. The queues that hold work for chunks already loaded are kept: "server
     * starting" fires after the spawn area was generated, and those chunks carry populate-light records and deferred
     * populates that only these queues can finish. Clearing them left the records attached with no owner, so the chunks
     * never got their light and were never sent. {@link #resetAll} clears them when the server stops.
     */
    public static void reset(String reason) {
        reset(reason, false);
    }

    /** Server stopped: everything, including the queues that belong to the chunks of the finished session. */
    public static void resetAll(String reason) {
        reset(reason, true);
    }

    private static void reset(String reason, boolean queues) {
        ChunkSteward.LOGGER.info("session state reset ({})", reason);
        TickMonitor.reset();
        ChunkThrottle.reset();
        StageGate.reset();
        if (queues) {
            PopulateQueue.reset();
        }
        ChunkHolds.reset();
        IdlePreload.reset();
        Stage2Pregen.reset();
        Hotspots.reset();
        PlayerMotion.reset();
        Warmup.reset();
        GeneratedCache.reset();
        RandomTickGuard.onTickStart();
        Diagnostics.reset();
        if (queues) {
            TerrainPipeline.reset();
        } else {
            TerrainPipeline.resetForNewSession();
        }
        if (queues) {
            PopulateHoldQueue.reset();
            LightQueue.reset();
        }
        TailFix.reset();
        LightAudit.reset();
    }
}
