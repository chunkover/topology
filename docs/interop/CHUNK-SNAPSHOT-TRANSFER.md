# Chunk snapshot transfer boundary

**Status:** Experimental ABI v3 bulk transfer, Java 25 FFM downcall, and opt-in Fabric live-chunk extraction are implemented. CI passes. Asynchronous scheduling, epoch validation, and world-state commit are not implemented.

## Decision

Do not transfer block-state IDs through one FFM call per cell, and do not serialize the hot path through Cap'n Proto. ABI v3 exposes one bounded bulk operation that receives caller-owned FFM memory for the duration of a synchronous downcall. The ABI copies the input into Rust-owned memory before scheduling work and writes a compact result array into a caller-provided output segment.

This keeps the Minecraft objects and all live world ownership on the JVM, avoids long-lived cross-language aliases, and amortizes FFM call overhead.

## Exported operation

Exported C ABI signature:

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

## Lifecycle and stale results

This first bulk operation is synchronous and pure: it does not mutate Minecraft state or retain a chunk reference. The current command is synchronous and read-only, so it has no stale-result commit path. Any later asynchronous task API must carry a JVM-generated chunk generation/epoch and reject results if the chunk unloads or changes before commit. Any world mutation must occur on the owning Minecraft thread after revalidation.

## Validation gates

- Rust tests for pointer validation, alignment, undersized output, dimension overflow, and exact input length.
- JVM FFM integration test with a known synthetic snapshot and expected ordered summaries (implemented; CI passing).
- Empty and maximum-size input boundary tests.
- Verify the native function retains no caller pointer after return.
- Run Rust format/tests/Clippy and Java 25 FFM integration tests.
- The live Fabric extraction path is compiled in CI; a dedicated/integrated server launch and in-game command run remain required before claiming runtime validation.
