# Native runtime ABI contract

**Status:** Experimental ABI v3. Runtime lifecycle and synchronous bounded chunk-summary transfer are implemented in Rust and exposed through Java 25 FFM. This is not yet connected to live Minecraft chunk extraction or commit.
**Date:** 2026-12-13  
Rust formatting is enforced by the repository CI.

## ABI version 3

ABI v3 retains all v2 lifecycle symbols and adds one bulk compute operation:

```c
typedef struct {
    uint16_t x;
    uint16_t z;
    int32_t top_y;
    uint32_t has_top;
    uint32_t non_air_blocks;
} TopologyColumnSummary;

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

The record is a fixed 16-byte C layout. `has_top` is exactly 0 or 1; `top_y` is meaningful only when it is 1. The result order is Z-major then X. State ID zero is treated as air by this initial prototype.

The function is synchronous. It validates non-null pointers, alignment, dimensions, exact input count, output capacity, arithmetic bounds, and non-overlapping input/output ranges. It copies the input into Rust-owned storage before computation and does not retain caller pointers. The caller must still provide valid readable/writable memory for the declared ranges and keep it exclusively accessible for the duration of the call; arbitrary invalid addresses cannot be made safe by checking their numeric values.

The maximum input is 131,072 cells. Width, depth, and height must each fit the snapshot representation. The Y range must not overflow signed 32-bit coordinates. Output capacity must be at least width × depth.

## FFM ownership

Java 25 FFM allocates input and output segments from a confined per-call Arena. It performs one downcall for the complete snapshot, reads the output only after the call returns, and closes the Arena before returning. Neither MemorySegment nor a native address escapes the Java method.

Kotlin exposes this operation as `NativeFfmRuntimeControl.summarizeChunk`, returning immutable column summary values. It accepts copied integer IDs, not Minecraft objects. The method is a native compute primitive and is not currently invoked by the Fabric adapter.

## Existing lifecycle ABI

The ABI also exports runtime/world/dimension/chunk lifecycle functions using opaque fixed-width handles and signed chunk coordinates. Create calls encode the status in the high byte and the handle in the low 56 bits. Status values:

- 0: success
- 1: invalid argument
- 2: unknown or already-destroyed handle
- 3: internal runtime failure

Every exported function catches Rust panics and maps them to the internal status. The ABI assumes unwinding is enabled; `panic=abort` is incompatible with this containment contract.

## Safety boundary

Raw pointer handling is isolated in `topology-abi`. The `topology-runtime` core retains `unsafe_code = forbid`. The ABI validates all properties it can validate, but the caller's pointer-validity and exclusive-access obligations remain part of the C contract.

The chunk operation only reads the supplied snapshot and writes the supplied output. It never accesses or mutates Minecraft state. Future asynchronous compute must carry a chunk generation/epoch and commit results on the JVM owner thread only after revalidation.

## Validation and limitations

Rust unit tests cover the known summary result, malformed lengths, insufficient output capacity, and overlapping buffers. Java FFM integration tests exercise the same synthetic snapshot when the native library path is configured.

Still outstanding:
- Execute Rust formatting, tests, and Clippy after this change.
- Execute Java 25 FFM integration tests against the ABI v3 library.
- Add null/alignment/Y-range boundary tests and cross-platform FFM runtime validation.
- Capture real block-state IDs from a Minecraft 26.4 chunk.
- Validate chunk generation/ownership and commit on the Minecraft owner thread.
- Run live Minecraft correctness and performance tests.

This ABI is experimental and not a stable public compatibility promise.
