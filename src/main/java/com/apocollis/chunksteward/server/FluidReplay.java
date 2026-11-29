package com.apocollis.chunksteward.server;

import git.jbredwards.fluidlogged_api.api.util.FluidState;
import git.jbredwards.fluidlogged_api.api.util.FluidloggedUtils;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.WorldServer;

/**
 * Replays a Fluidlogged API fluid write a feature job recorded. Kept in its own class so the Fluidlogged classes load
 * only when a job actually recorded one (the mixin that records them is queued only when that mod is present).
 */
final class FluidReplay {
    private FluidReplay() {
    }

    static void replay(WorldServer world, BlockPos pos, IBlockState state, Object fluid, boolean check, int flags) {
        FluidloggedUtils.setFluidState_Internal(world, world.getChunk(pos), state, pos, (FluidState) fluid, check, flags);
    }
}
