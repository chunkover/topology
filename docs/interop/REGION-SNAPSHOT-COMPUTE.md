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

## Safety boundary

Capture and revalidation remain JVM/Fabric responsibilities. A future Fabric adapter must:
1. Select only already-loaded chunks on the server owner thread.
2. Capture a bounded set of primitive block-state snapshots.
3. Record each chunk's lifecycle generation and exact source revision.
4. Dispatch only detached immutable data.
5. Revalidate every contributing chunk before publishing any result.
6. Discard the entire aggregate result if any required source chunk is stale, unloaded, replaced, or changed.

A region result cannot be partially published based on only the chunks that remain current. The first integration should remain read-only until all contributing chunk revisions can be validated together.

## Non-goals and limitations

- No automatic region scans on chunk load or every tick.
- No world mutation, block placement, lighting, fluid, entity, or Block Entity processing.
- No claim that a region's chunks are all loaded or form a complete rectangle.
- No claim of whole-game acceleration.
- No benchmark claim; the current milestone establishes bounded behavior, deterministic ordering, and a reusable execution boundary.

## Tests

Rust tests cover deterministic repeated output, stable signed-coordinate ordering, negative-coordinate region membership, duplicate rejection, out-of-region rejection, and aggregate cell-budget rejection.
