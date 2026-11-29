package com.apocollis.chunksteward.server;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Reconciles the home chunks a mod reports ({@code ChunkStewardAPI.setHomeHotspots}) with a dimension's hotspots. Pure
 * (no Minecraft types) so it is unit-tested. A home chunk covered by a hotspot within the merge radius, of any source,
 * marks that hotspot {@code home}; an uncovered one gets a new API hotspot; a hotspot marked home whose chunk is no longer
 * reported loses the mark, and is removed if it was created by the API.
 */
final class HomeReconcile {
    /** Existing hotspot as the planner sees it. */
    static final class Existing {
        final int id;
        final int x;
        final int z;
        final boolean api;
        final boolean home;

        Existing(int id, int x, int z, boolean api, boolean home) {
            this.id = id;
            this.x = x;
            this.z = z;
            this.api = api;
            this.home = home;
        }
    }

    static final class Plan {
        /** New API hotspots to create, {@code {chunkX, chunkZ}}. */
        final List<int[]> adds = new ArrayList<int[]>();
        final List<Integer> mark = new ArrayList<Integer>();
        final List<Integer> unmark = new ArrayList<Integer>();
        final List<Integer> remove = new ArrayList<Integer>();

        boolean empty() {
            return adds.isEmpty() && mark.isEmpty() && unmark.isEmpty() && remove.isEmpty();
        }
    }

    private HomeReconcile() {
    }

    static int chunkX(long packed) {
        return (int) packed;
    }

    static int chunkZ(long packed) {
        return (int) (packed >> 32);
    }

    static Plan plan(List<Existing> existing, long[] homes, int mergeRadius) {
        Plan plan = new Plan();
        Set<Integer> keep = new HashSet<Integer>();
        for (long packed : homes) {
            int cx = chunkX(packed);
            int cz = chunkZ(packed);
            Existing covering = null;
            for (Existing e : existing) {
                if (Math.abs(e.x - cx) <= mergeRadius && Math.abs(e.z - cz) <= mergeRadius) {
                    covering = e;
                    break;
                }
            }
            if (covering != null) {
                keep.add(covering.id);
                if (!covering.home && !plan.mark.contains(covering.id)) {
                    plan.mark.add(covering.id);
                }
                continue;
            }
            boolean pending = false;
            for (int[] add : plan.adds) {
                if (Math.abs(add[0] - cx) <= mergeRadius && Math.abs(add[1] - cz) <= mergeRadius) {
                    pending = true;
                    break;
                }
            }
            if (!pending) {
                plan.adds.add(new int[] {cx, cz});
            }
        }
        for (Existing e : existing) {
            if (e.home && !keep.contains(e.id)) {
                if (e.api) {
                    plan.remove.add(e.id);
                } else {
                    plan.unmark.add(e.id);
                }
            }
        }
        return plan;
    }
}
