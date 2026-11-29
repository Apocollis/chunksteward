package com.apocollis.chunksteward.mixin;

import com.apocollis.chunksteward.server.FeatureLane;
import com.apocollis.chunksteward.server.LightAudit;
import com.apocollis.chunksteward.server.LightQueue;
import com.apocollis.chunksteward.server.PopulateHoldQueue;
import net.minecraft.util.IProgressUpdate;
import net.minecraft.world.MinecraftException;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.DimensionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Drains staged populate work and flushes pending {@link PopulateHoldQueue} records before
 * {@link DimensionManager#unloadWorlds} calls {@code WorldServer.saveAllChunks}, because Forge saves the dimension's
 * chunks before firing {@code WorldEvent.Unload}.
 */
@Mixin(value = DimensionManager.class, remap = false)
public abstract class MixinDimensionManager {

    @Redirect(method = "unloadWorlds(Ljava/util/Hashtable;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/WorldServer;saveAllChunks(ZLnet/minecraft/util/IProgressUpdate;)V",
                    remap = true))
    private static void chunksteward$saveBeforeUnload(WorldServer world, boolean all, IProgressUpdate progress)
            throws MinecraftException {
        int dimension = world.provider.getDimension();
        FeatureLane.drain(dimension);
        PopulateHoldQueue.flushWorld(world);
        LightQueue.clear(dimension);
        LightAudit.clear(dimension);
        world.saveAllChunks(all, progress);
    }
}
