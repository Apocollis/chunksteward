package com.apocollis.chunksteward.server;

import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpawnPrepOrderTest {

    @Test
    void theOrderIsVanillasRasterOfTwentyFiveBySeventeen() {
        long[] order = SpawnPrepOrder.positions(8, 8);
        assertEquals(625, order.length);
        // x outer, z inner: the first row runs along z from -12 to +12 chunks around the spawn chunk (0, 0).
        assertEquals(ChunkLong.pack(-12, -12), order[0]);
        assertEquals(ChunkLong.pack(-12, -11), order[1]);
        assertEquals(ChunkLong.pack(-12, 12), order[24]);
        assertEquals(ChunkLong.pack(-11, -12), order[25]);
        assertEquals(ChunkLong.pack(12, 12), order[624]);
    }

    @Test
    void theSpawnPointIsFlooredIntoItsChunk() {
        long[] order = SpawnPrepOrder.positions(-1, -17);
        // block -1 is chunk -1, block -17 is chunk -2
        assertEquals(ChunkLong.pack(-13, -14), order[0]);
    }

    @Test
    void theWindowIsTheNextChunksThatNeedAJob() {
        long[] order = SpawnPrepOrder.positions(8, 8);
        List<int[]> window = SpawnPrepOrder.window(order, 0, 3, (x, z) -> false);
        assertEquals(3, window.size());
        assertEquals(-12, window.get(0)[0]);
        assertEquals(-11, window.get(0)[1]);
        assertEquals(-9, window.get(2)[1]);
    }

    @Test
    void finishedChunksAreSkippedButTheScanIsBounded() {
        long[] order = SpawnPrepOrder.positions(8, 8);
        List<int[]> some = SpawnPrepOrder.window(order, -1, 2, (x, z) -> z == -12 || z == -11);
        assertEquals(2, some.size());
        assertEquals(-10, some.get(0)[1]);
        List<int[]> none = SpawnPrepOrder.window(order, -1, 2, (x, z) -> true);
        assertTrue(none.isEmpty());
    }

    @Test
    void theWindowStopsAtTheEndOfTheList() {
        long[] order = SpawnPrepOrder.positions(8, 8);
        assertTrue(SpawnPrepOrder.window(order, 624, 16, (x, z) -> false).isEmpty());
        assertEquals(1, SpawnPrepOrder.window(order, 623, 16, (x, z) -> false).size());
    }
}
