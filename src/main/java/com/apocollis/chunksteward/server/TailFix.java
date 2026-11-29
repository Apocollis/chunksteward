package com.apocollis.chunksteward.server;

import com.apocollis.chunksteward.ChunkSteward;
import com.apocollis.chunksteward.config.ChunkStewardConfig;
import net.minecraft.world.World;
import net.minecraftforge.common.DimensionManager;

import java.util.List;

/**
 * The debt book for RTG's skipped tail light fix (see {@link TailFixDebt}) and the glue to the server: skips are
 * recorded by {@code RtgFeatures}, light installs settle them ({@link PopulateScopes#lightInstalled}), and each tick end
 * runs the fixes whose light never came. The fix itself is registered by the RTG code, so this class names no RTG type.
 */
public final class TailFix {
    /** Runs RTG's {@code fixLightingAround} for the chunk. */
    public interface Fixer {
        void fix(World world, int chunkX, int chunkZ);
    }

    private static final TailFixDebt DEBT = new TailFixDebt();
    private static volatile Fixer fixer;

    private TailFix() {
    }

    public static void register(Fixer value) {
        fixer = value;
    }

    /** The tail fix for this chunk was skipped because a worker light pass will light it. */
    public static void owe(World world, int chunkX, int chunkZ) {
        FeatureStats.count(FeatureStats.TAIL_FIX_SKIPPED);
        DEBT.owe(world.provider.getDimension(), chunkX, chunkZ, TickMonitor.tick);
    }

    static void settle(World world, int chunkX, int chunkZ) {
        if (DEBT.size() > 0) {
            DEBT.settle(world.provider.getDimension(), chunkX, chunkZ);
        }
    }

    /** Server thread, tick end. */
    static void onTickEnd() {
        if (DEBT.size() == 0) {
            return;
        }
        Fixer run = fixer;
        List<int[]> due = DEBT.overdue(TickMonitor.tick, ChunkStewardConfig.features.rtgTailFixFallbackTicks);
        for (int[] cell : due) {
            World world = DimensionManager.getWorld(cell[0]);
            if (run == null || world == null || world.getChunkProvider().getLoadedChunk(cell[1], cell[2]) == null) {
                continue;
            }
            FeatureStats.count(FeatureStats.TAIL_FIX_LATE);
            try {
                run.fix(world, cell[1], cell[2]);
            } catch (Throwable failed) {
                ChunkSteward.LOGGER.warn("late RTG tail light fix failed at {},{}", cell[1], cell[2], failed);
            }
        }
    }

    static void reset() {
        DEBT.clear();
    }
}
