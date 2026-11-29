package com.apocollis.chunksteward.server;

/**
 * Pure boundary-cell predicate for {@link LightAdapter}: decides whether a fixed cell in the 1-column border ring
 * around a computed 2x2 light tile needs a server-side {@code checkLightFor} because the inside border cell changed.
 */
final class LightBoundary {
    private LightBoundary() {
    }

    /**
     * True when the ring cell's sky light is inconsistent with the inside border cell after a worker sky pass: either
     * too dark for the new inside value, or likely lit by the old inside value which has now dropped.
     *
     * <p>Opaque ring cells ({@code ringOpacity >= 15}) receive no sky light from neighbours and never need a check.
     */
    static boolean isSkyWrong(int oldInside, int newInside, int ringLight, int ringOpacity) {
        return isWrong(oldInside, newInside, ringLight, ringOpacity);
    }

    /**
     * True when the ring cell's block light is inconsistent with the inside border cell after a worker block pass.
     *
     * <p>Opaque ring cells ({@code ringOpacity >= 15}) receive no block light from neighbours (and opaque emitters keep
     * their own emission) and never need a check.
     */
    static boolean isBlockWrong(int oldInside, int newInside, int ringLight, int ringOpacity) {
        return isWrong(oldInside, newInside, ringLight, ringOpacity);
    }

    private static boolean isWrong(int oldInside, int newInside, int ringLight, int ringOpacity) {
        if (ringOpacity >= 15) {
            return false;
        }
        int step = Math.max(1, ringOpacity);
        return newInside - step > ringLight
                || (oldInside - step == ringLight && newInside < oldInside);
    }
}
