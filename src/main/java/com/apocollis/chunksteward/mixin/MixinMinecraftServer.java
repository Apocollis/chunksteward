package com.apocollis.chunksteward.mixin;

import com.apocollis.chunksteward.server.FeatureLane;
import com.apocollis.chunksteward.server.LightAudit;
import com.apocollis.chunksteward.server.LightQueue;
import com.apocollis.chunksteward.server.PopulateHoldQueue;
import com.apocollis.chunksteward.server.SpawnPrep;
import com.apocollis.chunksteward.server.TickMonitor;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Brackets one server tick (work time only, not the sleep between ticks) and notes every world save.
 * {@code tick()} is {@code func_71217_p}; {@code saveAllWorlds} is {@code func_71267_a}.
 */
@Mixin(MinecraftServer.class)
public abstract class MixinMinecraftServer {

    @Inject(method = "tick()V", at = @At("HEAD"))
    private void chunksteward$tickStart(CallbackInfo ci) {
        TickMonitor.onTickStart(((MinecraftServer) (Object) this).getTickCounter());
    }

    @Inject(method = "tick()V", at = @At("RETURN"))
    private void chunksteward$tickEnd(CallbackInfo ci) {
        TickMonitor.onTickEnd();
    }

    /** Staged populate and light hold: finish every pending job and light replay before the worlds are saved and unloaded. */
    @Inject(method = "stopServer()V", at = @At("HEAD"))
    private void chunksteward$stop(CallbackInfo ci) {
        FeatureLane.drainAll();
        PopulateHoldQueue.flushAll();
        LightQueue.reset();
        LightAudit.reset();
    }

    /** Spawn prep on the workers: see {@link SpawnPrep}. */
    @Inject(method = "initialWorldChunkLoad()V", at = @At("HEAD"))
    private void chunksteward$prepStart(CallbackInfo ci) {
        SpawnPrep.begin((MinecraftServer) (Object) this);
    }

    @Inject(method = "initialWorldChunkLoad()V", at = @At("RETURN"))
    private void chunksteward$prepEnd(CallbackInfo ci) {
        SpawnPrep.end((MinecraftServer) (Object) this);
    }

    @Inject(method = "saveAllWorlds(Z)V", at = @At("HEAD"))
    private void chunksteward$saveStart(boolean isSilent, CallbackInfo ci) {
        TickMonitor.onSave();
    }
}
