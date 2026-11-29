package com.apocollis.chunksteward.client;

import com.apocollis.chunksteward.ChunkSteward;
import com.apocollis.chunksteward.config.ChunkStewardConfig;
import com.apocollis.chunksteward.server.GenSource;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.command.CommandBase;
import net.minecraft.command.ICommandSender;
import net.minecraft.init.Blocks;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.biome.BiomeColorHelper;
import net.minecraft.world.chunk.Chunk;
import net.minecraftforge.client.ClientCommandHandler;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.world.ChunkEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeSet;

/**
 * Client-side trace of grass block colour, to find out why grass sometimes renders as the grey, untinted texture. For a
 * chunk it samples the surface grass blocks, asks the client's own {@code BlockColors} for the tint a render would use,
 * and records what the client and the integrated server hold for that column: the biome, the raw Roughly Enough IDs
 * biome store (entries still -1 are resolved lazily from a provider), and where the chunk's terrain came from.
 *
 * <p>{@code /csgrass [chunks]} scans around the player. With {@code logging.grassTrace} on, every chunk the client
 * loads is sampled about three seconds later and a line is logged for each chunk with an untinted grass block, with a
 * summary every 30 seconds.
 */
@SideOnly(Side.CLIENT)
public final class GrassTrace extends CommandBase {
    private static final int DELAY_TICKS = 60;
    private static final int SUMMARY_TICKS = 600;
    private static Method rawBiomes;
    private static boolean rawLooked;

    public static void register() {
        ClientCommandHandler.instance.registerCommand(new GrassTrace());
        MinecraftForge.EVENT_BUS.register(new Auto());
    }

    @Override
    public String getName() {
        return "csgrass";
    }

    @Override
    public String getUsage(ICommandSender sender) {
        return "/csgrass [chunk radius, default 4]";
    }

    @Override
    public int getRequiredPermissionLevel() {
        return 0;
    }

    @Override
    public boolean checkPermission(MinecraftServer server, ICommandSender sender) {
        return true;
    }

    @Override
    public void execute(MinecraftServer server, ICommandSender sender, String[] args) {
        Minecraft mc = Minecraft.getMinecraft();
        WorldClient world = mc.world;
        if (world == null || mc.player == null) {
            return;
        }
        int radius = 4;
        if (args.length > 0) {
            try {
                radius = Math.max(1, Math.min(12, Integer.parseInt(args[0])));
            } catch (NumberFormatException ignored) {
                // keep the default
            }
        }
        int px = ((int) Math.floor(mc.player.posX)) >> 4;
        int pz = ((int) Math.floor(mc.player.posZ)) >> 4;
        int scanned = 0;
        int withGrass = 0;
        int bad = 0;
        Map<String, int[]> bySource = new LinkedHashMap<String, int[]>();
        StringBuilder worst = new StringBuilder();
        String good = null;
        int shown = 0;
        for (int cx = px - radius; cx <= px + radius; cx++) {
            for (int cz = pz - radius; cz <= pz + radius; cz++) {
                Chunk chunk = world.getChunkProvider().getLoadedChunk(cx, cz);
                if (chunk == null || chunk.isEmpty()) {
                    continue;
                }
                scanned++;
                Sample sample = sample(mc, world, chunk);
                if (sample.grass == 0) {
                    continue;
                }
                withGrass++;
                int[] counts = bySource.get(sample.source);
                if (counts == null) {
                    bySource.put(sample.source, counts = new int[2]);
                }
                counts[0]++;
                if (sample.untinted > 0) {
                    counts[1]++;
                    bad++;
                    if (shown++ < 6) {
                        worst.append("\n  ").append(sample.describe());
                    }
                    ChunkSteward.LOGGER.info("grass trace (command): {}", sample.describe());
                } else if (good == null) {
                    good = sample.describe();
                }
            }
        }
        StringBuilder out = new StringBuilder("grass trace: ").append(scanned).append(" chunks, ").append(withGrass)
                .append(" with grass, ").append(bad).append(" with untinted grass");
        for (Map.Entry<String, int[]> row : bySource.entrySet()) {
            out.append("; ").append(row.getKey()).append(' ').append(row.getValue()[1]).append('/').append(row.getValue()[0]);
        }
        String summary = out.toString();
        ChunkSteward.LOGGER.info(summary);
        sender.sendMessage(new TextComponentString(summary + worst + (good == null ? "" : "\n  good: " + good)));
        if (good != null) {
            ChunkSteward.LOGGER.info("grass trace good sample: {}", good);
        }
    }

    /** One chunk's samples. */
    static final class Sample {
        int cx;
        int cz;
        int grass;
        int untinted;
        int firstTint = -2;
        int firstBiomeColour = -2;
        String clientBiome = "";
        String source = "unknown";
        int clientUnresolved = -1;
        int serverUnresolved = -1;
        int serverRawId = Integer.MIN_VALUE;
        int clientRawId = Integer.MIN_VALUE;

        String describe() {
            return "chunk " + cx + "," + cz + " [" + source + "] grass " + grass + " untinted " + untinted
                    + " tint 0x" + Integer.toHexString(firstTint) + " biomeColour 0x" + Integer.toHexString(firstBiomeColour)
                    + " clientBiome " + clientBiome + " rawBiomeId client " + clientRawId + " server " + serverRawId
                    + " unresolved(-1) client " + clientUnresolved + "/256 server " + serverUnresolved + "/256";
        }
    }

    static Sample sample(Minecraft mc, WorldClient world, Chunk chunk) {
        Sample out = new Sample();
        out.cx = chunk.x;
        out.cz = chunk.z;
        int dimension = world.provider.getDimension();
        String source = GenSource.of(dimension, chunk.x, chunk.z);
        out.source = source == null ? "unknown" : source;
        TreeSet<String> biomes = new TreeSet<String>();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int lx = 2; lx < 16; lx += 4) {
            for (int lz = 2; lz < 16; lz += 4) {
                for (int y = chunk.getTopFilledSegment() + 15; y >= 0; y--) {
                    IBlockState state = chunk.getBlockState(lx, y, lz);
                    Material material = state.getMaterial();
                    if (material == Material.AIR || material == Material.PLANTS || material == Material.VINE
                            || material == Material.LEAVES || material == Material.SNOW) {
                        continue;
                    }
                    if (state.getBlock() == Blocks.GRASS) {
                        pos.setPos(chunk.x * 16 + lx, y, chunk.z * 16 + lz);
                        int tint = mc.getBlockColors().colorMultiplier(state, world, pos, 0);
                        out.grass++;
                        if (tint == -1 || (tint & 0xFFFFFF) == 0xFFFFFF) {
                            out.untinted++;
                        }
                        if (out.firstTint == -2) {
                            out.firstTint = tint;
                            out.firstBiomeColour = BiomeColorHelper.getGrassColorAtPos(world, pos);
                        }
                        Biome biome = world.getBiome(pos);
                        biomes.add(biome == null ? "null" : String.valueOf(biome.getRegistryName()) + "#" + Biome.getIdForBiome(biome));
                        int[] raw = raw(chunk);
                        if (raw != null && out.clientRawId == Integer.MIN_VALUE) {
                            out.clientRawId = raw[lz << 4 | lx];
                        }
                    }
                    break;
                }
            }
        }
        out.clientBiome = biomes.toString();
        int[] clientRaw = raw(chunk);
        out.clientUnresolved = clientRaw == null ? -1 : unresolved(clientRaw);
        if (mc.getIntegratedServer() != null) {
            WorldServer server = mc.getIntegratedServer().getWorld(dimension);
            Chunk serverChunk = server == null ? null : server.getChunkProvider().getLoadedChunk(chunk.x, chunk.z);
            int[] serverRaw = serverChunk == null ? null : raw(serverChunk);
            if (serverRaw != null) {
                out.serverUnresolved = unresolved(serverRaw);
                out.serverRawId = serverRaw[2 << 4 | 2];
            }
        }
        return out;
    }

    private static int unresolved(int[] raw) {
        int n = 0;
        for (int id : raw) {
            if (id == -1) {
                n++;
            }
        }
        return n;
    }

    /** The Roughly Enough IDs biome store of a chunk (256 ids, -1 unresolved), or null when that mod is absent. */
    private static int[] raw(Chunk chunk) {
        try {
            if (!rawLooked) {
                rawLooked = true;
                try {
                    rawBiomes = Class.forName("org.dimdev.jeid.INewChunk").getMethod("getIntBiomeArray");
                } catch (ReflectiveOperationException absent) {
                    rawBiomes = null;
                }
            }
            if (rawBiomes == null || !rawBiomes.getDeclaringClass().isInstance(chunk)) {
                return null;
            }
            return (int[]) rawBiomes.invoke(chunk);
        } catch (ReflectiveOperationException | RuntimeException failed) {
            return null;
        }
    }

    /** With {@code logging.grassTrace}: samples each chunk the client loads, a few seconds after it arrives. */
    public static final class Auto {
        private final ArrayDeque<int[]> queue = new ArrayDeque<int[]>();
        private int tick;
        private int sampled;
        private int badCount;
        private final Map<String, int[]> bySource = new LinkedHashMap<String, int[]>();

        @SubscribeEvent
        public void onLoad(ChunkEvent.Load event) {
            World world = event.getWorld();
            if (world != null && world.isRemote && ChunkStewardConfig.logging.grassTrace) {
                queue.addLast(new int[] {tick + DELAY_TICKS, event.getChunk().x, event.getChunk().z});
            }
        }

        @SubscribeEvent
        public void onTick(TickEvent.ClientTickEvent event) {
            if (event.phase != TickEvent.Phase.END) {
                return;
            }
            tick++;
            Minecraft mc = Minecraft.getMinecraft();
            WorldClient world = mc.world;
            if (world == null || !ChunkStewardConfig.logging.grassTrace) {
                queue.clear();
                return;
            }
            int handled = 0;
            while (!queue.isEmpty() && queue.peekFirst()[0] <= tick && handled++ < 4) {
                int[] entry = queue.pollFirst();
                Chunk chunk = world.getChunkProvider().getLoadedChunk(entry[1], entry[2]);
                if (chunk == null || chunk.isEmpty()) {
                    continue;
                }
                Sample sample = sample(mc, world, chunk);
                if (sample.grass == 0) {
                    continue;
                }
                sampled++;
                int[] counts = bySource.get(sample.source);
                if (counts == null) {
                    bySource.put(sample.source, counts = new int[2]);
                }
                counts[0]++;
                if (sample.untinted > 0) {
                    badCount++;
                    counts[1]++;
                    ChunkSteward.LOGGER.info("grass trace: {}", sample.describe());
                }
            }
            if (tick % SUMMARY_TICKS == 0 && sampled > 0) {
                StringBuilder out = new StringBuilder("grass trace summary: ").append(sampled).append(" chunks with grass sampled, ")
                        .append(badCount).append(" with untinted grass");
                for (Map.Entry<String, int[]> row : bySource.entrySet()) {
                    out.append("; ").append(row.getKey()).append(' ').append(row.getValue()[1]).append('/').append(row.getValue()[0]);
                }
                ChunkSteward.LOGGER.info(out.toString());
            }
        }
    }
}
