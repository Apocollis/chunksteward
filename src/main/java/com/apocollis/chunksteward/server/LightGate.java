package com.apocollis.chunksteward.server;

/**
 * The rules of the separate light pass, kept free of Minecraft types so they are unit-tested. The unit is an aligned
 * tile of 2x2 chunks (tile {@code t} covers chunks {@code 2t} and {@code 2t + 1}), so every chunk is in exactly one
 * tile and is lit by one pass. A tile's blocks are final when the populates that write them have been applied: a
 * populate of chunk P writes chunks P and P + (1, 1), so the tile's four chunks are written by the populates of the 3x3
 * chunks {@code 2t - 1 .. 2t + 1} on each axis.
 */
final class LightGate {
    private LightGate() {
    }

    /** The tile index of a chunk coordinate. */
    static int tile(int chunk) {
        return chunk >> 1;
    }

    /** First chunk of a tile. */
    static int first(int tile) {
        return tile << 1;
    }

    /**
     * The tiles a job's 2x2 write window (chunks {@code cx .. cx + 1}, {@code cz .. cz + 1}) touches, as
     * {@code {tileX, tileZ}} pairs: one, two or four.
     */
    static int[][] tilesTouched(int cx, int cz) {
        int x0 = tile(cx);
        int x1 = tile(cx + 1);
        int z0 = tile(cz);
        int z1 = tile(cz + 1);
        int nx = x1 == x0 ? 1 : 2;
        int nz = z1 == z0 ? 1 : 2;
        int[][] out = new int[nx * nz][];
        int i = 0;
        for (int a = 0; a < nx; a++) {
            for (int b = 0; b < nz; b++) {
                out[i++] = new int[] {x0 + a, z0 + b};
            }
        }
        return out;
    }

    /** Blocks are final: every chunk of the 3x3 around the tile is loaded and populated, and no staged job holds one. */
    static boolean blocksFinal(boolean allLoadedAndPopulated, boolean anyHeld) {
        return allLoadedAndPopulated && !anyHeld;
    }

    /** Run the pass now: the gate is open, or the chunk has waited {@code waitTicks} (a player is waiting for it). */
    static boolean shouldRun(boolean gateOpen, int ageTicks, int waitTicks) {
        return gateOpen || ageTicks >= waitTicks;
    }

    /** A dropped pass is queued again until it has been tried {@code max} times in all. */
    static boolean shouldRetry(int attempts, int max) {
        return attempts < max;
    }

    /** Give up on a tile that never became runnable (a chunk of its window is not loaded): after this many wait periods. */
    static boolean shouldAbandon(int ageTicks, int waitTicks) {
        return ageTicks >= waitTicks * 20;
    }

    /**
     * Separate-light settle hold in {@link PopulateHoldQueue}: only wait while staged populate is enabled, separate
     * light is on, and a staged job, light-queue entry, or post-populate light audit is actually pending for this
     * chunk or a neighbour (non-staged dimensions and fallback chunks drain immediately).
     */
    static boolean shouldWaitForLightPass(boolean featuresEnabled, boolean separateLight,
                                          boolean expectingWorkerLight, boolean old, boolean priority,
                                          long age, int nearSettleTicks, int settleTicks) {
        if (old || !featuresEnabled || !separateLight || !expectingWorkerLight) {
            return false;
        }
        return priority ? age < nearSettleTicks : settleTicks > 0;
    }
}
