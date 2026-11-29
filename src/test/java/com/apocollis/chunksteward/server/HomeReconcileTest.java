package com.apocollis.chunksteward.server;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HomeReconcileTest {
    private static long pack(int x, int z) {
        return (x & 0xFFFFFFFFL) | ((long) z << 32);
    }

    private static HomeReconcile.Existing e(int id, int x, int z, boolean api, boolean home) {
        return new HomeReconcile.Existing(id, x, z, api, home);
    }

    @Test
    void packedChunksUnpackWithNegativeCoordinates() {
        long p = pack(-5, -9);
        assertEquals(-5, HomeReconcile.chunkX(p));
        assertEquals(-9, HomeReconcile.chunkZ(p));
    }

    @Test
    void anUncoveredHomeGetsAHotspotAndTwoCloseHomesShareOne() {
        HomeReconcile.Plan plan = HomeReconcile.plan(new ArrayList<HomeReconcile.Existing>(),
                new long[] {pack(100, 100), pack(103, 101), pack(-50, 7)}, 8);
        assertEquals(2, plan.adds.size());
        assertTrue(plan.mark.isEmpty() && plan.remove.isEmpty() && plan.unmark.isEmpty());
    }

    @Test
    void aHotspotOfAnySourceWithinTheMergeRadiusIsMarkedHomeNotDuplicated() {
        List<HomeReconcile.Existing> existing = new ArrayList<HomeReconcile.Existing>();
        existing.add(e(1, 100, 100, false, false)); // a bed hotspot
        HomeReconcile.Plan plan = HomeReconcile.plan(existing, new long[] {pack(104, 96)}, 8);
        assertTrue(plan.adds.isEmpty());
        assertEquals(1, plan.mark.size());
        assertEquals(1, (int) plan.mark.get(0));
    }

    @Test
    void aHomeNoLongerReportedLosesTheMarkAndAnApiHotspotIsRemoved() {
        List<HomeReconcile.Existing> existing = new ArrayList<HomeReconcile.Existing>();
        existing.add(e(1, 0, 0, true, true));    // created by the API
        existing.add(e(2, 50, 50, false, true)); // a dwell hotspot that was marked
        existing.add(e(3, 90, 90, false, false)); // never a home: untouched
        HomeReconcile.Plan plan = HomeReconcile.plan(existing, new long[0], 8);
        assertEquals(1, plan.remove.size());
        assertEquals(1, (int) plan.remove.get(0));
        assertEquals(1, plan.unmark.size());
        assertEquals(2, (int) plan.unmark.get(0));
    }

    @Test
    void aSecondIdenticalReportChangesNothing() {
        List<HomeReconcile.Existing> existing = new ArrayList<HomeReconcile.Existing>();
        existing.add(e(1, 100, 100, true, true));
        HomeReconcile.Plan plan = HomeReconcile.plan(existing, new long[] {pack(100, 100)}, 8);
        assertTrue(plan.empty());
    }
}
