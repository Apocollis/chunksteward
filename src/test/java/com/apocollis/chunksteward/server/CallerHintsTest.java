package com.apocollis.chunksteward.server;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CallerHintsTest {
    private static final long TTL = 10_000L;

    @Test
    void radiusOneNotesTheEightNeighboursNotTheCentre() {
        CallerHints hints = new CallerHints();
        hints.note(0, 5, 5, 1, 0L, TTL);
        assertEquals(8, hints.size());
        for (int[] cell : hints.collect(100, 1L, (d, x, z) -> false)) {
            assertTrue(!(cell[1] == 5 && cell[2] == 5));
        }
    }

    @Test
    void radiusZeroIsOff() {
        CallerHints hints = new CallerHints();
        hints.note(0, 5, 5, 0, 0L, TTL);
        assertEquals(0, hints.size());
    }

    @Test
    void nearestToTheLastChunkComeFirstAndTheLimitHolds() {
        CallerHints hints = new CallerHints();
        hints.note(0, 0, 0, 2, 0L, TTL);
        List<int[]> two = hints.collect(2, 1L, (d, x, z) -> false);
        assertEquals(2, two.size());
        for (int[] cell : two) {
            assertEquals(1, Math.max(Math.abs(cell[1]), Math.abs(cell[2])));
        }
    }

    @Test
    void expiredAndSkippedCellsAreForgotten() {
        CallerHints hints = new CallerHints();
        hints.note(0, 0, 0, 1, 0L, TTL);
        List<int[]> live = hints.collect(100, 1L, (d, x, z) -> x == 1 && z == 1);
        assertEquals(7, live.size());
        assertEquals(7, hints.size());
        assertEquals(0, hints.collect(100, TTL + 1, (d, x, z) -> false).size());
        assertEquals(0, hints.size());
    }

    @Test
    void noteAgainRefreshesAndTheMapIsCapped() {
        CallerHints hints = new CallerHints();
        for (int i = 0; i < 100; i++) {
            hints.note(0, i * 10, 0, 3, 0L, TTL);
        }
        assertTrue(hints.size() <= CallerHints.CAP);
        hints.note(0, 995, 0, 1, 0L, TTL);
        assertTrue(hints.size() <= CallerHints.CAP);
    }
}
