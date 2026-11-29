package com.apocollis.chunksteward.server;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Stage2RingsTest {

    @Test
    void anOrdinaryHotspotDoesAllTerrainRingsThenAllPopulateRings() {
        int rt = Stage2Rings.terrainRadius(false, 2, 3, 9);
        int rf = Stage2Rings.fullRadius(false, 2, 9);
        assertEquals(3, rt);
        assertEquals(2, rf);
        int terrain = -1;
        int pop = -1;
        StringBuilder order = new StringBuilder();
        for (int[] n = Stage2Rings.next(false, terrain, pop, rt, rf); n != null; n = Stage2Rings.next(false, terrain, pop, rt, rf)) {
            order.append(n[0] == Stage2Rings.TERRAIN ? 'T' : 'P').append(n[1]).append(' ');
            if (n[0] == Stage2Rings.TERRAIN) {
                terrain = n[1];
            } else {
                pop = n[1];
            }
        }
        assertEquals("T0 T1 T2 T3 P0 P1 P2 ", order.toString());
    }

    @Test
    void aHomeIsAWavefrontInnerRingsFirst() {
        int rt = Stage2Rings.terrainRadius(true, 20, 30, 3);
        int rf = Stage2Rings.fullRadius(true, 20, 3);
        assertEquals(4, rt);
        assertEquals(3, rf);
        int terrain = -1;
        int pop = -1;
        StringBuilder order = new StringBuilder();
        for (int[] n = Stage2Rings.next(true, terrain, pop, rt, rf); n != null; n = Stage2Rings.next(true, terrain, pop, rt, rf)) {
            order.append(n[0] == Stage2Rings.TERRAIN ? 'T' : 'P').append(n[1]).append(' ');
            // Populate ring r needs ring r + 1 generated (its +x and +z neighbours).
            if (n[0] == Stage2Rings.POPULATE) {
                assertTrue(terrain >= n[1] + 1, "populate ring " + n[1] + " before terrain ring " + (n[1] + 1));
                pop = n[1];
            } else {
                terrain = n[1];
            }
        }
        assertEquals("T0 T1 P0 T2 P1 T3 P2 T4 P3 ", order.toString());
        assertNull(Stage2Rings.next(true, rt, rf, rt, rf));
    }

    @Test
    void aFinishedOrdinaryHotspotMarkedHomeContinuesOutward() {
        // Ordinary progress: terrain ring 30, populate ring 20. As a home of radius 30 it populates 21..29, then terrain 31, then 30.
        int rt = Stage2Rings.terrainRadius(true, 20, 30, 30);
        int rf = Stage2Rings.fullRadius(true, 20, 30);
        int terrain = 30;
        int pop = 20;
        int[] n = Stage2Rings.next(true, terrain, pop, rt, rf);
        assertEquals(Stage2Rings.POPULATE, n[0]);
        assertEquals(21, n[1]);
        pop = 29;
        n = Stage2Rings.next(true, terrain, pop, rt, rf);
        assertEquals(Stage2Rings.TERRAIN, n[0]);
        assertEquals(31, n[1]);
        terrain = 31;
        n = Stage2Rings.next(true, terrain, pop, rt, rf);
        assertEquals(Stage2Rings.POPULATE, n[0]);
        assertEquals(30, n[1]);
    }
}
