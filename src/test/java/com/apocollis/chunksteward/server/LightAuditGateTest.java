package com.apocollis.chunksteward.server;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LightAuditGateTest {

    @Test
    void shouldRunRequiresIdleWorkersHealthyTickAndElapsedInterval() {
        assertTrue(LightAuditGate.shouldRun(true, true, 1.0, false, false, 21, 0, 0, 0, 20, 20));
        assertFalse(LightAuditGate.shouldRun(false, true, 1.0, false, false, 21, 0, 0, 0, 20, 20));
        assertFalse(LightAuditGate.shouldRun(true, false, 1.0, false, false, 21, 0, 0, 0, 20, 20));
        assertFalse(LightAuditGate.shouldRun(true, true, 0.99, false, false, 21, 0, 0, 0, 20, 20));
        assertFalse(LightAuditGate.shouldRun(true, true, 1.0, true, false, 21, 0, 0, 0, 20, 20));
        assertFalse(LightAuditGate.shouldRun(true, true, 1.0, false, true, 21, 0, 0, 0, 20, 20));
        assertFalse(LightAuditGate.shouldRun(true, true, 1.0, false, false, 20, 0, 0, 0, 20, 20));
        assertFalse(LightAuditGate.shouldRun(true, true, 1.0, false, false, 21, 1, 0, 0, 20, 20));
        assertFalse(LightAuditGate.shouldRun(true, true, 1.0, false, false, 21, 0, 1, 0, 20, 20));
        assertFalse(LightAuditGate.shouldRun(true, true, 1.0, false, false, 21, 0, 0, 1, 20, 20));
        assertFalse(LightAuditGate.shouldRun(true, true, 1.0, false, false, 21, 0, 0, 0, 19, 20));
    }

    @Test
    void windowSignatureDetectsChangesAndOrder() {
        int[] base = new int[16];
        for (int i = 0; i < 16; i++) {
            base[i] = i * 3 + 1;
        }
        long s0 = LightAuditGate.windowSignature(base);
        assertEquals(s0, LightAuditGate.windowSignature(base.clone()));

        for (int slot = 0; slot < 16; slot++) {
            int[] mutated = base.clone();
            mutated[slot]++;
            assertNotEquals(s0, LightAuditGate.windowSignature(mutated), "slot " + slot);
        }

        int[] swapped = base.clone();
        int tmp = swapped[0];
        swapped[0] = swapped[1];
        swapped[1] = tmp;
        assertNotEquals(s0, LightAuditGate.windowSignature(swapped));
    }

    @Test
    void cacheTracksFingerprintsInvalidatesNeighborsAndEvictsBoundedly() {
        LightAuditGate gate = new LightAuditGate();
        long sigA = LightAuditGate.windowSignature(new int[16]);
        long sigB = sigA ^ 1L;

        assertFalse(gate.isSeen(0, 2, 3, sigA));
        gate.record(0, 2, 3, sigA);
        assertTrue(gate.isSeen(0, 2, 3, sigA));
        assertFalse(gate.isSeen(0, 2, 3, sigB));

        gate.record(0, 1, 3, sigA);
        gate.record(0, 3, 3, sigA);
        gate.record(0, 2, 2, sigA);
        gate.record(0, 2, 4, sigA);
        gate.record(0, 3, 4, sigA);
        gate.record(1, 2, 3, sigA);

        gate.invalidateCardinalNeighbors(0, 2, 3);
        assertTrue(gate.isSeen(0, 2, 3, sigA));
        assertFalse(gate.isSeen(0, 1, 3, sigA));
        assertFalse(gate.isSeen(0, 3, 3, sigA));
        assertFalse(gate.isSeen(0, 2, 2, sigA));
        assertFalse(gate.isSeen(0, 2, 4, sigA));
        assertTrue(gate.isSeen(0, 3, 4, sigA));
        assertTrue(gate.isSeen(1, 2, 3, sigA));

        gate.clear(1);
        assertFalse(gate.isSeen(1, 2, 3, sigA));
        assertTrue(gate.isSeen(0, 3, 4, sigA));

        gate.reset();
        assertEquals(0, gate.size());

        for (int i = 0; i < LightAuditGate.MAX_SEEN + 50; i++) {
            gate.record(0, i, 0, sigA);
        }
        assertEquals(LightAuditGate.MAX_SEEN, gate.size());
        assertFalse(gate.isSeen(0, 0, 0, sigA));
        assertTrue(gate.isSeen(0, LightAuditGate.MAX_SEEN + 49, 0, sigA));
    }
}
