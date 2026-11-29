package com.apocollis.chunksteward.mixin.depths;

import net.minecraft.world.gen.ChunkProviderServer;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Depths Update wraps the generator call in {@code ChunkProviderServer.provideChunk} with a handler that, after the
 * generator returns, fills the deep band, carves caves and rivers, and rebuilds the sky light map on the server
 * thread. A terrain worker that already did all of that (see {@code DepthsBridge}) hands the finished chunk over here, so
 * the handler must not run again: the fill would overwrite the carved caves below Y 0.
 *
 * <p>CleanMix's regex target selector skips {@code @MixinMerged} methods when {@code maxMatchCount > 1}, so this
 * mixin acts as a priority-2000 anchor on {@code ChunkProviderServer}; {@code DepthsMixinPlugin.postApply} prepends the
 * {@code DepthsBridge.tryInstall} early-return directly to Depths' merged {@code *depthsupdate$onGenerateChunk*}
 * handler after Depths' priority-1000 mixin applies. The config is not required: if the patch does not apply, workers
 * do not run the Depths pass ({@code DepthsBridge} checks {@code DepthsMixinPlugin.isPatched()}) and nothing changes.
 */
@Mixin(value = ChunkProviderServer.class, priority = 2000)
public abstract class MixinDepthsProvide {
}
