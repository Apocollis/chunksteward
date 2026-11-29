package com.apocollis.chunksteward.server;

import com.apocollis.chunksteward.ChunkSteward;
import com.apocollis.chunksteward.config.ChunkStewardConfig;
import com.apocollis.chunksteward.data.HotspotData;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.event.world.WorldEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Home hotspots reported by another mod (Arcana Quest Tweaks' player homes; API version 7). While a mod manages them,
 * {@link Hotspots} no longer guesses homes from beds. Each report is the full set of home chunks of one dimension;
 * {@link HomeReconcile} turns it into adds, marks and removals, applied now if the world is loaded and otherwise when it
 * loads. Server thread only.
 */
@Mod.EventBusSubscriber(modid = "chunksteward")
public final class ApiHotspots {
    private static volatile boolean managed;
    private static final Map<Integer, long[]> PENDING = new HashMap<Integer, long[]>();

    private ApiHotspots() {
    }

    public static boolean managed() {
        return managed;
    }

    public static void setManaged(boolean value) {
        managed = value;
    }

    public static void set(int dimension, long[] chunks) {
        if (!ChunkStewardConfig.stage2.acceptApiHotspots || chunks == null) {
            return;
        }
        PENDING.put(dimension, chunks.clone());
        WorldServer world = DimensionManager.getWorld(dimension);
        if (world != null) {
            apply(world, chunks);
        }
    }

    public static void reset() {
        managed = false;
        PENDING.clear();
    }

    @SubscribeEvent
    public static void onWorldLoad(WorldEvent.Load event) {
        if (event.getWorld().isRemote || !(event.getWorld() instanceof WorldServer)) {
            return;
        }
        long[] chunks = PENDING.get(event.getWorld().provider.getDimension());
        if (chunks != null && ChunkStewardConfig.stage2.acceptApiHotspots) {
            apply((WorldServer) event.getWorld(), chunks);
        }
    }

    private static void apply(WorldServer world, long[] chunks) {
        HotspotData data = HotspotData.get(world);
        List<HomeReconcile.Existing> existing = new ArrayList<HomeReconcile.Existing>();
        for (HotspotData.Hotspot h : data.hotspots) {
            existing.add(new HomeReconcile.Existing(h.id, h.x, h.z, h.source == HotspotData.SOURCE_API, h.home));
        }
        HomeReconcile.Plan plan = HomeReconcile.plan(existing, chunks, ChunkStewardConfig.stage2.mergeRadiusChunks);
        if (plan.empty()) {
            return;
        }
        for (int[] add : plan.adds) {
            HotspotData.Hotspot h = data.add(add[0], add[1], HotspotData.SOURCE_API);
            h.home = true;
        }
        for (int id : plan.mark) {
            HotspotData.Hotspot h = data.find(id);
            if (h != null) {
                h.home = true;
            }
        }
        for (int id : plan.unmark) {
            HotspotData.Hotspot h = data.find(id);
            if (h != null) {
                h.home = false;
            }
        }
        for (int id : plan.remove) {
            data.remove(id);
        }
        data.markDirty();
        ChunkSteward.LOGGER.info("home hotspots in dimension {}: {} added, {} marked, {} unmarked, {} removed",
                world.provider.getDimension(), plan.adds.size(), plan.mark.size(), plan.unmark.size(), plan.remove.size());
    }
}
