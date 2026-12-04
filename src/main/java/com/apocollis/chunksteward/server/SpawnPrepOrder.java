package com.apocollis.chunksteward.server;

import java.util.ArrayList;
import java.util.List;

/**
 * The chunks vanilla's {@code MinecraftServer.initialWorldChunkLoad} asks for, in its order, and the window of them
 * ahead of the one being generated. Pure; {@link SpawnPrep} drives it.
 */
final class SpawnPrepOrder {
    static final int SIDE = 25;

    interface Skip {
        /** True when the chunk needs no job (loaded, on disk, or already finished). */
        boolean skip(int x, int z);
    }

    private SpawnPrepOrder() {
    }

    /** {@code for x in -192..192 step 16, for z in -192..192 step 16: chunk (spawnX + x >> 4, spawnZ + z >> 4)}. */
    static long[] positions(int spawnX, int spawnZ) {
        long[] out = new long[SIDE * SIDE];
        int n = 0;
        for (int dx = -192; dx <= 192; dx += 16) {
            for (int dz = -192; dz <= 192; dz += 16) {
                out[n++] = ChunkLong.pack((spawnX + dx) >> 4, (spawnZ + dz) >> 4);
            }
        }
        return out;
    }

    /**
     * Up to {@code size} chunks after index {@code after}, in order, that {@code skip} does not reject. Scans at most
     * {@code 4 * size} entries so a long run of finished chunks cannot make the call expensive.
     */
    static List<int[]> window(long[] order, int after, int size, Skip skip) {
        List<int[]> out = new ArrayList<int[]>(size);
        int limit = Math.min(order.length, after + 1 + size * 4);
        for (int i = after + 1; i < limit && out.size() < size; i++) {
            int x = ChunkLong.x(order[i]);
            int z = ChunkLong.z(order[i]);
            if (!skip.skip(x, z)) {
                out.add(new int[] {x, z});
            }
        }
        return out;
    }
}
