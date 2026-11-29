package com.apocollis.chunksteward.server;

import com.apocollis.chunksteward.config.ChunkStewardConfig;
import com.apocollis.chunksteward.mixin.AccessorMapStorage;
import net.minecraft.world.WorldServer;
import net.minecraft.world.storage.MapStorage;
import net.minecraft.world.storage.WorldSavedData;

import java.util.HashMap;
import java.util.Map;

/**
 * What {@code World.getPerWorldStorage()} returns inside a feature job: a read-only view of the saved data the config
 * lists ({@code features.perWorldStorageReadable}, default Serene Seasons' {@code seasons}). The real storage's map is
 * not thread safe and may be loading data on the server thread, so a worker never touches it; this holds the same data
 * objects, found on the server thread when the job was accepted. A data object the job reads is the live one, so a mod
 * that only reads it (Serene Seasons asks for the season in {@code canSnowAt}) sees current values. Anything else a job
 * tries (data not in the list, creating or registering data) aborts the job, which then runs on the server thread.
 */
public final class ScopeStorage extends MapStorage {
    private final Map<String, WorldSavedData> readable;

    private ScopeStorage(Map<String, WorldSavedData> readable) {
        super(null);
        this.readable = readable;
    }

    /**
     * {@code World.getPerWorldStorage} from a feature job: the read-only view, or an abort when the job has none. Null on
     * other threads, so the vanilla call runs. (Not in {@code FeatureHooks}: this class needs {@code MapStorage}.)
     */
    public static MapStorage forCurrentJob() {
        FeatureScope scope = FeatureScope.current();
        if (scope == null) {
            return null;
        }
        ScopeStorage view = scope.perWorldStorage;
        if (view == null) {
            throw scope.abort("unsupported call: getPerWorldStorage");
        }
        return view;
    }

    /** Server thread: the view for this world's per-world storage, or null when none of the listed data is loaded. */
    static ScopeStorage of(WorldServer world) {
        String[] ids = ChunkStewardConfig.features.perWorldStorageReadable;
        if (ids == null || ids.length == 0) {
            return null;
        }
        MapStorage real = world.getPerWorldStorage();
        if (real == null) {
            return null;
        }
        Map<String, WorldSavedData> loaded = ((AccessorMapStorage) real).chunksteward$loadedData();
        Map<String, WorldSavedData> copy = new HashMap<String, WorldSavedData>();
        for (String id : ids) {
            if (id == null) {
                continue;
            }
            WorldSavedData data = loaded.get(id.trim());
            if (data != null) {
                copy.put(id.trim(), data);
            }
        }
        return copy.isEmpty() ? null : new ScopeStorage(copy);
    }

    @Override
    public WorldSavedData getOrLoadData(Class<? extends WorldSavedData> clazz, String dataIdentifier) {
        WorldSavedData data = readable.get(dataIdentifier);
        if (data != null && clazz.isInstance(data)) {
            return data;
        }
        FeatureScope scope = FeatureScope.current();
        if (scope != null) {
            throw scope.abort("unsupported call: getPerWorldStorage data " + dataIdentifier);
        }
        return null;
    }

    @Override
    public void setData(String dataIdentifier, WorldSavedData data) {
        FeatureScope scope = FeatureScope.current();
        if (scope != null) {
            throw scope.abort("unsupported call: getPerWorldStorage setData " + dataIdentifier);
        }
    }

    @Override
    public void saveAllData() {
        // A view: never written.
    }

    @Override
    public int getUniqueDataId(String key) {
        FeatureScope scope = FeatureScope.current();
        if (scope != null) {
            throw scope.abort("unsupported call: getPerWorldStorage id " + key);
        }
        return 0;
    }
}
