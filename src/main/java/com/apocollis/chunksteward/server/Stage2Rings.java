package com.apocollis.chunksteward.server;

/**
 * Which ring of a hotspot stage 2 works on next, kept free of Minecraft types so it is unit-tested.
 *
 * <p>An ordinary hotspot generates every terrain ring out to its terrain radius and then populates every ring (two
 * passes). A <b>home</b> advances as a wavefront instead: terrain ring {@code r + 1}, then populate ring {@code r}, then
 * terrain ring {@code r + 2}, and so on, so the rings near the home are fully populated long before the outer band is
 * generated. Populate ring {@code r} needs its +x/+z neighbours (ring {@code r + 1}) loaded, which the order guarantees.
 */
final class Stage2Rings {
    static final int TERRAIN = 0;
    static final int POPULATE = 1;

    private Stage2Rings() {
    }

    /** The populated radius of a hotspot. */
    static int fullRadius(boolean home, int radiusFull, int homeRadius) {
        return home ? homeRadius : radiusFull;
    }

    /** The terrain radius of a hotspot: past the populated radius by at least one ring. */
    static int terrainRadius(boolean home, int radiusFull, int radiusTerrain, int homeRadius) {
        return home ? homeRadius + 1 : Math.max(radiusTerrain, radiusFull + 1);
    }

    static boolean done(int terrainRing, int popRing, int terrainRadius, int fullRadius) {
        return terrainRing >= terrainRadius && popRing >= fullRadius;
    }

    /** {@code {phase, ring}} of the next ring, or null when the hotspot is finished. */
    static int[] next(boolean home, int terrainRing, int popRing, int terrainRadius, int fullRadius) {
        if (done(terrainRing, popRing, terrainRadius, fullRadius)) {
            return null;
        }
        boolean terrainFirst;
        if (home) {
            terrainFirst = terrainRing < terrainRadius && (popRing >= fullRadius || popRing >= terrainRing - 1);
        } else {
            terrainFirst = terrainRing < terrainRadius;
        }
        return terrainFirst ? new int[] {TERRAIN, terrainRing + 1} : new int[] {POPULATE, popRing + 1};
    }
}
