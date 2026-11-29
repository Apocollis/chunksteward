package com.apocollis.chunksteward.server;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LightGateTest {

    @Test
    void tilesAreAlignedPairsAndNegativeChunksFloor() {
        assertEquals(0, LightGate.tile(0));
        assertEquals(0, LightGate.tile(1));
        assertEquals(1, LightGate.tile(2));
        assertEquals(-1, LightGate.tile(-1));
        assertEquals(-1, LightGate.tile(-2));
        assertEquals(-2, LightGate.tile(-3));
        assertEquals(-2, LightGate.first(-1));
        assertEquals(4, LightGate.first(2));
    }

    @Test
    void aWindowOnAnAlignedCornerTouchesOneTile() {
        int[][] tiles = LightGate.tilesTouched(4, 6);
        assertEquals(1, tiles.length);
        assertArrayEquals(new int[] {2, 3}, tiles[0]);
    }

    @Test
    void aWindowOffsetOnOneAxisTouchesTwoTilesAndOnBothFour() {
        assertEquals(2, LightGate.tilesTouched(5, 6).length);
        assertEquals(2, LightGate.tilesTouched(4, 7).length);
        int[][] four = LightGate.tilesTouched(5, 7);
        assertEquals(4, four.length);
        assertArrayEquals(new int[] {2, 3}, four[0]);
        assertArrayEquals(new int[] {2, 4}, four[1]);
        assertArrayEquals(new int[] {3, 3}, four[2]);
        assertArrayEquals(new int[] {3, 4}, four[3]);
    }

    @Test
    void negativeWindowsTouchTheRightTiles() {
        int[][] tiles = LightGate.tilesTouched(-1, -2);
        assertEquals(2, tiles.length);
        assertArrayEquals(new int[] {-1, -1}, tiles[0]);
        assertArrayEquals(new int[] {0, -1}, tiles[1]);
    }

    @Test
    void theGateOpensOnlyWithEveryChunkPopulatedAndNoneHeld() {
        assertTrue(LightGate.blocksFinal(true, false));
        assertFalse(LightGate.blocksFinal(false, false));
        assertFalse(LightGate.blocksFinal(true, true));
    }

    @Test
    void aWaitingChunkRunsOnTheTimeoutEvenWithTheGateClosed() {
        assertFalse(LightGate.shouldRun(false, 59, 60));
        assertTrue(LightGate.shouldRun(false, 60, 60));
        assertTrue(LightGate.shouldRun(true, 0, 60));
    }

    @Test
    void retriesAreBoundedAndAnUnrunnableTileIsAbandonedLate() {
        assertTrue(LightGate.shouldRetry(1, 3));
        assertTrue(LightGate.shouldRetry(2, 3));
        assertFalse(LightGate.shouldRetry(3, 3));
        assertFalse(LightGate.shouldAbandon(1199, 60));
        assertTrue(LightGate.shouldAbandon(1200, 60));
    }

    @Test
    void nonStagedAndUnlitExpectationChunksDoNotWaitForLightPassSettle() {
        assertFalse(LightGate.shouldWaitForLightPass(false, true, true, false, true, 0, 100, 300));
        assertFalse(LightGate.shouldWaitForLightPass(true, false, true, false, true, 0, 100, 300));
        assertFalse(LightGate.shouldWaitForLightPass(true, true, false, false, true, 0, 100, 300));
        assertFalse(LightGate.shouldWaitForLightPass(true, true, false, false, false, 0, 100, 300));
        assertFalse(LightGate.shouldWaitForLightPass(true, true, true, true, false, 601, 100, 300));
    }

    @Test
    void stagedChunksWaitWithinNearSettleAndWhenDistantSettleEnabled() {
        assertTrue(LightGate.shouldWaitForLightPass(true, true, true, false, true, 99, 100, 300));
        assertFalse(LightGate.shouldWaitForLightPass(true, true, true, false, true, 100, 100, 300));
        assertTrue(LightGate.shouldWaitForLightPass(true, true, true, false, false, 500, 100, 300));
        assertFalse(LightGate.shouldWaitForLightPass(true, true, true, false, false, 0, 100, 0));
    }
}
