# Chunk snapshot transfer boundary

**Status:** Experimental ABI v4 chunk bulk transfer and scheduler-backed compute remain implemented; ABI v5 adds scheduler-backed multi-chunk region transfer. Fabric captures live chunk snapshots on the server thread, dispatches FFM from a bounded background executor, and rejects results invalidated by chunk unload/reload or any block-state ID change detected by an exact owner-thread snapshot comparison. CI validates the native ABI and Kotlin FFM paths. General world-state mutation/commit is not implemented. Fabric captures live chunk snapshots on the server thread, dispatches FFM from a bounded background executor, and rejects results invalidated by chunk unload/reload or any block-state ID change detected by an exact owner-thread snapshot comparison. CI passes. General world-state mutation/commit is not implemented.

## Decision

Do not transfer block-state IDs through one FFM call per cell, and do not serialize the hot path through Cap'n Proto. ABI v4 exposes a bounded bulk operation that receives caller-owned FFM memory for the duration of a synchronous downcall. The ABI copies the input into Rust-owned memory before scheduling work and writes a compact result array into a caller-provided output segment. The scheduler-backed entrypoint executes a task on the runtime's persistent Rust Scheduler/Rayon pool.

This keeps the Minecraft objects and all live world ownership on the JVM, avoids long-lived cross-language aliases, and amortizes FFM call overhead.

## Exported operation

Synchronous synthetic-data operation:

```c
int32_t topology_chunk_summarize(
    const uint32_t *block_state_ids,
    uint32_t block_count,
    uint32_t width,
    uint32_t depth,
    uint32_t height,
    int32_t min_y,
    TopologyColumnSummary *output,
    uint32_t output_capacity
);
```

`TopologyColumnSummary` is a fixed-layout C struct containing X/Z coordinates, a top-Y value, an explicit has-top flag, and a non-air count. Do not use Rust enum, bool, or native usize layout in the ABI.


The live-chunk operation additionally receives the runtime handle, native dimension handle, and signed chunk coordinates:

```c
int32_t topology_chunk_summarize_scheduled(
    uint64_t runtime,
    uint64_t dimension,
    int32_t chunk_x,
    int32_t chunk_z,
    const uint32_t *block_state_ids,
    uint32_t block_count,
    uint32_t width,
    uint32_t depth,
    uint32_t height,
    int32_t min_y,
    TopologyColumnSummary *output,
    uint32_t output_capacity
);
```

The ABI call is synchronous at the FFM boundary, but the Fabric adapter invokes it from a bounded executor (up to four bridge threads, queue capacity 16). The native operation submits the actual compute closure to the persistent runtime Scheduler; Rayon parallelizes the column kernel inside that scheduler task. Queue saturation is rejected rather than accumulating unbounded pending snapshots.

The caller must provide:
- non-null, suitably aligned input/output segments for non-empty buffers;
- exactly width × depth × height input elements;
- output capacity at least width × depth;
- dimensions within the existing snapshot cell limit;
- memory that remains alive and exclusively accessible for the full synchronous call.

The callee must validate dimensions and capacities before creating slices, copy the input into owned Rust memory, compute only from that copy, and write no more than width × depth output records. It must not retain either pointer after returning. Invalid arguments return the ABI invalid-argument status; internal failures return the internal status.

## Unsafe-code boundary

The core `topology-runtime` crate must continue to forbid unsafe code. Any raw-pointer conversion must be isolated in `topology-abi`, reviewed as a small FFI boundary, and protected by explicit null, alignment, length, capacity, and overflow checks. The workspace lint must not accidentally weaken the core crate's prohibition.

The Java side allocates both segments from a confined Arena, copies the input array, invokes the synchronous downcall, reads the output only after return, and closes the Arena after the call completes. No MemorySegment or native address escapes the FFM wrapper.

## Live Fabric capture

The Fabric adapter provides the opt-in server command `/topology analyze-chunk`. It obtains the player's current loaded `LevelChunk`, reads the world's `minY` and `height`, then copies every block state in Y-major, Z, X order using the official block-state raw ID mapping. Capture occurs on the server thread and uses a reusable mutable position object to avoid allocating a `BlockPos` for every cell. Only the resulting primitive `IntArray` crosses FFM; the native kernel copies it again into Rust-owned storage before Rayon processing.

The command is deliberately manual: it does not scan chunks on load or add work to every server tick. It reports the computed non-air count and highest non-air Y. It is a correctness/integration milestone, not evidence of a performance improvement.

## Native column-kernel memory access

The native summary kernel processes the Y-major snapshot as contiguous X/Z planes grouped into vertical batches of 16 layers. Rayon assigns independent batches to workers; each worker scans sequential state IDs and builds a private per-column partial summary. Partials are merged in deterministic batch order, summing non-air counts and retaining the highest world-space Y for each column. This avoids the former per-column traversal that jumped by an entire plane for each successive Y value, improving spatial locality while preserving the ABI and output ordering. The partial workspace is bounded by the number of vertical batches multiplied by the number of columns. This is an implementation-level locality improvement; no speedup claim is made until measured on representative workloads.

## Lifecycle and stale results

The native runtime resolves the currently loaded chunk context and captures its epoch when the task graph is admitted. The chunk's cancellation token is linked to dimension/world lifecycle cancellation. Unload advances the epoch and cancels the token; the task publishes its result only through `TaskContext::commit_if_current`. A missing chunk or stale/cancelled computation returns an ABI status instead of a successful result.

On the JVM side, the Fabric adapter tracks only currently loaded chunk coordinates using a monotonic generation sequence. It creates a `ChunkSnapshotRevision` token from the generation and the exact submitted block-state ID array. When native computation succeeds, completion is posted to the server thread. Before publishing the result, the adapter first checks that the generation is still current, then recaptures the full chunk block-state array on the server thread and compares every ID with the submitted snapshot. Unload removes the current generation; a reload receives a different sequence value. A changed block state or lifecycle therefore causes the result to be discarded.

The current command remains read-only. The reusable `OwnerThreadCommitProtocol` is a publication gate, not yet a general mutation commit protocol. It captures the designated owner thread, rejects off-thread calls, checks generation before reading current state, lazily compares the exact block-state snapshot, and invokes the supplied short publication action only when current: it validates block-state IDs only and does not cover block entities, entities, biomes, lighting, scheduled ticks, or other mod-owned state. It also requires a second full chunk scan on the server thread, so it is a correctness-first manual integration step rather than a performance optimization. Native code never receives a Minecraft object. Before adding any mutating workload, Topology must define complete per-workload revision coverage and perform all mutations on the owning Minecraft thread.

## Revision coverage

See [Chunk revision coverage contract](CHUNK-REVISION-COVERAGE.md) for the component matrix, mutation-hook requirements, and workload eligibility rules. The current revision token covers block-state IDs only; chunk lifecycle events are not mutation hooks.

## Validation gates

- Rust tests for pointer validation, alignment, undersized output, dimension overflow, and exact input length.
- JVM FFM integration test with a known synthetic snapshot and expected ordered summaries (implemented; CI passing).
- Scheduler-backed ABI/FFM test against a registered chunk context, including rejection after unload (implemented; CI passing).
- JVM unit tests for snapshot revision matching, load-generation mismatch, changed block-state IDs, changed snapshot length, owner-thread affinity, stale-action suppression, commit failure propagation, and deterministic completion-after-unload/unload-reload publication races (implemented; CI pending).
- Empty and maximum-size input boundary tests.
- Verify the native function retains no caller pointer after return.
- Run Rust format/tests/Clippy and Java 25 FFM integration tests (passing in CI run 49082906974).
- Add a live Fabric server test for owner-thread revalidation and save/load lifecycle coverage.
- The live Fabric extraction path is compiled in CI; a dedicated/integrated server launch and in-game command run remain required before claiming runtime validation.
