# Staged light (`features.separateLight`, `features.populateHold`)

Goal: light runs once per chunk after its blocks are final, on a terrain worker, like 1.21's `light` status. Before this change, light was the largest single server-thread cost of a populate: in two 2026-10-28 profiles about 27% of the thread went to light (deferred relight queues and height-read replays). An earlier in-job `features.lightStage` ran inside each feature job and computed overlapping 2x2 windows up to four times per chunk; it is now retired in favour of the separate final light pass (`features.separateLight`, default `true`) paired with Chunk Steward's populate light hold (`features.populateHold`, default `true`).

## What vanilla computes

`World.checkLightFor` settles on the largest fixed point of one rule per cell:

```
opacity' = opacity;  if (opacity' >= 15 and emission > 0) opacity' = 1;  if (opacity' < 1) opacity' = 1
value    = opacity' >= 15 ? 0 : max(source, max over the 6 neighbours of (light(neighbour) - opacity'))
source   = sky light: 15 at or above the column's height, else 0;   block light: the emission
```

A column's height is one above its highest cell with opacity above zero. Because that fixed point is unique, a worker can compute a chunk's light from scratch, in one flood, and get the values vanilla's incremental updates converge to.

## Pieces

1. **`light.LightEngine`** (pure Java, tested against a brute-force fixed point): a box of cells with opacity and emission, optional fixed cells (the already-lit ring around the region), sky above the box. One bucket flood for sky light and one for block light.
2. **Window adapter** (`LightAdapter`): builds a box from the 4x4 read window around an aligned 2x2 tile (`opacity` from `IBlockState.getLightOpacity(world, pos)` for both inner cells and the 1-cell border ring, `emission` from `getLightValue(world, pos)`). Fixed border ring cells come from the neighbouring chunks' current light. Output: sky and block nibble arrays plus precipitation heights for the 2x2 tile.
3. **Boundary check filtering (`LightBoundary`, `LightResult`)**: after computing the 2x2 tile, `LightAdapter` compares inner border cells against their 1-cell border ring neighbours separately for sky (`skyBoundary`) and block (`blockBoundary`) light, capped at `features.lightBoundaryChecks` per channel:
   - Ring cells with `opacity >= 15` never receive light from neighbours and are skipped immediately.
   - Ring cells in chunks where `!ringChunk.isLightPopulated()` (unpopulated terrain-only edge chunks or chunks still awaiting their own `LightQueue` pass) are skipped so their own worker pass lights them instead of flooding stale borders on the server thread.
   - `LightAudit.applyPost` and `apply` call `World.checkLightFor(EnumSkyBlock.SKY/BLOCK, ...)` for only the channel(s) recorded, and `applyPost` boundary checks are counted (`boundary checks` in the status line).
4. **Separate light gate and queue (`LightGate`, `LightQueue`)**: when a staged populate finishes applying, `FeatureLane.installHeights` installs the written columns' final heights and `LightQueue.request` queues each aligned 2x2 tile the write window touched. A tile waits until its 3x3 writing chunks are loaded, terrain populated, and not held by a staged job (`FeatureLane`), or until `features.lightWaitTicks` (60) elapses. `LightAudit.takePostForWorker` runs post-populate jobs on workers ahead of terrain and staged work, serializing overlapping 4x4 post windows (`RUNNING_POST` + unapplied `FINISHED` post jobs) so adjacent tiles do not race with unlit borders.
5. **Server install (`LightStage.installFull` / `LightAudit.applyPost`)**: at tick end, if no chunk in the 4x4 window changed (`ChunkChanges`) or is held by `FeatureLane`, the server writes the nibble arrays and full precipitation heights into the 2x2 tile's chunks, marks them light populated, calls `PopulateScopes.lightInstalled` / `PopulateHold.dropPending`, and resends sections to watching players. A dropped tile re-queues in `LightQueue` up to `features.lightRetries` (3) times.
6. **`/chunksteward light verify [n]`** (`LightVerify`): compares the engine's output with what vanilla settles on for `n` chunks of a loaded world and reports any differing nibbles or precipitation-height mismatches.

## Known risks and edge cases

- Vanilla's updater has a range limit and known inconsistencies; the engine gives the exact fixed point, so minor differences around range limits can occur.
- Depths Update's extended storage (negative Y) changes the box's height range; the adapter takes the range from the chunk's storage array.
- If `features.separateLight` is explicitly turned off in config, `features.postPopulateLight` (default `false`) remains available to submit one-shot `LightAudit.submitPost` jobs after staged applies.

## Testing it

1. `/chunksteward light verify 20` after queues drain on newly generated terrain: verify clean nibble and precipitation-height comparison.
2. Check the `staged populate:` status line: `light pass: queued Q, submitted S, installed I, dropped D (retried R), boundary checks B, populate to light avg/max` and `populate hold: ... dropped by a light pass ...`.

## Audit and fix (`/chunksteward light fix [radius]` and periodic background audit)

The same engine can audit chunks that are already loaded. `light verify` showed block light missing near real emitters (fire, torch fungus, lava) in older worlds, as well as edge mismatches around vanilla `PopulateHold` fallback chunks or late neighbour updates, so the audit finds those cells and fixes them.

- Manual (`/chunksteward light fix [radius]`): the server thread picks stride-2 2x2 windows around the player and hands each to a terrain worker when it is idle (audits run behind generation, staged populate, and post-populate light work).
- Periodic background audit (`features.lightAuditEnabled`, default `true`): every `features.lightAuditIntervalTicks` (20) at tick end, when workers are active, TPS load factor is `1.0`, not save-paused, not in a slow-tick cooldown (> 20 ticks), not in a generation burst, and `LightAudit`, `LightQueue`, and `FeatureLane` are all empty, `LightAudit.periodicTick` peeks settled `2x2` tiles within `features.lightAuditRadiusChunks` (6) of players via `StageGate.peek` (never clearing `unloadQueued`, and skipping chunks held by `FeatureLane` or `PopulateHold`), queuing up to `features.lightAuditTilesPerRun` (2) nearest un-fingerprinted tiles.
- `LightAuditGate` keeps a bounded (`4096`) LRU/FIFO cache of 64-bit `ChunkChanges` fingerprints over each tile's 4x4 window, recorded only when an audit finishes `AUDIT_CLEAN` or `AUDIT_FIXED` (never when dropped as `AUDIT_CHANGED` / `AUDIT_FAILED`), so unchanged terrain is audited once; `AUDIT_FIXED` also invalidates the 4 cardinal neighbour tiles. Cleared on dimension unload and `SessionState.reset`.
- At tick end (3 ms budget) the server installs a result only if none of the window's chunks was replaced, held by a staged job (or `PopulateHold` for periodic audits), or had a block change since the audit began (`ChunkChanges`). Otherwise the result is dropped and counted as "changed".
- An install writes changed sections (`LightStage.installArrays`), runs channel-specific boundary checks, and resends changed sections to watching players (`PlayerChunkMapEntry`).
- `light status` prints queued, running, audited, fixed, clean, changed and failed counts.

## Precipitation height

The adapter records, per column of the 34x34 box, one above the highest block from Y 1 up whose material blocks movement or is a liquid, which is what `Chunk.getPrecipitationHeight` computes (and caches) for rain and snow. `LightStage.installFull` and `LightStage.installHeights` copy it into each chunk's precipitation height map so Serene Seasons and other height readers never trigger a server-thread column walk.

## Populate light hold (`features.populateHold`, API 6)

`features.populateHold` is on by default (`ChunkStewardAPI.providesPopulateRelight()` is `true`, and Arcana Quest Tweaks built for API 6 stands down its own recorder).

- **Record and hold:** While a server-thread populate runs (vanilla `Chunk.populate`, RTG-Plus `doPopulate`, and `FeatureLane` apply), `Chunk.relightBlock` and `World.checkLight` are recorded per chunk (`PopulateHold`), the opening `Chunk.checkLight` only marks the chunk terrain populated, and the chunk stays unsent (`isLightPopulated == false`). Reading a column height replays that one column first (`onHeightRead`).
- **Drain and settle:** `PopulateHoldQueue` drains nearest chunk first in a 4 ms slice per tick (8 ms within `populateHoldNearChunks`), at least one chunk per tick, none beyond that while the server is behind. Chunks within `populateHoldImmediateChunks` (1) of a player replay at populate return. When `features.enabled` and `features.separateLight` are active and a staged job, `LightQueue` entry, or `LightAudit` post job covers the chunk or a neighbour (`LightGate.shouldWaitForLightPass`), queued chunks settle before falling back to vanilla replay: up to `populateHoldNearSettleTicks` (100 ticks) near players and while pending up to `populateHoldMaxAgeTicks` (600 ticks) elsewhere (`populateHoldLightSettleTicks` = 300). Non-staged dimensions and chunks without pending worker light drain immediately without waiting.
- **Unload hold and pre-save flush fallback:** `MixinChunkProviderServer.queueUnload` cancels unload and sets `record.unloadRequested` (`PopulateHold.holdUnload`) while a chunk still has a pending record so workers can finish it; when `dropPending` or `replay` clears the record, `ChunkHolds.releaseNow` queues the unload again. Any chunk or world that unloads or saves for teardown before workers finish (`ChunkEvent.Unload`, `MixinDimensionManager` redirecting `WorldServer.saveAllChunks` inside `DimensionManager.unloadWorlds`, and `MixinMinecraftServer.stopServer` before `saveAllWorlds`) flushes pending records synchronously before NBT is written (`LightQueue.clear` and `LightAudit.clear`/`reset` drop pending worker tiles). Periodic autosave (`saveAllWorlds` during play) is intentionally not flushed so flight stays asynchronous.
