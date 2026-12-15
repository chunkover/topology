# Region snapshot compute contract

**Status:** Native bounded region snapshot aggregation and deterministic parallel chunk summaries are implemented. Fabric does not yet capture or submit region snapshots, and no gameplay workload uses this API.

## Purpose

A region is the first useful aggregation boundary above one chunk. The native API accepts multiple detached chunk snapshots, validates that every coordinate belongs to the declared region, and computes independent per-chunk summaries concurrently. This provides a concrete multi-chunk execution primitive without exposing Minecraft objects to native workers.

## Data contract

- Each input contains signed chunk coordinates and an immutable `ChunkSnapshot`.
- The snapshot retains only copied primitive block-state IDs.
- All chunks must map to the supplied region coordinates using the supplied `RegionLayout`.
- Duplicate chunk coordinates are rejected.
- Inputs are sorted by chunk Z, then X before storage.
- The collection is non-empty and bounded to 256 chunks and 4,194,304 aggregate block-state cells (16 MiB of u32 IDs).
- Individual chunk snapshots retain the existing 131,072-cell limit.
- Negative coordinates use Euclidean division through `RegionLayout::region_coordinates`.

## Execution

`summarize_region` dispatches independent chunk summaries through Rayon. Each chunk summary uses the existing cache-local vertical-batch kernel. Results preserve the snapshot's stable Z/X chunk ordering, and each chunk's columns preserve the existing Z/X local ordering.

The current operation is deliberately independent per chunk. It does not infer neighbor availability, read live world state, exchange mutable chunk ownership, or perform cross-boundary simulation. Future region algorithms must declare neighbor dependencies explicitly and define their missing-neighbor policy before implementation.

## Fabric capture and revalidation adapter

`FabricRegionSnapshotAdapter` now creates an incremental `FabricRegionCaptureSession` from chunk coordinates, region coordinates, and a region width. The caller supplies a non-loading lookup for already-loaded `LevelChunk` instances and a generation lookup on each pump. The session verifies level identity, region membership, unique coordinates, and an active positive lifecycle generation. It sorts by Z then X and copies each chunk through the existing primitive block-state adapter. The session retains only coordinates and detached arrays, never live chunk references.

The JVM capture is bounded to 256 chunks and 4,194,304 aggregate block-state cells. It records the world's `minY` and height. `pump` accepts both a maximum chunk count and a wall-clock allowance; it checks the time allowance between chunks, because one full chunk copy is not preemptible. The intended integration is a small per-tick chunk allowance. Its revision check must be invoked on the owner thread and re-fetches each contributing chunk using a non-loading lookup. It returns false if any chunk is unavailable, belongs to another level, has a different generation, or has different block-state IDs. This makes validation all-or-nothing across the captured region.

A GameTest exercises two loaded chunks, one-chunk-per-pump admission, deterministic ordering, successful unchanged validation, and invalidation when one contributing chunk changes.

## Remaining safety boundary

The adapter is a capture/validation primitive only. Its incremental pump is not yet connected to the server tick budget, a region workload, FFM transfer, or publication path. A future integration must:
1. Select only already-loaded chunks on the server owner thread.
2. Respect a per-tick capture budget; the aggregate cell cap is a hard memory bound, not a tick-time guarantee.
3. Dispatch only detached immutable data.
4. Revalidate every contributing chunk before publishing any result.
5. Discard the entire aggregate result if any required source chunk is stale, unloaded, replaced, or changed.

A region result cannot be partially published based on only the chunks that remain current. The current adapter deliberately leaves scheduling and native transfer to the next integration stage.

## Non-goals and limitations

- No automatic region scans on chunk load or every tick.
- No world mutation, block placement, lighting, fluid, entity, or Block Entity processing.
- No claim that a region's chunks are all loaded or form a complete rectangle.
- No claim of whole-game acceleration.
- No benchmark claim; the current milestone establishes bounded behavior, deterministic ordering, and a reusable execution boundary.

## Tests

Rust tests cover deterministic repeated output, stable signed-coordinate ordering, negative-coordinate region membership, duplicate rejection, out-of-region rejection, and aggregate cell-budget rejection.
