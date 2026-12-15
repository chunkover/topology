# Region snapshot compute contract

**Status:** Native bounded region snapshot aggregation, deterministic parallel chunk summaries, incremental Fabric capture, scheduler-backed FFM transfer, and owner-thread result validation are implemented. The opt-in `/topology analyze-region` diagnostic exercises this path; it is not automatic gameplay optimization.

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

## Fabric capture, scheduling, and publication

`FabricRegionSnapshotAdapter` creates an incremental `FabricRegionCaptureSession` from a deterministic, Z/X-sorted sample of already-tracked loaded chunk coordinates in one 8×8 region. It selects at most the number of chunks that fit the 4,194,304-cell aggregate cap for the world's current height; when more chunks are loaded, the remaining coordinates are not included in that request. It never requests or loads chunks. Each pump re-fetches at most the configured number of chunks using a non-loading lookup, checks the level and lifecycle generation, and copies primitive block-state IDs. The session retains only coordinates and detached arrays, never live `LevelChunk` references.

The capture is bounded to 64 chunks for the current 8×8 Fabric region layout and to 4,194,304 aggregate block-state cells. It records the world's `minY` and height. The END_SERVER_TICK integration admits at most one chunk copy per tick for region capture, sharing the existing adaptive budget with other workload sessions. The wall-clock allowance is checked between chunks; one chunk copy itself is not preemptible.

After capture, the typed workload computer flattens the detached snapshots and calls Java 25 FFM. ABI v5 exposes `topology_region_summarize_scheduled`, which validates the region coordinates and bounds, verifies every chunk is registered as loaded in the native dimension, links cancellation to all contributing chunk lifecycles, and runs `summarize_region` on the native scheduler. Input and output memory is owned by a confined per-call Arena and no pointer is retained.

The result is not published immediately on completion. `FabricRegionValidationSession` performs a cheap owner-thread preflight of one contributing chunk's identity, load generation, and observed `LevelChunk#setBlockState` mutation epoch per completion pass. The epoch is an early invalidation hint only; it may miss section-level or other bypass writes and never replaces exact comparison. The workload coordinator supports deferred validation: a pending result is requeued for a later drain pass without releasing its admission permit, and it is never retried repeatedly within the same drain. Once every contributor passes preflight, `OwnerThreadCommitProtocol` performs a final exact comparison of every chunk's block-state IDs and generations in one owner-thread callback. This final scan closes the race in which an earlier chunk changes after its staged preflight. The final scan is bounded by the region cell cap but is non-preemptible and can exceed the cooperative tick budget for a maximum-sized region; `/topology analyze-region` is therefore an explicit diagnostic, not an automatic tick workload.

The opt-in `/topology analyze-region` command summarizes the currently tracked loaded chunks in the player's 8×8 region. It does not load missing chunks, scan every region on every tick, or mutate the world. GameTests cover incremental capture, stale invalidation, and the observed `LevelChunk#setBlockState` epoch hook; native ABI and Kotlin FFM tests cover multi-chunk summaries and missing native chunk rejection.

## Remaining safety boundary

This remains a read-only diagnostic workload. The region kernel computes independent chunk column summaries; it does not perform cross-chunk simulation, neighbor exchange, block entities, entities, lighting, fluids, or world mutations. The revision contract covers exact block-state IDs plus chunk load generations only.

## Non-goals and limitations

- No automatic region scans on chunk load or every tick.
- No world mutation, block placement, lighting, fluid, entity, or Block Entity processing.
- No claim that a region's chunks are all loaded or form a complete rectangle.
- No claim of whole-game acceleration.
- No benchmark claim; the current milestone establishes bounded behavior, deterministic ordering, and a reusable execution boundary.

## Tests

Rust tests cover deterministic repeated output, stable signed-coordinate ordering, negative-coordinate region membership, duplicate rejection, out-of-region rejection, and aggregate cell-budget rejection.
