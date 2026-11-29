# Staged populate

Populate (`Chunk.populate`, RTG's `LatePopulatingChunk.doPopulate`) is the largest cost of a new chunk and it writes the live world, so it cannot move to a worker as one call. Staged populate moves one piece of it, RTG's biome decorations (`IRealisticBiome.rDecorate`: trees, plants, and the rest of the realistic biomes' decorations), onto a terrain worker and applies the result on the server thread. It is off by default (`features.enabled`). It needs the terrain pipeline running with `rtg.world.gen.ChunkGeneratorRTG` in `pipeline.allowedGenerators`, and it only runs with the RTG-Plus 9.0.3 classes (see below).

## What runs where

For one chunk (cx, cz), in the order an unstaged populate uses:

1. Server thread: the opening light check, structures, lakes, lava, dungeons (all as before).
2. At `rDecorate`: the server thread reads the generator's `Random` (two copies), checks the chunk can be staged, and hands the decorations to the **feature lane** as a job. The rest of `populate` and `GameRegistry.generateWorld` are skipped for this chunk.
3. A terrain worker takes the job when no terrain job is waiting. One job runs at a time.
4. At tick end the server thread **applies** finished jobs in the order they were created: the recorded block writes through the real `World.setBlockState` (original flags), the recorded light checks, then the rest of that chunk's populate (animals, ice and snow, the post-populate event, the light fix), then the mod `IWorldGenerator`s (next section), then `markDirty`. Up to `features.promoteMs` per tick, at least one job.

## Mod generators

With `features.modGenerators` (default true) the mod `IWorldGenerator`s of a staged chunk run in the same job as the decorations. They go through Forge's own `GameRegistry.generateWorld` loop, which a per-thread plan filters (`GeneratorPlan`, `MixinGameRegistry`), so each generator keeps Forge's per-chunk seed and the generators keep their relative order.

- When the decorations are submitted, a first pass over the loop, which runs nothing, lists which generators may go to a worker: all of them, except classes in `features.serverOnlyGenerators` and classes demoted this session.
- The job has two stages: the decorations, then the eligible generators, in one scope (the generators see the decorations' blocks). One worker pass and one apply per chunk.
- At apply the server thread replays the journal, runs the rest of RTG's populate (animals, ice and snow, the post-populate event, the light fix), then the generators that stay on the server thread (server-only or demoted), then `markDirty`. **Order differs from an unstaged populate in two ways:** the eligible mod generators run before the animals and the ice and snow pass (they do not see snow layers; snow is laid over what they placed), and the server-only generators run after the eligible ones instead of interleaved with them.
- If the generator stage aborts, the decorations' writes are kept and applied, and only the generator stage runs inline (with the same per-chunk seeds). If the decorations abort, both run inline.
- A generator that aborts a job or throws on a worker gets a strike (`features.demoteAfterAborts`, default 3); at that count the class runs on the server thread for the rest of the session. The status line counts demotions and the log names the class once.
- Each generator class has a lock: a worker run and a server-thread run of the same class never overlap (the server thread waits for the end of that one generator call). Other threads that touch a generator's static state are not covered; list such a generator in `serverOnlyGenerators`.
- Also answered from the job's window, or aborting it: `ChunkProviderServer.getLoadedChunk`/`loadChunk`/`provideChunk`, and aborting: entity list queries (`getEntitiesWithinAABB` and the excluding variants), `getVillageCollection`, `getMapStorage`, `getPerWorldStorage`.
- Default server-only list: AstralSorcery, Thaumcraft, The Betweenlands, Recurrent Complex (generators that keep global state, save world data or place tile entities and entities).

## What the worker sees (`FeatureScope`)

While a job runs, `World` calls made on that thread are answered from the job's own view (`MixinWorldFeature`); nothing in a loaded chunk changes.

- **Reads** come from the job's own writes first, then from 16 chunk objects captured when the job was accepted (the 4x4 window cx-1..cx+2, cz-1..cz+2, which RTG already requires to exist). The shared chunk map is never read, and a chunk is never generated.
- **Writes** go to a journal (`FeatureJournal`): block, flags, in order. Writes are allowed only in the 2x2 chunks cx..cx+1, cz..cz+1 (RTG decorates around the chunk centre offset by 8 blocks).
- **Heights** (`getHeight`, `canSeeSky`, precipitation height, top solid block) are worked out from the same view with the vanilla height-map rule, so a decoration placed after a tree sees the tree. The worker reads the height array directly and never calls `Chunk.getHeightValue`; before the job is accepted the server thread reads every column of the window once, which makes Arcana Quest Tweaks replay any pending light work on the server thread.
- **Light checks** (`World.checkLight`) are recorded and replayed on the server thread.
- **Anything else aborts the job**: a read or write outside the window, a block with a tile entity, a direct `Chunk.setBlockState` or `ExtendedBlockStorage.set`, `spawnEntity`, `scheduleUpdate`, `notifyBlockUpdate`, `markAndNotifyBlock`, `markChunkDirty`, `updateBlockTick`, `scheduleBlockUpdate`, `addBlockEvent`, `setTileEntity`, `addTileEntity`, `removeTileEntity`, `notifyNeighborsOfStateChange`. The tick and block-event calls are `WorldServer` overrides that do not call `super`. An aborted job is run inline on the server thread, with the same starting `Random` state, and gives the world the same blocks. The first 20 reasons are logged (`features.logAborts`).

## Ordering and holds

- A populate whose 4x4 window overlaps the window of a job that is not applied yet **waits** (`StageGate`, `PopulateQueue`). That keeps the order an unstaged populate has, where each chunk finishes before the next starts. The populate queue skips such chunks until the job is applied.
- Until a job is applied its chunk is **held**: `Chunk.isPopulated()` is false (so it is not sent), `queueUnload` is ignored, and the chunk is saved as not terrain populated and not light populated (so a crash loads it as unpopulated, not as a chunk without its decorations).
- A job that cannot finish is run inline: no workers (`pipeline` off, killed, worker cap 0) or longer than `features.maxWaitSeconds`. Dimension unload and server stop apply every job first.
- The decoration objects (trees and the rest) keep per-call state and are shared. A lock (`FeatureLane.decoLock`) makes a worker job and an inline decoration exclusive. It is only taken while staging is available.

## Random state

The job runs on a copy of the generator's `Random`. When it ends, the server thread sets the generator's `Random` to the state the job ended in before running the tail, so animals draw what they would have drawn. `Random` exposes no state, so `FeatureRandom` reads it from the serialized form and writes it back with `setSeed` (a pending Gaussian cannot be carried over; such a job is redone inline).

## RTG build guard

The staged tail is a copy of RTG-Plus 9.0.3. Staging runs only when the SHA-256 of `ChunkGeneratorRTG.class` and `LatePopulatingChunk.class` are those of 9.0.3 or are listed in `features.extraRtgClassHashes`. Otherwise staging is off and the log says so. Nothing else changes.

## Light (Arcana Quest Tweaks)

`ChunkStewardAPI.registerPopulateScope` (version 4) lets a mod bracket the work Chunk Steward finishes after the populate call returned. Arcana Quest Tweaks registers one so its populate relight records the applied writes and the tail the way it records an unstaged populate.

## Config (`features`)

| Key | Default | Meaning |
| --- | --- | --- |
| `enabled` | false | Stage RTG's decorations. |
| `maxQueued` | 24 | Chunks waiting for their staged work (also the threshold `FeatureLane.accepting` / `FeatureWindow.accepting` uses). Past this a populate runs inline. |
| `promoteMs` | 6 | Milliseconds per tick for applying finished jobs (at least one). |
| `maxWaitSeconds` | 10 | A job older than this is run inline. |
| `logAborts` | true | Log why a job fell back to the server thread, once per reason and mod class, with the call stack of the abort (`staged populate abort path:`, 18 frames). |
| `modGenerators` | true | Run the mod `IWorldGenerator`s of staged chunks on a worker too (with `enabled`). |
| `serverOnlyGenerators` | AstralSorcery, Thaumcraft, Thaumcraft Fix, Betweenlands, Recurrent Complex | Generator classes (full name, or package prefix ending in a dot) that always run on the server thread. An existing cfg keeps its old list. |
| `separateLight` | true | Compute a staged chunk's light once on a worker after its blocks are final ([staged-light.md](staged-light.md)). |
| `postPopulateLight` | false | Fallback post-populate worker light when `separateLight` is explicitly turned off. |
| `populateHold` | true | Record, hold, and replay populate light (API 6; replaces Arcana Quest Tweaks' recorder). |
| `populateHoldImmediateChunks` | 1 | Populated chunks within this radius of a player replay at populate return (-1 = never). |
| `populateHoldNearChunks` | 4 | Queued chunks within this radius drain first with an 8 ms slice. |
| `populateHoldMaxAgeTicks` | 600 | Maximum ticks a queued chunk waits before immediate replay. |
| `populateHoldLightSettleTicks` | 300 | Distant settle threshold while waiting for `separateLight`. |
| `populateHoldNearSettleTicks` | 100 | Near-player settle ticks before replaying ahead of `separateLight`. |
| `lightWaitTicks` | 60 | Ticks a 2x2 light tile waits for its 3x3 writing populates before running anyway. |
| `lightRetries` | 3 | Retries for a post-populate light tile dropped due to chunk changes. |
| `lightBoundaryChecks` | 4096 | Most cells outside the window checked per channel after a worker light install. |
| `lightAuditEnabled` | true | Periodically run idle-priority `LightAudit` checks over settled 2x2 tiles around players. |
| `lightAuditIntervalTicks` | 20 | Ticks between periodic light audit scan attempts. |
| `lightAuditRadiusChunks` | 6 | Square chunk radius around each player scanned by periodic light audits. |
| `lightAuditTilesPerRun` | 2 | Maximum 2x2 tiles queued per periodic light audit run. |
| `demoteAfterAborts` | 3 | Aborts or errors in one generator class before it is demoted for the session. |
| `extraRtgClassHashes` | empty | SHA-256 of RTG classes the staged tail may also run with. |

The status log has a `staged populate:` line each interval: queued, submitted, on worker, applied, inline by reason (tile entity, outside window, unsupported, timeout, error), not staged by reason (queue full, chunk not loaded, busy), mod generators staged / inline / demoted, average worker and wait time, and since the start of the session the mod classes behind the aborts and the worker time by generator. The Forge event bus logs an abort that passes through an event listener as an error with a stack trace; those lines are dropped (`FeatureLogFilter`), the abort is counted here.
`World.immediateBlockTick` (vanilla and mod liquid springs, `WorldGenLiquids`, `WorldGenHellLava`) runs the block tick in a job without setting `scheduledUpdatesAreImmediate`: that field is shared with the server thread, and the tick aborting on `scheduleUpdate` used to leave it set. The flag's only readers, `scheduleUpdate` and `updateBlockTick`, abort a job before they look at it, so the job behaves as before; the spring's writes are still journaled. Outside a job the call runs vanilla's sequence with the flag cleared in a `finally`.
`features.separateLight` (default `true`): light runs as a separate final pass after the job applies. At apply, `FeatureLane.installHeights` installs the final precipitation heights of the columns the job wrote (neighbouring populates read heights), and `LightQueue` requests light for each aligned 2x2 tile its write window touches. A tile is handed to a worker (`LightAudit.submitPost`) when the 3x3 chunks that write it are loaded, terrain populated and not held by a staged job (`LightGate`), or after `lightWaitTicks`; a dropped pass is tried again up to `lightRetries`. With `features.populateHold` (default `true`), Chunk Steward holds unlit chunks unsent and drops their pending records when `LightAudit.applyPost` installs worker light.

`getPerWorldStorage()` in a job returns `ScopeStorage`, a read-only view of the objects for the ids in `features.perWorldStorageReadable`. The read race is limited to plain fields the server thread updates; a mod that changes such data from a generator must not be listed.

A Fluidlogged API fluid write from a job (`setFluidState_Internal`) is journaled with the block writes and replayed through the real call on the server thread, so the live chunk capability is not touched from a worker. A job does not see its own fluid writes when it reads the fluid state back (only block writes are overlaid).

With `features.separateLight` disabled and `features.postPopulateLight` enabled, a staged job gets a one-shot `LightAudit.submitPost` job over its final blocks.

A finished job whose inline stages need the decoration lock does not block the server thread for it. `onTickEnd` scans the queue oldest first (`ApplyDeferral.pick`) and calls `DECO.tryLock()` for a candidate that needs it; when a worker holds the lock the job is passed over for this tick (`deferred applies`), and after 40 deferrals (`ApplyDeferral.MAX_DEFERRALS`) the server takes the lock by blocking, as `drain` and `drainAll` always do. A job that cannot go yet, because it is still running on a worker or is waiting for the lock, does not hold back a later job whose 4x4 read window does not overlap its own (`applied ahead`): the two read and write different chunks, so the order changes no block. A later job whose window overlaps keeps its place behind the earlier one.

The status line lists the five most common fallback reasons as `abort reasons (session) reason <- class xN`. Coordinates are dropped from the reason, so all `write outside the window` aborts of one class count together.

The `staged populate:` line also splits the server-thread apply time: `(scope X, replay X, light X, decoWait X, inline X, finish X, other X)` in ms per applied job, where `scope` is `PopulateScopes` begin and end, `replay` the recorded block writes, `light` inline light work if any, `decoWait` the wait for the decoration lock (zero when the job needs none), `inline` the stages run on the server thread, `finish` the RTG tail and server-only generators, and `other` the apply time outside those (it includes the `feature_apply` trace string, which is built even with tracing off). `journal writes N, distinct M` counts the whole journal of each replayed job against its distinct positions, so `N - M` is what coalescing the replay could skip. `light-relevant stale windows J (chunks C)` counts jobs, and window chunks, whose block changes affecting light (opacity or emission) happened between submit and apply. Crops and fluids do not count, and an earlier job in the lane applying into a neighbour does, so read it as the staleness a light-stage guard would face. With `logging.pipelineTrace` each apply also writes a `feature_apply_done` row with the segments in microseconds.

## Repeat populates

A chunk object is populated once. A trace showed a few chunks populated again every tick, each time through a staged job (one chunk 100 times in 24 s; 3950 of 5439 jobs were repeats). `RtgFeatures.repeatedPopulate` blocks a second RTG populate of the same loaded chunk object, counts it (`repeat populates blocked` in the status line), and logs the first twelve with the chunk's flags and the mod class that asked, so the cause can be found.

## Not covered

- RTG's decorations and the mod `IWorldGenerator`s are staged. Structure paste, lakes, dungeons, animals and ice and snow run on the server thread.
- A decoration that does something the list above aborts on is run inline every time; mod generators are demoted after repeated aborts (above), decorations are not.
- A populate that runs outside the queue (for example a mod that calls `Chunk.populate` itself) can still be staged, but a populate that is declined (queue full, chunk not loaded) runs everything inline.
- A job whose generator stage aborts after some generators ran on the worker runs the whole stage again inline from Forge's seeds. The worker's writes were only journaled, so the world is the same, but a generator that changes something else (static state, saved data) on a worker does it twice. List such a generator in `serverOnlyGenerators`.
- Reads of a loaded chunk that another server activity changes during a job (liquid flow in an already-sent neighbour, for one) are not locked; a torn read fails the job and it runs inline.
