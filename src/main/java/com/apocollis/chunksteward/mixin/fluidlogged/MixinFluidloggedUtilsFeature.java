package com.apocollis.chunksteward.mixin.fluidlogged;

import com.apocollis.chunksteward.server.FeatureHooks;
import git.jbredwards.fluidlogged_api.api.util.FluidState;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Fluidlogged API's {@code setFluidState_Internal} writes the fluid state into the live chunk's capability, sends a
 * packet, runs {@code onBlockAdded} and relights, then calls {@code World.markAndNotifyBlock}. From a feature job that
 * wrote the live capability from a worker before the job aborted (and made 719 of 983 fallbacks in the 2026-11-23
 * flight). In a job the call is kept in the journal and replayed on the server thread instead. Both public overloads
 * funnel into this one. The config is queued only when the Fluidlogged API is loaded.
 */
@Mixin(targets = "git.jbredwards.fluidlogged_api.api.util.FluidloggedUtils", remap = false)
public abstract class MixinFluidloggedUtilsFeature {

    @Inject(method = "setFluidState_Internal(Lnet/minecraft/world/World;Lnet/minecraft/world/chunk/Chunk;"
            + "Lnet/minecraft/block/state/IBlockState;Lnet/minecraft/util/math/BlockPos;"
            + "Lgit/jbredwards/fluidlogged_api/api/util/FluidState;ZI)V",
            at = @At("HEAD"), cancellable = true, remap = false)
    private static void chunksteward$journalFluid(World world, Chunk chunk, IBlockState state, BlockPos pos,
                                                  FluidState fluid, boolean check, int flags, CallbackInfo ci) {
        if (FeatureHooks.fluidWrite(pos, state, fluid, check, flags)) {
            ci.cancel();
        }
    }
}
