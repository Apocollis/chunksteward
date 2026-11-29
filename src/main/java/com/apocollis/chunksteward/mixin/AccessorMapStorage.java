package com.apocollis.chunksteward.mixin;

import net.minecraft.world.storage.MapStorage;
import net.minecraft.world.storage.WorldSavedData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Map;

/** The data a {@code MapStorage} has loaded, for a read-only snapshot a feature job may read from a worker. */
@Mixin(MapStorage.class)
public interface AccessorMapStorage {
    @Accessor("loadedDataMap")
    Map<String, WorldSavedData> chunksteward$loadedData();
}
