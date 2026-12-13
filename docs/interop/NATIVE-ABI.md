# Native runtime ABI contract

**Status:** Experimental ABI v4. Runtime lifecycle, synchronous bounded summary, and epoch-aware scheduler-backed chunk-summary operations are implemented in Rust and exposed through Java 25 FFM. Fabric captures live chunk snapshots and invokes the scheduler-backed operation from a bounded background executor. No world-state mutation is performed.
**Date:** 2026-12-13  
Rust formatting is enforced by the repository CI.

## ABI version 4

ABI v4 retains the v2 lifecycle symbols and the v3 bulk compute operation, and adds a scheduler-backed operation:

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

The scheduler-backed entrypoint is:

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

It resolves the loaded native chunk context and executes the summary as a task on that runtime's persistent Scheduler/Rayon pool. The task captures the chunk epoch, observes the chunk cancellation token, and publishes its local result only through `TaskContext::commit_if_current`. Unload advances the chunk epoch and cancels its token. A missing/unloaded chunk returns status 2; a cancelled or stale task returns status 4. The downcall itself remains synchronous, so the Fabric adapter calls it only from its bounded background executor, never from the Minecraft server thread.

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
- 4: chunk computation was cancelled or its captured epoch became stale

Every exported function catches Rust panics and maps them to the internal status. The ABI assumes unwinding is enabled; `panic=abort` is incompatible with this containment contract.

## Safety boundary

Raw pointer handling is isolated in `topology-abi`. The `topology-runtime` core retains `unsafe_code = forbid`. The ABI validates all properties it can validate, but the caller's pointer-validity and exclusive-access obligations remain part of the C contract.

The chunk operations only read the supplied snapshot and write the supplied output. They never access or mutate Minecraft state. The scheduler-backed operation uses the native chunk lifecycle epoch to reject unload-stale work. Fabric additionally compares a monotonic JVM load-generation token before posting completion to the server thread, which rejects results after unload/reload. A general owner-thread world-state commit protocol and revision tracking for arbitrary vanilla/mod block mutations remain unimplemented.

## Validation and limitations

Rust unit tests cover the known summary result, malformed lengths, insufficient output capacity, overlapping buffers, and scheduler-backed execution against a loaded chunk context. Java FFM integration tests exercise both the synthetic and scheduler-backed paths when the native library path is configured.

Still outstanding:
- Add deterministic concurrent unload/reload race tests and cross-platform JVM FFM runtime validation.
- Launch Minecraft 26.4 and run the command in a real dedicated/integrated server.
- Add general owner-thread world-state commit and mutation-revision validation before any future write workload.
- Run live Minecraft correctness and performance tests.

This ABI is experimental and not a stable public compatibility promise.
