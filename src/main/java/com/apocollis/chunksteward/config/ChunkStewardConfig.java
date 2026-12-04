package com.apocollis.chunksteward.config;

import com.apocollis.chunksteward.ChunkSteward;
import net.minecraftforge.common.config.Config;
import net.minecraftforge.common.config.ConfigManager;

@Config(modid = ChunkSteward.MODID, name = "chunksteward", category = "")
public class ChunkStewardConfig {

    public static Throttle throttle = new Throttle();
    public static Movement movement = new Movement();
    public static Spawner spawner = new Spawner();
    public static Ordering ordering = new Ordering();
    public static Populate populate = new Populate();
    public static RandomTicks randomTicks = new RandomTicks();
    public static Preload preload = new Preload();
    public static Stage2 stage2 = new Stage2();
    public static Light light = new Light();
    public static Dimensions dimensions = new Dimensions();
    public static Logging logging = new Logging();
    public static Pipeline pipeline = new Pipeline();
    public static Features features = new Features();

    /**
     * Staged populate: work that normally runs inside {@code Chunk.populate} (RTG's decorations first) is recorded on a
     * terrain worker and applied on the server thread afterwards. Needs the terrain pipeline running.
     */
    public static class Features {
        @Config.Comment({"Run RTG's decorations (trees, plants, ores of the realistic biomes) on a terrain worker. The worker",
                "records what it would place and the server thread applies it later, so the chunk is not sent until it is",
                "done. Needs pipeline.enabled and RTG-Plus listed in pipeline.allowedGenerators. Off by default."})
        public boolean enabled = false;

        @Config.Comment("Chunks waiting for their staged work. Past this a populate runs inline instead of waiting.")
        @Config.RangeInt(min = 1, max = 64)
        public int maxQueued = 24;

        @Config.Comment("Milliseconds per tick the server thread spends applying finished staged work (at least one chunk per tick).")
        @Config.RangeInt(min = 1, max = 50)
        public int promoteMs = 6;

        @Config.Comment({"Seconds a chunk may wait for its staged work before the server thread does it inline. Also the",
                "limit for a job that stays on a worker."})
        @Config.RangeInt(min = 1, max = 300)
        public int maxWaitSeconds = 10;

        @Config.Comment("Log the reason each time staged work aborts and falls back to the server thread (first 20 per session).")
        public boolean logAborts = true;

        @Config.Comment({"SHA-256 of rtg/world/gen/ChunkGeneratorRTG.class and rtg/world/gen/LatePopulatingChunk.class from an RTG-Plus",
                "build staged populate may also run with (lowercase hex, one per line, either class). The staged tail is a copy of",
                "RTG-Plus 9.0.3's populate code, so only that build is accepted by default. Adding a hash accepts a build you checked."})
        public String[] extraRtgClassHashes = new String[0];

        @Config.Comment({"Also run the mod world generators (Forge IWorldGenerator: ores, flowers, structures and the rest) of a",
                "staged chunk on a terrain worker, after its decorations. They run in Forge's order and with Forge's per-chunk",
                "seed. A generator that does something a worker cannot allow (tile entities, entities, reads outside the chunk",
                "window) falls back to the server thread for that chunk and is demoted after demoteAfterAborts such aborts.",
                "Only has an effect with enabled = true."})
        public boolean modGenerators = true;

        @Config.Comment({"Generator classes that always run on the server thread: a full class name, or a package prefix ending",
                "in a dot. Use it for a generator that keeps global state, saves world data or talks to other threads;",
                "those are the ones a worker cannot detect."})
        public String[] serverOnlyGenerators = new String[] {
                "hellfirepvp.astralsorcery.", "thaumcraft.", "thecodex6824.thaumcraftfix.",
                "thebetweenlands.", "ivorius.reccomplex."
        };

        @Config.Comment({"Blocks with a tile entity that a worker may place without reading or configuring the tile entity (registry",
                "names). The server thread creates the tile entity when it replays the write. Any other tile entity block",
                "makes the whole job run inline. List only blocks whose generator does not touch their tile entity."})
        public String[] tileEntityBlocks = new String[] {"soot:sulfur_ore"};

        @Config.Comment({"After a staged populate whose light was not deferred to the separate pass (when separateLight is turned off),",
                "a worker computes the light and the height maps of the 2x2 write window from the final blocks and the server",
                "thread installs them, then drops the hold's pending record. Needs PopulateScope (API 5). Off by default."})
        public boolean postPopulateLight = false;

        @Config.Comment({"Light a staged chunk once, in a separate pass after its blocks are final. The job installs its",
                "column heights when applied, and each 2x2 tile of chunks is queued for one worker light pass when the 3x3",
                "chunks that write it are populated (or after lightWaitTicks). On by default."})
        public boolean separateLight = true;

        @Config.Comment({"Chunk Steward holds and replays populate light itself (API version 6, providesPopulateRelight): while a",
                "server-thread populate runs, Chunk.relightBlock and World.checkLight are recorded, the chunk stays unsent, and",
                "the record is replayed over later ticks or dropped when a worker light pass installs the light. On by default;",
                "requires Arcana Quest Tweaks built for API 6 (whose own recorder stands down when this is true)."})
        public boolean populateHold = true;

        @Config.Comment("populateHold: a populated chunk within this many chunks of a player replays at populate return (-1 = never).")
        @Config.RangeInt(min = -1, max = 8)
        public int populateHoldImmediateChunks = 1;

        @Config.Comment("populateHold: a queued chunk within this many chunks of a player drains first, with a larger slice.")
        @Config.RangeInt(min = 0, max = 16)
        public int populateHoldNearChunks = 4;

        @Config.Comment("populateHold: a chunk still waiting for its light after this many ticks is replayed at once.")
        @Config.RangeInt(min = 20, max = 72000)
        public int populateHoldMaxAgeTicks = 600;

        @Config.Comment({"populateHold with separateLight: ticks a queued chunk away from players waits for its worker light pass before the hold",
                "replays it on the server (and it keeps waiting while its light tile is still queued, up to populateHoldMaxAgeTicks).",
                "Populate-to-light averaged 7.7 s and peaked at 30 s in the 2026-11-24 run, so the default of 5 s was too short."})
        @Config.RangeInt(min = 0, max = 72000)
        public int populateHoldLightSettleTicks = 300;

        @Config.Comment({"populateHold with separateLight: ticks a queued chunk within populateHoldNearChunks of a player waits for its worker",
                "light pass before it is replayed on the server. The 2026-11-24 12:44 run replayed 200 to 280 near chunks per 30 s at once,",
                "ahead of their worker passes, and those replays were most of the hold's cost. Unsent while it waits, so keep it short."})
        @Config.RangeInt(min = 0, max = 1200)
        public int populateHoldNearSettleTicks = 100;

        @Config.Comment("Server ticks a tile waits for its neighbouring populates before its light pass runs anyway (separateLight).")
        @Config.RangeInt(min = 1, max = 1200)
        public int lightWaitTicks = 60;

        @Config.Comment({"RTG-Plus: with separateLight or postPopulateLight, a staged chunk skips RTG's tail fixLightingAround because a worker",
                "light pass lights it. If no light is installed for the chunk within this many ticks, the skipped fix runs after all (so RTG's",
                "overhang repair is never lost to a dropped pass). 1 = run it almost at once (the old behaviour)."})
        @Config.RangeInt(min = 1, max = 72000)
        public int rtgTailFixFallbackTicks = 1200;

        @Config.Comment("Times a light pass is tried in all when a chunk changes while a worker computes it (separateLight).")
        @Config.RangeInt(min = 1, max = 10)
        public int lightRetries = 3;

        @Config.Comment({"Saved-data names in a world's per-world storage that a staged job may read (a read-only view of the live objects).",
                "Serene Seasons asks for its 'seasons' data in canSnowAt and similar checks from many generators. Data not listed, and any",
                "attempt to create or register data, still makes the job run on the server thread. List only data a generator never changes."})
        public String[] perWorldStorageReadable = new String[] {"seasons"};

        @Config.Comment("Most cells just outside the window the server thread checks after installing worker light, per chunk.")
        @Config.RangeInt(min = 0, max = 65536)
        public int lightBoundaryChecks = 4096;

        @Config.Comment({"Periodically run a low-impact LightAudit pass over settled 2x2 tiles around players when workers and the server are idle.",
                "Each tile is fingerprinted by its 4x4 window's block-change counters so unchanged terrain is checked only once."})
        public boolean lightAuditEnabled = true;

        @Config.Comment("Server ticks between periodic background light audit scan attempts.")
        @Config.RangeInt(min = 1, max = 1200)
        public int lightAuditIntervalTicks = 20;

        @Config.Comment("Square chunk radius around each player scanned by periodic background light audits.")
        @Config.RangeInt(min = 1, max = 16)
        public int lightAuditRadiusChunks = 6;

        @Config.Comment("Maximum 2x2 tiles queued per periodic background light audit run (only when LightAudit has nothing queued).")
        @Config.RangeInt(min = 1, max = 16)
        public int lightAuditTilesPerRun = 2;

        @Config.Comment("Aborts or errors inside one generator class before it is demoted to the server thread for the session.")
        @Config.RangeInt(min = 1, max = 100)
        public int demoteAfterAborts = 3;
    }

    public static class Throttle {
        @Config.Comment("Master switch for the adaptive chunk throttle.")
        public boolean enabled = true;

        @Config.Comment({"While measured TPS is at or above tpsFull, admit every chunk; vanilla still stops 50 ms after a",
                "success. Below tpsFull the headroom rule applies, widened by headroomBoostMs as TPS falls toward",
                "tpsClamp. false = only the fixed targetTickMs headroom, with no boost."})
        public boolean admitAtFullTps = true;

        @Config.Comment("Target server tick work in ms. Chunk generation only gets the headroom left under this.")
        @Config.RangeDouble(min = 5.0, max = 50.0)
        public double targetTickMs = 40.0;

        @Config.Comment({"Measured TPS (over about the last 5 seconds) at or above which the server counts as having room (load factor 1).",
                "Under 20 on purpose: a 100-tick mean of up to about 52.6 ms (19.0 TPS) still counts as full, so chunks keep loading freely",
                "while the server is only slightly behind; a brief overrun (50.3 ms reads 19.88 TPS) never flips it.",
                "Reported (status log, /chunksteward status, ChunkStewardAPI.getLoadFactor and isServerBehind) and, with",
                "admitAtFullTps, the point from which every chunk is admitted. Measured TPS is min(20, 1000 / average tick work),",
                "so any average under 50 ms reads 20."})
        @Config.RangeDouble(min = 5.0, max = 20.0)
        public double tpsFull = 19.0;

        @Config.Comment("Measured TPS at or below which the server counts as under load (load factor 0). Reported only, see tpsFull.")
        @Config.RangeDouble(min = 1.0, max = 19.9)
        public double tpsLoaded = 15.0;

        @Config.Comment({"Measured TPS at or below which the headroom boost is zero and the targetTickMs rule applies on its own.",
                "Between here and tpsFull the boost scales with the admission factor. A value that is not at least 0.1",
                "below tpsFull is treated as tpsFull - 0.1."})
        @Config.RangeDouble(min = 1.0, max = 18.9)
        public double tpsClamp = 10.0;

        @Config.Comment({"Extra milliseconds of chunk time per tick at admission factor 1 (just below tpsFull), added to",
                "targetTickMs - non-chunk work. 0 restores the 1.0 cliff below tpsFull. Ignored when admitAtFullTps is false."})
        @Config.RangeDouble(min = 0.0, max = 200.0)
        public double headroomBoostMs = 60.0;

        @Config.Comment("When the average non-chunk tick work is below this many ms the server is idle and chunks load at full vanilla speed.")
        @Config.RangeDouble(min = 0.0, max = 50.0)
        public double idleTickMs = 15.0;

        @Config.Comment("Guarantee at least one generated chunk every this many ticks (4 = 0.2 s), so loading never starves.")
        @Config.RangeInt(min = 1, max = 200)
        public int maxStarveTicks = 4;

        @Config.Comment("Ticks after a player joins during which their chunks load without limits (200 = 10 s).")
        @Config.RangeInt(min = 0, max = 6000)
        public int warmupTicks = 200;

        @Config.Comment("Chunks within this many chunks of a player (0 = only the chunk they stand in) always load immediately.")
        @Config.RangeInt(min = 0, max = 4)
        public int emergencyRadius = 1;

        @Config.Comment({"Fast players get a larger emergency radius: emergencyRadius + ceil(speed * lookaheadTicks / 16),",
                "speed in blocks per tick. 0 turns the speed scaling off."})
        @Config.RangeInt(min = 0, max = 200)
        public int emergencyLookaheadTicks = 20;

        @Config.Comment("Below this speed (blocks per tick) the emergency radius is not scaled. Sprinting is about 0.28.")
        @Config.RangeDouble(min = 0.0, max = 10.0)
        public double emergencyMinSpeed = 0.3;

        @Config.Comment("Cap on the speed-scaled emergency radius, in chunks.")
        @Config.RangeInt(min = 0, max = 8)
        public int emergencyMaxRadius = 5;

        @Config.Comment("Pause throttled loading on the tick of a world save (autosave every 900 ticks, /save-all) and this many ticks after.")
        @Config.RangeInt(min = 0, max = 20)
        public int savePauseTicks = 1;
    }

    public static class Movement {
        @Config.Comment({"Player movement (speed, direction, standing still) is measured from the position change over this many",
                "ticks (20 = 1 s) instead of every tick. Cheaper to run; the emergency radius, chunk order and the idle",
                "preload tier react up to this long after a change. 1 = every tick."})
        @Config.RangeInt(min = 1, max = 40)
        public int sampleTicks = 10;
    }

    public static class Spawner {
        @Config.Comment({"Pause natural mob spawning around a player who is moving fast, so a flight through loading chunks is not",
                "also paying for the spawner (it visits every chunk within 8 chunks of each player every tick, and fires",
                "mods' potential-spawn events for each attempt). A chunk that a slower player also has in range keeps spawning.",
                "Spawning resumes resumeDelayTicks after the player slows down. Mobs already in the world are untouched, and",
                "so are the mobs placed when a chunk is generated, spawner blocks and other mods' own spawning."})
        public boolean pauseWhileFast = false;

        @Config.Comment("Blocks per tick above which the player counts as moving fast. Sprinting is about 0.28, creative flight 0.5 to 1.1, an elytra 1.5 and more.")
        @Config.RangeDouble(min = 0.1, max = 10.0)
        public double pauseSpeed = 1.0;

        @Config.Comment("Ticks after the player last moved fast before spawning resumes (20 = 1 second).")
        @Config.RangeInt(min = 0, max = 1200)
        public int resumeDelayTicks = 60;

        @Config.Comment("Dimension ids the pause applies to. Empty = every dimension.")
        public int[] dimensions = new int[0];
    }

    public static class Ordering {
        @Config.Comment("Order missing chunks by distance and by angle from the player's direction instead of distance only.")
        public boolean enabled = true;

        @Config.Comment({"How much more a chunk directly behind the player costs than one straight ahead at the same distance.",
                "1.0 = behind counts as twice as far. 0 = vanilla order exactly."})
        @Config.RangeDouble(min = 0.0, max = 8.0)
        public double directionPenalty = 1.0;

        @Config.Comment("Re-sort the missing chunks when a player's direction turns by more than this many degrees. 0 = never.")
        @Config.RangeDouble(min = 0.0, max = 180.0)
        public double resortAngleDegrees = 30.0;

        @Config.Comment("Below this speed (blocks per tick) the view direction is used.")
        @Config.RangeDouble(min = 0.0, max = 10.0)
        public double velocityMinSpeed = 0.35;

        @Config.Comment("At or above this speed (blocks per tick) the travel direction is used; in between the two are blended.")
        @Config.RangeDouble(min = 0.01, max = 10.0)
        public double velocityFullSpeed = 0.8;
    }

    public static class Populate {
        @Config.Comment({"Spread chunk populate (trees, ores, structures, every mod's world generators) across ticks.",
                "A populate that would push the current tick past tickBudgetMs is queued and run later; chunks are not",
                "sent to players until populated, so queued chunks only arrive later. Nothing is cancelled."})
        public boolean enabled = true;

        @Config.Comment("A populate may start only while the current tick has used less than this many ms.")
        @Config.RangeDouble(min = 5.0, max = 50.0)
        public double tickBudgetMs = 30.0;

        @Config.Comment("Guarantee at least one populate every this many ticks, even on a busy server.")
        @Config.RangeInt(min = 1, max = 200)
        public int maxStarveTicks = 4;

        @Config.Comment("Chunks within this many chunks of a player (or the speed-scaled emergency radius) populate at once.")
        @Config.RangeInt(min = 0, max = 8)
        public int protectRadius = 2;

        @Config.Comment("At most this many queued populates are run per tick (within the tick budget).")
        @Config.RangeInt(min = 1, max = 64)
        public int drainPerTick = 3;

        @Config.Comment({"With staged populate on and the feature queue not full (fewer than features.maxQueued jobs waiting), up to",
                "this many queued populates are run per tick without the tickBudgetMs check: the decorations run on a worker,",
                "and the server thread's part is capped by features.promoteMs. Set it equal to drainPerTick to keep the old behaviour."})
        @Config.RangeInt(min = 1, max = 64)
        public int stagedDrainPerTick = 4;

        @Config.Comment({"A chunk generated while another chunk is populating (a cascade: a generator read or wrote past",
                "the loaded area) is generated terrain only and populated later through the queue, instead of inside the",
                "running populate. Ore and structure placement still sees real terrain."})
        public boolean cascadeDeferral = true;

        @Config.Comment({"Mod ids whose Forge chunk tickets exempt a chunk from populate deferral: a chunk held by a ticket",
                "owned by one of these mods populates immediately (and is taken out of the populate queue), never later.",
                "For mods that load chunks across ticks and then call populate themselves, such as Roguelike Dungeons",
                "(roguelike): a deferred populate would run after the mod built on the chunk and could overwrite it.",
                "Cascades are never exempt. Empty list = off."})
        public String[] ticketExemptMods = {"roguelike"};

        @Config.Comment("Ticks a cascade-generated chunk stays loaded before it is released if no player owns it.")
        @Config.RangeInt(min = 20, max = 6000)
        public int cascadeHoldTicks = 200;

        @Config.Comment("Cap on queued populates; past it chunks populate at once.")
        @Config.RangeInt(min = 16, max = 65536)
        public int maxQueued = 4096;
    }

    public static class RandomTicks {
        @Config.Comment({"While the world runs its random block ticks (lava and fire spread, grass spread), a read or write",
                "in a chunk that is not loaded sees an empty chunk instead of generating it. Nothing is lost: the spread",
                "simply does not cross into unloaded terrain, as in newer Minecraft versions."})
        public boolean guardEnabled = true;
    }

    public static class Preload {
        @Config.Comment("Generate chunks beyond the view distance around players while the server has spare time.")
        public boolean enabled = true;

        @Config.Comment({"Players standing still for this many ticks (20 = 1 s) get the idle tier: full generation out to",
                "view distance + idleExtraFull, terrain only out to view distance + idleExtraTerrain."})
        @Config.RangeInt(min = 1, max = 1200)
        public int idleStillTicks = 20;

        @Config.Comment("Idle tier: full generation (terrain and populate) this many chunks past the view distance.")
        @Config.RangeInt(min = 0, max = 32)
        public int idleExtraFull = 2;

        @Config.Comment("Idle tier: terrain-only generation (no populate) this many chunks past the view distance. 0 = off.")
        @Config.RangeInt(min = 0, max = 48)
        public int idleExtraTerrain = 12;

        @Config.Comment("Idle tier runs only when the average tick and the current tick are both under this many ms.")
        @Config.RangeDouble(min = 1.0, max = 50.0)
        public double maxTickMs = 20.0;

        @Config.Comment({"Moving tier: slow players (walking, sprinting) get a terrain-only cone ahead of them. False keeps",
                "preload to standing-still players only."})
        public boolean movingEnabled = true;

        @Config.Comment("Moving tier: terrain-only generation this many chunks past the view distance, ahead of the player.")
        @Config.RangeInt(min = 1, max = 16)
        public int movingExtraTerrain = 3;

        @Config.Comment("Moving tier: half-angle of the forward cone, in degrees.")
        @Config.RangeDouble(min = 10.0, max = 180.0)
        public double movingForwardAngleDegrees = 60.0;

        @Config.Comment("Moving tier is off above this speed (blocks per tick). Sprinting is about 0.28, elytra well above 0.5.")
        @Config.RangeDouble(min = 0.0, max = 10.0)
        public double movingMaxSpeed = 0.30;

        @Config.Comment("Moving tier runs only when the average tick and the current tick are both under this many ms.")
        @Config.RangeDouble(min = 1.0, max = 50.0)
        public double movingMaxTickMs = 15.0;

        @Config.Comment({"Preload holds off while this many chunks (not counting preload's own) were generated in the last",
                "busyWindowTicks ticks: the server is busy generating chunks players need."})
        @Config.RangeInt(min = 1, max = 1000)
        public int busyChunks = 6;

        @Config.Comment({"Mod ids whose Forge chunk tickets mark generation as the mod's own work, not player demand: a chunk",
                "generated while held by a ticket owned by one of these mods does not count toward busyChunks, so preload,",
                "stage 2 and ChunkStewardAPI.isGeneratingChunks() do not report it. For mods that force their footprint",
                "chunks on a ticket right before loading them and pace themselves on isGeneratingChunks(), such as",
                "Roguelike Dungeons (roguelike), which otherwise paused its own build. Empty list = count everything."})
        public String[] busyIgnoreMods = {"roguelike"};

        @Config.Comment("Window for busyChunks, in ticks (100 = 5 s, at most 250).")
        @Config.RangeInt(min = 1, max = 250)
        public int busyWindowTicks = 100;

        @Config.Comment({"After a tick longer than slowTickMs, preload and stage 2 wait this many ticks before generating again, so a",
                "hitch is not followed by more work. 0 = off."})
        @Config.RangeInt(min = 0, max = 1200)
        public int slowTickBackoffTicks = 60;

        @Config.Comment("A tick this long (ms) counts as a hitch for slowTickBackoffTicks.")
        @Config.RangeDouble(min = 20.0, max = 1000.0)
        public double slowTickMs = 60.0;

        @Config.Comment("Preload holds off while this many populates are queued.")
        @Config.RangeInt(min = 0, max = 4096)
        public int maxPopulateBacklog = 4;

        @Config.Comment("At most one chunk is generated every this many ticks.")
        @Config.RangeInt(min = 1, max = 200)
        public int intervalTicks = 2;

        @Config.Comment("At most this many chunks are preloaded per player per minute.")
        @Config.RangeInt(min = 1, max = 6000)
        public int maxPerMinute = 90;

        @Config.Comment("Ticks a fully preloaded chunk stays loaded so its neighbours can populate it, then it is released.")
        @Config.RangeInt(min = 20, max = 6000)
        public int holdTicks = 200;

        @Config.Comment("Safety cap on chunks held loaded by preload and cascades together.")
        @Config.RangeInt(min = 16, max = 4096)
        public int maxHeldChunks = 600;
    }

    public static class Stage2 {
        @Config.Comment({"Home-area pregen. Areas where players spend time (a bed or respawn point, or a place where they",
                "stay about dwellMinutes in total) become hotspots. While a player is near one, and the server has spare",
                "time, the area is generated terrain-only out to radiusTerrain, then populated out to radiusFull.",
                "NOTE: a pregenerated area keeps the worldgen settings of the moment; later worldgen config changes only",
                "affect chunks generated after them. Turn this off on worlds where you test worldgen."})
        public boolean enabled = true;

        @Config.Comment("Chunks within this square radius of a hotspot are fully generated and populated.")
        @Config.RangeInt(min = 1, max = 64)
        public int radiusFull = 20;

        @Config.Comment("Past radiusFull, terrain only out to this square radius. Must be larger than radiusFull.")
        @Config.RangeInt(min = 2, max = 96)
        public int radiusTerrain = 30;

        @Config.Comment({"Accumulated time (in a 3x3 block of cells) that turns a place into a hotspot, in seconds. Staying in place",
                "counts in full; moving slowly through counts for trafficCreditPercent of the time."})
        @Config.RangeInt(min = 10, max = 86400)
        public int dwellSeconds = 180;

        @Config.Comment({"A player who is not standing still but moves at or below trafficMaxSpeed credits the cell they are in with",
                "this percent of each sample, so a busy work area or a place walked back and forth builds up too. 0 = only",
                "staying in place counts."})
        @Config.RangeInt(min = 0, max = 100)
        public int trafficCreditPercent = 50;

        @Config.Comment("Blocks per tick at or below which moving still counts as traffic. Sprinting is about 0.28, a boat 0.4.")
        @Config.RangeDouble(min = 0.0, max = 5.0)
        public double trafficMaxSpeed = 0.6;

        @Config.Comment({"Dwell is sampled every this many seconds. A player within dwellAnchorRadiusBlocks of their anchor",
                "is idle and credits the sample to their cell; farther away the anchor moves to where they are."})
        @Config.RangeInt(min = 1, max = 300)
        public int dwellSampleSeconds = 10;

        @Config.Comment("Horizontal distance from the anchor, in blocks, within which a player counts as staying in place.")
        @Config.RangeInt(min = 4, max = 256)
        public int dwellAnchorRadiusBlocks = 32;

        @Config.Comment("Dwell cells are this many chunks wide.")
        @Config.RangeInt(min = 1, max = 64)
        public int cellSizeChunks = 8;

        @Config.Comment("A new hotspot within this many chunks of an existing one is merged into it.")
        @Config.RangeInt(min = 1, max = 64)
        public int mergeRadiusChunks = 8;

        @Config.Comment("A player's bed or respawn point becomes a hotspot at once.")
        public boolean homeFromBed = true;

        @Config.Comment({"A hotspot is worked on only while a player in its dimension is within this many chunks of it.",
                "0 = at any distance: pregen runs whenever the server has room."})
        @Config.RangeInt(min = 0, max = 4096)
        public int maxHotspotDistanceChunks = 0;

        @Config.Comment({"Wait for the player's own preload queue (stage 1) to finish before working on a hotspot. Off: the",
                "player's chunks, then preload, then stage 2 take the pipeline's room in that order, so stage 2 starts at once."})
        public boolean requirePlayerPreload = false;

        @Config.Comment({"Operations (a generation or a populate) per second, spread evenly: never more than one per tick, and only while",
                "the tick stays under maxTickMs. The terrain phase only queues work for the terrain workers and installs what",
                "they finished. Lower it if you see TPS hitches while stage 2 is working."})
        @Config.RangeInt(min = 1, max = 20)
        public int maxOpsPerSecond = 8;

        @Config.Comment("At most this many operations per hotspot per minute.")
        @Config.RangeInt(min = 1, max = 60000)
        public int maxOpsPerMinute = 1200;

        @Config.Comment("Runs only when the average tick and the current tick are both under this many ms.")
        @Config.RangeDouble(min = 1.0, max = 50.0)
        public double maxTickMs = 30.0;

        @Config.Comment("Log a warning (and tell operators) once this many chunks have been pregenerated by stage 2. 0 = off.")
        @Config.RangeInt(min = 0, max = 100000000)
        public int warnTotalChunks = 100000;

        @Config.Comment("Hard limit on chunks pregenerated by stage 2 (all dimensions). 0 = no limit.")
        @Config.RangeInt(min = 0, max = 100000000)
        public int maxTotalChunks = 0;

        @Config.Comment({"Accept home hotspots from another mod through ChunkStewardAPI.setHomeHotspots (Arcana Quest Tweaks' player homes).",
                "While a mod manages homes, Chunk Steward no longer creates hotspots from beds. False ignores the API."})
        public boolean acceptApiHotspots = true;

        @Config.Comment({"Populated radius, in chunks, of a home hotspot (terrain is generated one ring further). Worked as a wavefront,",
                "inner rings first. Other hotspots use radiusFull and radiusTerrain."})
        @Config.RangeInt(min = 1, max = 64)
        public int homeRadius = 30;

        @Config.Comment("Log a warning once this many chunks have been pregenerated for homes. 0 = off. Homes are not counted in warnTotalChunks.")
        @Config.RangeInt(min = 0, max = 100000000)
        public int warnHomeChunks = 0;

        @Config.Comment("Hard limit on chunks pregenerated for homes. 0 = no limit. Homes are not counted in maxTotalChunks.")
        @Config.RangeInt(min = 0, max = 100000000)
        public int maxHomeChunks = 0;
    }

    public static class Light {
        @Config.Comment({"Defer the per-tick sky light retry (Chunk.onTick -> checkLight) for chunks away from players and",
                "outside their travel direction while chunk generation is heavy. A deferred chunk is not sent to clients",
                "until its light pass runs."})
        public boolean deferEnabled = false;

        @Config.Comment("Chunks within this many chunks of a player are never deferred.")
        @Config.RangeInt(min = 0, max = 8)
        public int protectRadius = 2;

        @Config.Comment("Generation counts as heavy when chunk provision averages at least this many ms per tick.")
        @Config.RangeDouble(min = 0.0, max = 50.0)
        public double heavyGenMs = 5.0;

        @Config.Comment("At most this many deferred light passes per tick.")
        @Config.RangeInt(min = 1, max = 256)
        public int drainPerTick = 8;

        @Config.Comment("Time budget for deferred light passes per tick, in ms.")
        @Config.RangeDouble(min = 0.1, max = 20.0)
        public double drainBudgetMs = 2.0;

        @Config.Comment("Cap on queued light passes; past it chunks are lit at once.")
        @Config.RangeInt(min = 16, max = 65536)
        public int maxQueued = 4096;
    }

    public static class Dimensions {
        @Config.Comment("Dimension ids the mod applies to. Empty list with blacklist mode = all dimensions.")
        public int[] list = new int[0];

        @Config.Comment("true: the list is a whitelist. false: the list is a blacklist.")
        public boolean whitelist = false;
    }

    public static class Logging {
        @Config.Comment({"Log a status summary every this many seconds. 0 disables.",
                "Stage and world generator timing is only collected while this is above 0."})
        @Config.RangeInt(min = 0, max = 3600)
        public int statusIntervalSeconds = 0;

        @Config.Comment({"Write a per-chunk event trace of the generation pipeline to logs/chunksteward-trace.csv: when each",
                "terrain job was claimed by a worker, finished, installed or generated on the server thread, and each staged",
                "populate job. One line per event, capped at 400000 lines per session. Off by default."})
        public boolean pipelineTrace = false;

        @Config.Comment({"Client only. Sample the grass blocks of every chunk the client loads about three seconds after it arrives, and log a line",
                "for each chunk whose grass would render untinted (grey), with the client's block colour, its biome, the Roughly Enough IDs",
                "biome store on the client and the integrated server, and where the terrain came from. Also /csgrass [radius] on demand.",
                "A summary line follows every 30 seconds. Off by default."})
        public boolean grassTrace = false;

        @Config.Comment({"TEMPORARY diagnostics, verbose: every second, why chunk provision calls were passed, bypassed,",
                "admitted or deferred and what the populate gate did, plus a scan of the chunks around each player",
                "(missing, loaded but unpopulated, and why). Every line starts with 'dbg': grep dbg latest.log."})
        public boolean debug = false;

        @Config.Comment("Number of slowest world generators (IWorldGenerator classes) listed in the status log.")
        @Config.RangeInt(min = 0, max = 50)
        public int topGenerators = 8;
    }

    public static class Pipeline {
        @Config.Comment({"Master switch. With an empty allowedGenerators list this stays idle: no worker threads,",
                "no deferred chunks, and loading matches the build without a pipeline."})
        public boolean enabled = true;

        @Config.Comment({"Worker threads. 0 = max(1, min(2, available processors - 2)): 2 when at least four logical",
                "processors are present, otherwise 1. A set value is clamped to 1 or 2. Threads start only when a",
                "generator class is listed."})
        @Config.RangeInt(min = 0, max = 2)
        public int workers = 0;

        @Config.Comment("How many ranked jobs a snapshot keeps. The ranking window, not a count of concurrent generations.")
        @Config.RangeInt(min = 1, max = 64)
        public int maxInFlight = 16;

        @Config.Comment("Ready results waiting for the server thread. Workers stop claiming new jobs at this size.")
        @Config.RangeInt(min = 1, max = 1024)
        public int maxReady = 64;

        @Config.Comment({"Every 20 ticks, drop finished results nothing will take: a chunk that is already loaded, or one no player",
                "waits for after 15 seconds (120 for preload results). Without it a teleport can leave the ready map full",
                "and the workers parked. Turn off to compare."})
        public boolean sweepReady = true;

        @Config.Comment({"A chunk a player waits for may run this many past maxReady, and a worker held off by the cap still runs",
                "staged populate jobs. 0 = the old behaviour (workers stop at the cap)."})
        @Config.RangeInt(min = 0, max = 256)
        public int readyHeadroom = 16;

        @Config.Comment("Milliseconds the server thread waits on a worker that already claimed a job before generating it itself.")
        @Config.RangeInt(min = 0, max = 1000)
        public int stealWaitMs = 10;

        @Config.Comment({"A chunk inside the emergency radius that no worker has finished is not generated on the server thread at once:",
                "it waits up to this many server ticks for a worker (the ranking queues it first on the next tick, and a worker takes",
                "about 20 ms where the server thread takes about 200 ms with Depths Update). Login warmup is not delayed. 0 generates",
                "it at once, as before."})
        @Config.RangeInt(min = 0, max = 20)
        public int urgentWaitTicks = 3;

        @Config.Comment({"After a worker generates a chunk, compare what its biome provider answers at 64 points of the chunk with",
                "what the server thread's provider answers when the chunk is installed. A chunk that differs is discarded and generated",
                "on the server thread, and the mismatch is logged. Catches a mod whose biome layers give a worker copy different",
                "results (climate or latitude mods). Costs 64 cached biome lookups per chunk on each side."})
        public boolean biomeCheck = true;

        @Config.Comment({"The server thread asks its own biome provider for the biomes around each queued chunk and the worker",
                "generates from that, instead of asking a biome provider of its own. This is what keeps a worker on the same biome",
                "layout as the server when a mod (Geographicraft / Climate Control) builds the layout from layers with shared state.",
                "A worker waits for the snapshot before it starts a chunk. Costs about 2 to 4 ms of server thread per chunk."})
        public boolean biomeSnapshot = true;

        @Config.Comment({"Run Depths Update's work on a new chunk (the deep fill, caves, underground rivers and the sky light map)",
                "on the terrain worker, so the server thread only installs the finished chunk. Needs the Depths Update build",
                "this code was written against (a12) and the hook that lets the server skip Depths' own pass; otherwise it stays",
                "off and Depths runs on the server thread as before."})
        public boolean depthsPass = true;

        @Config.Comment({"SHA-256 (lowercase hex) of the MixinChunkProviderServer class file inside a Depths Update jar, for a build",
                "the worker pass may also run with. The pass is a copy of that handler in 1.12.2-1.0.0-a12, so only that build is",
                "accepted by default."})
        public String[] extraDepthsClassHashes = new String[0];

        @Config.Comment("Server thread milliseconds per tick spent taking biome snapshots (at least one per tick).")
        @Config.RangeInt(min = 1, max = 20)
        public int biomeSnapshotMs = 8;

        @Config.Comment({"Blocks around the chunk a snapshot covers. RTG-Plus reads biomes from -64 to +100 blocks around the chunk",
                "origin; a lookup outside the snapshot is answered by the worker's own copy and counted in the status line."})
        @Config.RangeInt(min = 16, max = 256)
        public int biomeSnapshotRadius = 80;

        @Config.Comment("Seconds before a claimed job is abandoned. The worker is not interrupted mid-chunk.")
        @Config.RangeInt(min = 1, max = 300)
        public int jobTimeoutSeconds = 30;

        @Config.Comment("Failures of one generator class in a dimension before that class stays on the server thread.")
        @Config.RangeInt(min = 1, max = 20)
        public int maxFailures = 3;

        @Config.Comment("Run the equivalence check at server start. Leave false. Verify is the command.")
        public boolean verifyOnStart = false;

        @Config.Comment({"Generator classes allowed off-thread. The class must be the one the dimension is running, not a parent.",
                "A listed class runs in every dimension that uses it. A clean verify of 10000 chunks adds the class.",
                "Empty = no off-thread generation. RTG is rtg.world.gen.ChunkGeneratorRTG."})
        public String[] allowedGenerators = new String[0];

        @Config.Comment("Preload and stage 2 may queue terrain behind player chunks. They install a result only when it is finished.")
        public boolean speculative = true;

        @Config.Comment({"When something other than the player throttle (a mod preparing a footprint, a command) makes the server",
                "thread generate or install a chunk, queue this many chunks around it on the workers so its next requests find",
                "finished chunks. 0 = off. Needs pipeline.speculative."})
        @Config.RangeInt(min = 0, max = 8)
        public int callerHintRadius = 3;

        @Config.Comment("Seconds a caller hint stays queued before it is forgotten.")
        @Config.RangeInt(min = 1, max = 600)
        public int callerHintSeconds = 30;

        @Config.Comment({"Start the workers before \"Preparing spawn area\" and queue the start region's terrain ahead of the loop, so a",
                "new world's first 625 chunks are not all generated on the server thread. False = workers start at the first tick."})
        public boolean spawnPrep = true;

        @Config.Comment("Spawn prep: how many chunks ahead of the prep loop are queued on the workers.")
        @Config.RangeInt(min = 2, max = 64)
        public int spawnPrepWindow = 16;

        @Config.Comment({"Spawn prep: also let staged populate and the worker light pass run during the prep (the prep applies their",
                "results itself, as a tick would) and wait for them at the end. False = terrain only; populate and light stay inline."})
        public boolean spawnPrepFeatures = true;

        @Config.Comment("Spawn prep: most seconds to wait at the end of the prep for staged populate and light jobs to finish. What is left finishes on normal ticks.")
        @Config.RangeInt(min = 1, max = 300)
        public int spawnPrepSettleSeconds = 30;

        @Config.Comment({"Accept ChunkStewardAPI.requestTerrain (version 8): a mod that loads a known set of chunks one at a time, such as",
                "Roguelike Dungeons preparing a footprint, hands over the whole ordered list and the workers generate it ahead.",
                "False ignores the call."})
        public boolean acceptApiTerrain = true;

        @Config.Comment("Seconds a terrain request lives without being released before it expires.")
        @Config.RangeInt(min = 10, max = 3600)
        public int apiRequestSeconds = 180;

        @Config.Comment("Most chunks of one terrain request that are accepted (the first ones, in order). All live requests together may hold four times this.")
        @Config.RangeInt(min = 1, max = 4096)
        public int apiMaxChunks = 1024;

        @Config.Comment("Terrain request chunks queued on the workers at once, in addition to the player chunks and ahead of speculative work.")
        @Config.RangeInt(min = 1, max = 64)
        public int apiWindow = 12;

        @Config.Comment("Finished terrain-request results waiting for the server thread; past this no more are queued, so a request cannot pin the ready map.")
        @Config.RangeInt(min = 1, max = 512)
        public int apiMaxReady = 32;

        @Config.Comment("Seconds a ready result may sit unused before it is dropped.")
        @Config.RangeInt(min = 1, max = 3600)
        public int readyTtlSeconds = 120;

        @Config.Comment({"CPU contention signal: thread (server-thread CPU time over tick wall time), system (host CPU load),",
                "or off. Sampling runs only while a generator class is listed. thread falls back to system."})
        public String cpuGuard = "thread";

        @Config.Comment("thread signal: a server-thread CPU ratio below this for cpuGuardSeconds counts as contention.")
        @Config.RangeDouble(min = 0.5, max = 1.0)
        public double cpuGuardRatio = 0.85;

        @Config.Comment("system signal: host CPU load above this for cpuGuardSeconds counts as contention.")
        @Config.RangeDouble(min = 0.5, max = 1.0)
        public double cpuGuardLoad = 0.90;

        @Config.Comment("Seconds the signal must stay past the line before it counts as contention.")
        @Config.RangeInt(min = 1, max = 60)
        public int cpuGuardSeconds = 3;

        @Config.Comment("Minimum seconds between worker-cap steps, down or up.")
        @Config.RangeInt(min = 1, max = 120)
        public int cpuGuardResumeSeconds = 10;
    }

    /**
     * Stores a generator list built by the caller and writes {@code chunksteward.cfg}. The same array means the class
     * was already listed.
     */
    public static void installAllowedGenerators(String[] next, String className) {
        if (next == pipeline.allowedGenerators) {
            return;
        }
        pipeline.allowedGenerators = next;
        ConfigManager.sync(ChunkSteward.MODID, Config.Type.INSTANCE);
        ChunkSteward.LOGGER.info("pipeline listed {}", className);
    }
}
