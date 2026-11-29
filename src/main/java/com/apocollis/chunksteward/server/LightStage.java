package com.apocollis.chunksteward.server;

import com.apocollis.chunksteward.mixin.AccessorChunk;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.NibbleArray;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;

/**
 * Installs worker-computed sky/block light nibble arrays and column/precipitation heights ({@link LightResult},
 * computed by {@link LightAdapter} on {@link com.apocollis.chunksteward.light.LightEngine}) into loaded chunks.
 */
final class LightStage {
    private LightStage() {
    }

    /**
     * Installs a post-populate light result (heights of all 1024 columns, light arrays, light populated) on one chunk of
     * the window and returns the mask of sections whose light changed.
     */
    static int installFull(Chunk chunk, LightResult light, int index, boolean center) {
        countInstall(chunk);
        installHeights(chunk, light, index);
        int mask = installArrays(chunk, light, index);
        if (center || chunk.isTerrainPopulated()) {
            chunk.setLightPopulated(true);
        }
        chunk.markDirty();
        return mask;
    }

    /** A chunk's light came from a worker result; the first for a chunk that is not light populated yet. */
    private static void countInstall(Chunk chunk) {
        FeatureStats.count(FeatureStats.LIGHT_CHUNK_INSTALLS);
        if (!chunk.isLightPopulated()) {
            FeatureStats.count(FeatureStats.LIGHT_CHUNK_FIRST);
        }
    }

    /** Heights of the columns the job wrote to, exactly as the worker's height map rule left them. */
    static void installHeights(Chunk chunk, LightResult light, int index) {
        int[] heightMap = chunk.getHeightMap();
        int[] precipitation = ((AccessorChunk) chunk).chunksteward$precipitationHeightMap();
        for (int c = 0; c < light.heightX.length; c++) {
            int x = light.heightX[c];
            int z = light.heightZ[c];
            if ((x >> 4) != chunk.x || (z >> 4) != chunk.z) {
                continue;
            }
            int column = (z & 15) << 4 | (x & 15);
            heightMap[column] = light.heightY[c];
            precipitation[column] = -999;
        }
        // The worker also computed the precipitation height of every column, so the first read (Serene Seasons reads
        // it for each column of a populated chunk) does not walk the chunk again on the server thread.
        if (light.rain != null) {
            System.arraycopy(light.rain[index], 0, precipitation, 0, 256);
        }
        int lowest = Integer.MAX_VALUE;
        for (int h : heightMap) {
            lowest = Math.min(lowest, h);
        }
        ((AccessorChunk) chunk).chunksteward$setHeightMapMinimum(lowest);
    }

    /**
     * Replaces the sections' light arrays with the worker's where they differ. Returns a bit per section index of the
     * chunk's storage array whose light changed (the caller resends those to players).
     */
    static int installArrays(Chunk chunk, LightResult light, int index) {
        int changed = 0;
        ExtendedBlockStorage[] storages = chunk.getBlockStorageArray();
        for (int s = 0; s < storages.length; s++) {
            ExtendedBlockStorage storage = storages[s];
            if (storage == Chunk.NULL_BLOCK_STORAGE) {
                continue;
            }
            int section = (storage.getYLocation() - light.yLow) >> 4;
            if (section < 0 || section >= light.sections) {
                continue;
            }
            byte[] blockData = light.block[index][section];
            if (blockData != null && !java.util.Arrays.equals(blockData, storage.getBlockLight().getData())) {
                storage.setBlockLight(new NibbleArray(blockData.clone()));
                changed |= 1 << s;
            }
            byte[] skyData = light.sky[index][section];
            if (skyData != null && storage.getSkyLight() != null
                    && !java.util.Arrays.equals(skyData, storage.getSkyLight().getData())) {
                storage.setSkyLight(new NibbleArray(skyData.clone()));
                changed |= 1 << s;
            }
        }
        return changed;
    }
}
