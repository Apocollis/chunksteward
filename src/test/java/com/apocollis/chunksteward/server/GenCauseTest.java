package com.apocollis.chunksteward.server;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class GenCauseTest {

    @Test
    void aTagWinsOverTheStack() {
        assertEquals("urgent", GenCause.label("urgent", new StackTraceElement[0]));
    }

    @Test
    void withoutATagTheFirstModFrameNamesTheCaller() {
        StackTraceElement[] stack = {
                new StackTraceElement("com.apocollis.chunksteward.server.TerrainPipeline", "takeGenerated", "T.java", 1),
                new StackTraceElement("net.minecraft.world.gen.ChunkProviderServer", "provideChunk", "C.java", 2),
                new StackTraceElement("com.example.roguelike.ChunkPreparePolicy", "loadOne", "P.java", 3),
        };
        assertEquals("other: ChunkPreparePolicy.loadOne", GenCause.label(null, stack));
        assertEquals("other", GenCause.label(null, new StackTraceElement[0]));
        assertEquals("other", GenCause.label(null, null));
    }

    @Test
    void generatorFramesAboveTheProviderAreNotTheCaller() {
        StackTraceElement[] stack = {
                new StackTraceElement("com.apocollis.chunksteward.server.TerrainPipeline", "takeGenerated", "T.java", 1),
                new StackTraceElement("rtg.world.gen.ChunkGeneratorRTG", "generateChunk", "R.java", 2),
                new StackTraceElement("net.minecraft.world.gen.ChunkProviderServer", "provideChunk", "C.java", 3),
                new StackTraceElement("net.minecraft.world.World", "getChunk", "W.java", 4),
                new StackTraceElement("greymerk.roguelike.worldgen.ChunkPreparePolicy", "loadOne", "P.java", 5),
        };
        assertEquals("other: ChunkPreparePolicy.loadOne", GenCause.label(null, stack));
    }

    @Test
    void aVanillaCallerIsNamedWhenNoModIsOnTheStack() {
        StackTraceElement[] stack = {
                new StackTraceElement("net.minecraft.world.gen.ChunkProviderServer", "provideChunk", "C.java", 1),
                new StackTraceElement("net.minecraft.world.World", "getChunk", "W.java", 2),
                new StackTraceElement("net.minecraft.entity.Entity", "move", "E.java", 3),
        };
        assertEquals("vanilla: Entity.move", GenCause.label(null, stack));
    }

    @Test
    void tagsNestAndRestore() {
        assertNull(GenCause.current());
        String outer = GenCause.set("idle preload");
        String inner = GenCause.set("urgent");
        assertEquals("urgent", GenCause.current());
        GenCause.restore(inner);
        assertEquals("idle preload", GenCause.current());
        GenCause.restore(outer);
        assertNull(GenCause.current());
    }
}
