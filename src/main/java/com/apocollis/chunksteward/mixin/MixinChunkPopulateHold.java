package com.apocollis.chunksteward.mixin;

import com.apocollis.chunksteward.server.PopulateHold;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.gen.IChunkGenerator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Scope and holds for {@link PopulateHold} (Chunk Steward's populate light hold, {@code features.populateHold}): the
 * scope begins at populate's opening {@code checkLight()} call and ends at its return, the opening check is skipped for
 * a populating or held chunk, {@code relightBlock} is recorded inside the scope, and the height getters replay a pending
 * column. Priority 500 so these hooks run before Depths Update's (1000), which cancels vanilla for extended dimensions.
 * Each hook is one field read while the hold is off.
 */
@Mixin(value = Chunk.class, priority = 500)
public abstract class MixinChunkPopulateHold implements PopulateHold.Pending {

    @Shadow
    private boolean isTerrainPopulated;

    @Shadow
    private void relightBlock(int x, int y, int z) {
    }

    @Unique
    private PopulateHold.Record chunksteward$pending;

    @Override
    public PopulateHold.Record chunksteward$pending() {
        return this.chunksteward$pending;
    }

    @Override
    public void chunksteward$setPending(PopulateHold.Record record) {
        this.chunksteward$pending = record;
    }

    @Override
    public void chunksteward$markTerrainPopulated() {
        this.isTerrainPopulated = true;
    }

    @Override
    public void chunksteward$relightBlockReplay(int x, int y, int z) {
        this.relightBlock(x, y, z);
    }

    /** At the opening {@code checkLight()}, not the head: a populate Chunk Steward cancels at the head never returns here. */
    @Inject(method = "populate(Lnet/minecraft/world/gen/IChunkGenerator;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/chunk/Chunk;checkLight()V"))
    private void chunksteward$holdBegin(IChunkGenerator generator, CallbackInfo ci) {
        if (PopulateHold.enabled()) {
            Chunk self = (Chunk) (Object) this;
            PopulateHold.begin(self.getWorld(), self);
        }
    }

    @Inject(method = "populate(Lnet/minecraft/world/gen/IChunkGenerator;)V", at = @At("RETURN"))
    private void chunksteward$holdEnd(IChunkGenerator generator, CallbackInfo ci) {
        if (PopulateHold.enabled()) {
            PopulateHold.end((Chunk) (Object) this);
        }
    }

    @Inject(method = "checkLight()V", at = @At("HEAD"), cancellable = true)
    private void chunksteward$holdCheckLight(CallbackInfo ci) {
        if (PopulateHold.enabled() && PopulateHold.onCheckLight((Chunk) (Object) this)) {
            ci.cancel();
        }
    }

    @Inject(method = "relightBlock(III)V", at = @At("HEAD"), cancellable = true)
    private void chunksteward$holdRelight(int x, int y, int z, CallbackInfo ci) {
        if (PopulateHold.enabled() && PopulateHold.onRelight((Chunk) (Object) this, x, y, z)) {
            ci.cancel();
        }
    }

    @Inject(method = "getHeightValue(II)I", at = @At("HEAD"))
    private void chunksteward$heightRead(int x, int z, CallbackInfoReturnable<Integer> cir) {
        if (this.chunksteward$pending != null) {
            PopulateHold.onHeightRead((Chunk) (Object) this, x, z);
        }
    }

    @Inject(method = "getPrecipitationHeight(Lnet/minecraft/util/math/BlockPos;)Lnet/minecraft/util/math/BlockPos;",
            at = @At("HEAD"))
    private void chunksteward$precipitationRead(BlockPos pos, CallbackInfoReturnable<BlockPos> cir) {
        if (this.chunksteward$pending != null) {
            PopulateHold.onHeightRead((Chunk) (Object) this, pos.getX() & 15, pos.getZ() & 15);
        }
    }
}
