package com.apocollis.chunksteward.mixin.dims;

import com.apocollis.chunksteward.server.ThreadSurfaceBlocks;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.block.state.IBlockState;
import net.minecraft.world.biome.Biome;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Reads the top and filler block for {@code genTwilightBiomeTerrain} from {@link ThreadSurfaceBlocks} when this thread
 * is inside a highlands column ({@link MixinTFBiomeHighlands}), and from the biome's own fields otherwise.
 */
@Mixin(targets = "twilightforest.biomes.TFBiomeBase", remap = false)
public abstract class MixinTFBiomeBase {
    private static final String TOP =
            "Ltwilightforest/biomes/TFBiomeBase;field_76752_A:Lnet/minecraft/block/state/IBlockState;";
    private static final String FILLER =
            "Ltwilightforest/biomes/TFBiomeBase;field_76753_B:Lnet/minecraft/block/state/IBlockState;";
    private static final String METHOD =
            "genTwilightBiomeTerrain(Lnet/minecraft/world/World;Ljava/util/Random;Lnet/minecraft/world/chunk/ChunkPrimer;IID)V";

    // WrapOperation, not Redirect: a field Redirect must name the exact class in the field reference (TFBiomeBase), which
    // is not on the compile path; WrapOperation takes a supertype (Biome) for the instance.
    @WrapOperation(method = METHOD, at = @At(value = "FIELD", target = TOP, opcode = Opcodes.GETFIELD))
    private IBlockState chunksteward$getTop(Biome self, Operation<IBlockState> original) {
        return ThreadSurfaceBlocks.top(self.topBlock);
    }

    @WrapOperation(method = METHOD, at = @At(value = "FIELD", target = FILLER, opcode = Opcodes.GETFIELD))
    private IBlockState chunksteward$getFiller(Biome self, Operation<IBlockState> original) {
        return ThreadSurfaceBlocks.filler(self.fillerBlock);
    }
}
