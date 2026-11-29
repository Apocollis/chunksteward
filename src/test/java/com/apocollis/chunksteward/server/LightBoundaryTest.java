package com.apocollis.chunksteward.server;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LightBoundaryTest {

    @Test
    void opaqueRingCellsAreNeverFlagged() {
        assertFalse(LightBoundary.isSkyWrong(0, 15, 0, 15));
        assertFalse(LightBoundary.isSkyWrong(15, 0, 14, 15));
        assertFalse(LightBoundary.isBlockWrong(0, 15, 0, 15));
        assertFalse(LightBoundary.isBlockWrong(15, 0, 14, 255));
    }

    @Test
    void airRingUsesStepOfOne() {
        assertTrue(LightBoundary.isSkyWrong(0, 10, 8, 0));
        assertFalse(LightBoundary.isSkyWrong(0, 10, 9, 0));

        assertTrue(LightBoundary.isSkyWrong(12, 8, 11, 0));
        assertFalse(LightBoundary.isSkyWrong(12, 12, 11, 0));
        assertFalse(LightBoundary.isSkyWrong(12, 8, 10, 0));

        assertTrue(LightBoundary.isBlockWrong(0, 14, 12, 0));
        assertFalse(LightBoundary.isBlockWrong(0, 14, 13, 0));
        assertTrue(LightBoundary.isBlockWrong(14, 10, 13, 0));
        assertFalse(LightBoundary.isBlockWrong(14, 14, 13, 0));
    }

    @Test
    void translucentRingUsesOpacityAsStep() {
        assertTrue(LightBoundary.isSkyWrong(0, 10, 6, 3));
        assertFalse(LightBoundary.isSkyWrong(0, 10, 7, 3));

        assertTrue(LightBoundary.isBlockWrong(12, 9, 9, 3));
        assertFalse(LightBoundary.isBlockWrong(12, 9, 8, 3));
        assertFalse(LightBoundary.isBlockWrong(12, 12, 9, 3));
    }
}
