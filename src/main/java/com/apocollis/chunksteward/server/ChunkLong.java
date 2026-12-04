package com.apocollis.chunksteward.server;

/** {@code ChunkPos.asLong} packing without the Minecraft class, for code that unit tests exercise. */
final class ChunkLong {
    private ChunkLong() {
    }

    static long pack(int x, int z) {
        return (long) x & 0xFFFFFFFFL | ((long) z & 0xFFFFFFFFL) << 32;
    }

    static int x(long packed) {
        return (int) (packed & 0xFFFFFFFFL);
    }

    static int z(long packed) {
        return (int) (packed >>> 32 & 0xFFFFFFFFL);
    }
}
