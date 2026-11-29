package com.apocollis.chunksteward.depths;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.util.CheckClassAdapter;

import java.io.PrintWriter;
import java.io.StringWriter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DepthsMixinPluginTest {
    private static final String TARGET_CLASS = "net.minecraft.world.gen.ChunkProviderServer";
    private static final String TARGET_INTERNAL = "net/minecraft/world/gen/ChunkProviderServer";
    private static final String GENERATOR_INTERNAL = "net/minecraft/world/gen/IChunkGenerator";
    private static final String CHUNK_INTERNAL = "net/minecraft/world/chunk/Chunk";
    private static final String TARGET_DESC =
            "(L" + GENERATOR_INTERNAL + ";II)L" + CHUNK_INTERNAL + ";";

    @BeforeEach
    void reset() {
        DepthsMixinPlugin.resetForTest();
    }

    @Test
    void patchesRedirectWithCompressedFramesAndPassesVerification() {
        byte[] raw = syntheticClass("redirect$zgi000$depthsupdate$onGenerateChunk", TARGET_DESC, false);
        ClassNode node = new ClassNode();
        new ClassReader(raw).accept(node, 0);

        DepthsMixinPlugin plugin = new DepthsMixinPlugin();
        plugin.postApply(TARGET_CLASS, node, "MixinDepthsProvide", null);

        assertTrue(DepthsMixinPlugin.isPatched());
        assertEquals(1, countTryInstallCalls(node, "redirect$zgi000$depthsupdate$onGenerateChunk"));

        verifyFrames(node, 0);
        verifyFrames(node, ClassWriter.COMPUTE_FRAMES);
    }

    @Test
    void patchesRedirectWithExpandedFramesAndIsIdempotent() {
        byte[] raw = syntheticClass("redirect$abc123$depthsupdate$onGenerateChunk", TARGET_DESC, false);
        ClassNode node = new ClassNode();
        new ClassReader(raw).accept(node, ClassReader.EXPAND_FRAMES);

        DepthsMixinPlugin plugin = new DepthsMixinPlugin();
        plugin.postApply(TARGET_CLASS, node, "MixinDepthsProvide", null);
        plugin.postApply(TARGET_CLASS, node, "MixinDepthsProvide", null);

        assertTrue(DepthsMixinPlugin.isPatched());
        assertEquals(1, countTryInstallCalls(node, "redirect$abc123$depthsupdate$onGenerateChunk"));

        verifyFrames(node, ClassWriter.COMPUTE_FRAMES);
    }

    @Test
    void doesNotMarkPatchedWhenMethodMissingOrWrongSignature() {
        DepthsMixinPlugin plugin = new DepthsMixinPlugin();

        byte[] wrongName = syntheticClass("provideChunk", TARGET_DESC, false);
        ClassNode wrongNameNode = new ClassNode();
        new ClassReader(wrongName).accept(wrongNameNode, 0);
        plugin.postApply(TARGET_CLASS, wrongNameNode, "MixinDepthsProvide", null);
        assertFalse(DepthsMixinPlugin.isPatched());

        byte[] wrongAccess = syntheticClass("redirect$zgi000$depthsupdate$onGenerateChunk", TARGET_DESC, true);
        ClassNode wrongAccessNode = new ClassNode();
        new ClassReader(wrongAccess).accept(wrongAccessNode, 0);
        plugin.postApply(TARGET_CLASS, wrongAccessNode, "MixinDepthsProvide", null);
        assertFalse(DepthsMixinPlugin.isPatched());

        byte[] wrongDesc = syntheticClass("redirect$zgi000$depthsupdate$onGenerateChunk", "(II)V", false);
        ClassNode wrongDescNode = new ClassNode();
        new ClassReader(wrongDesc).accept(wrongDescNode, 0);
        plugin.postApply(TARGET_CLASS, wrongDescNode, "MixinDepthsProvide", null);
        assertFalse(DepthsMixinPlugin.isPatched());
    }

    private static int countTryInstallCalls(ClassNode node, String methodName) {
        int count = 0;
        for (MethodNode m : node.methods) {
            if (!methodName.equals(m.name)) {
                continue;
            }
            for (AbstractInsnNode insn : m.instructions) {
                if (insn instanceof MethodInsnNode) {
                    MethodInsnNode call = (MethodInsnNode) insn;
                    if ("com/apocollis/chunksteward/depths/DepthsBridge".equals(call.owner)
                            && "tryInstall".equals(call.name)) {
                        count++;
                    }
                }
            }
        }
        return count;
    }

    private static void verifyFrames(ClassNode node, int writerFlags) {
        ClassWriter writer = new ClassWriter(writerFlags) {
            @Override
            protected String getCommonSuperClass(String type1, String type2) {
                return "java/lang/Object";
            }
        };
        node.accept(writer);
        byte[] out = writer.toByteArray();
        StringWriter errors = new StringWriter();
        CheckClassAdapter.verify(new ClassReader(out), false, new PrintWriter(errors));
        String report = errors.toString();
        assertFalse(report.contains("Error at instruction"), "ASM verification failed:\n" + report);
    }

    private static byte[] syntheticClass(String methodName, String desc, boolean isStatic) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, TARGET_INTERNAL, null, "java/lang/Object", null);

        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(1, 1);
        init.visitEnd();

        int access = Opcodes.ACC_PRIVATE | (isStatic ? Opcodes.ACC_STATIC : 0);
        MethodVisitor mv = cw.visitMethod(access, methodName, desc, null, null);
        mv.visitCode();
        if ("(II)V".equals(desc)) {
            mv.visitInsn(Opcodes.RETURN);
            mv.visitMaxs(0, 3);
        } else {
            // Include a branch so ASM emits StackMapTable frames matching real compiled methods.
            Label zero = new Label();
            int xSlot = isStatic ? 1 : 2;
            mv.visitVarInsn(Opcodes.ILOAD, xSlot);
            mv.visitJumpInsn(Opcodes.IFEQ, zero);
            mv.visitInsn(Opcodes.ACONST_NULL);
            mv.visitInsn(Opcodes.ARETURN);
            mv.visitLabel(zero);
            mv.visitInsn(Opcodes.ACONST_NULL);
            mv.visitInsn(Opcodes.ARETURN);
            mv.visitMaxs(1, isStatic ? 3 : 4);
        }
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }
}
