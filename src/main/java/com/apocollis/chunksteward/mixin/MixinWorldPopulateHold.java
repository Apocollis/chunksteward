package com.apocollis.chunksteward.mixin;

import com.apocollis.chunksteward.server.PopulateHold;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** {@code World.checkLight} is recorded by {@link PopulateHold} while a server-thread populate runs. Priority 500. */
@Mixin(value = World.class, priority = 500)
public abstract class MixinWorldPopulateHold {

    @Inject(method = "checkLight(Lnet/minecraft/util/math/BlockPos;)Z", at = @At("HEAD"), cancellable = true)
    private void chunksteward$holdCheck(BlockPos pos, CallbackInfoReturnable<Boolean> cir) {
        if (PopulateHold.enabled() && PopulateHold.onCheck((World) (Object) this, pos)) {
            cir.setReturnValue(true);
        }
    }
}
