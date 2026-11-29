package com.apocollis.chunksteward.depths;

import org.apache.logging.log4j.LogManager;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * Patches Depths Update's {@code @Redirect} handler ({@code *depthsupdate$onGenerateChunk*}) on
 * {@code ChunkProviderServer} in {@link #postApply}, after Depths' own mixin has merged and redirected.
 *
 * <p>CleanMix 0.9.0's regex target selector skips {@code @MixinMerged} methods when {@code maxMatchCount > 1}, and
 * {@code redirect$<uid>$depthsupdate$onGenerateChunk}'s prefix depends on mixin registration order. Patching in
 * {@code postApply} matches the exact descriptor and method name fragment directly on the ASM tree, works across
 * Mixin/CleanMix versions, and avoids touching any Minecraft or Forge classes during class transformation.
 */
public final class DepthsMixinPlugin implements IMixinConfigPlugin {
    private static final String TARGET_CLASS = "net.minecraft.world.gen.ChunkProviderServer";
    private static final String PROVIDER_INTERNAL = "net/minecraft/world/gen/ChunkProviderServer";
    private static final String GENERATOR_INTERNAL = "net/minecraft/world/gen/IChunkGenerator";
    private static final String CHUNK_INTERNAL = "net/minecraft/world/chunk/Chunk";
    private static final String BRIDGE_INTERNAL = "com/apocollis/chunksteward/depths/DepthsBridge";
    private static final String TARGET_NAME_FRAGMENT = "depthsupdate$onGenerateChunk";
    private static final String TARGET_DESC = "(Lnet/minecraft/world/gen/IChunkGenerator;II)Lnet/minecraft/world/chunk/Chunk;";
    private static final String TRY_INSTALL_DESC =
            "(Lnet/minecraft/world/gen/IChunkGenerator;Lnet/minecraft/world/gen/ChunkProviderServer;II)Lnet/minecraft/world/chunk/Chunk;";

    private static volatile boolean patched;

    public static boolean isPatched() {
        return patched;
    }

    static void resetForTest() {
        patched = false;
    }

    @Override
    public void onLoad(String mixinPackage) {
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return true;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        if (!TARGET_CLASS.equals(targetClassName) || targetClass == null || targetClass.methods == null) {
            return;
        }
        MethodNode target = null;
        for (MethodNode method : targetClass.methods) {
            if ((method.access & Opcodes.ACC_STATIC) == 0
                    && method.name.contains(TARGET_NAME_FRAGMENT)
                    && TARGET_DESC.equals(method.desc)) {
                target = method;
                break;
            }
        }
        if (target == null) {
            LogManager.getLogger("chunksteward").warn(
                    "pipeline: Depths Update redirect method matching *{}* {} not found on {}",
                    TARGET_NAME_FRAGMENT, TARGET_DESC, targetClassName);
            return;
        }
        for (AbstractInsnNode insn : target.instructions) {
            if (insn instanceof MethodInsnNode) {
                MethodInsnNode call = (MethodInsnNode) insn;
                if (BRIDGE_INTERNAL.equals(call.owner) && "tryInstall".equals(call.name)) {
                    patched = true;
                    return;
                }
            }
        }
        boolean expandedFrames = false;
        for (AbstractInsnNode insn : target.instructions) {
            if (insn instanceof FrameNode && ((FrameNode) insn).type == Opcodes.F_NEW) {
                expandedFrames = true;
                break;
            }
        }
        InsnList prepend = new InsnList();
        LabelNode continueLabel = new LabelNode();
        prepend.add(new VarInsnNode(Opcodes.ALOAD, 1));
        prepend.add(new VarInsnNode(Opcodes.ALOAD, 0));
        prepend.add(new VarInsnNode(Opcodes.ILOAD, 2));
        prepend.add(new VarInsnNode(Opcodes.ILOAD, 3));
        prepend.add(new MethodInsnNode(Opcodes.INVOKESTATIC, BRIDGE_INTERNAL, "tryInstall", TRY_INSTALL_DESC, false));
        prepend.add(new InsnNode(Opcodes.DUP));
        prepend.add(new JumpInsnNode(Opcodes.IFNULL, continueLabel));
        prepend.add(new InsnNode(Opcodes.ARETURN));
        prepend.add(continueLabel);
        if (expandedFrames) {
            prepend.add(new FrameNode(
                    Opcodes.F_NEW,
                    4,
                    new Object[] {PROVIDER_INTERNAL, GENERATOR_INTERNAL, Opcodes.INTEGER, Opcodes.INTEGER},
                    1,
                    new Object[] {CHUNK_INTERNAL}));
        } else {
            prepend.add(new FrameNode(
                    Opcodes.F_SAME1,
                    0,
                    null,
                    1,
                    new Object[] {CHUNK_INTERNAL}));
        }
        prepend.add(new InsnNode(Opcodes.POP));
        target.instructions.insert(prepend);
        target.maxStack = Math.max(target.maxStack, 4);
        patched = true;
    }
}
