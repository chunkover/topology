# Paper Workload API

Topology exposes an opt-in workload API to other Paper plugins through
`TopologyPaperPlugin.workloads()`. This is a server-authoritative execution
boundary, not an automatic transformation of Paper's internal tick pipeline.

## Lifecycle

1. Obtain the API after Topology has completed native runtime initialization.
2. Construct a `WorkloadDefinition` using
   `SERVER_AUTHORITATIVE` and `DETACHED_READ_ONLY`.
3. Register that exact definition instance with `workloads().register(definition)`.
4. Explicitly submit the registered definition when its input is ready.
5. Close the returned registration when it is no longer needed.

Registration does not schedule work automatically.

## Thread and data ownership

| Stage | Thread | Permitted data |
| --- | --- | --- |
| `snapshotProvider.capture` | Paper server thread | Bukkit/Paper reads; copy needed values into owned detached data |
| `computer.compute` | bounded Topology worker | Detached immutable snapshot and pure computation; no Bukkit/Paper objects or world access |
| `validate` | Paper server thread | Re-read every declared input component and compare with the captured revision |
| `publish` | Paper server thread | Publish immutable results through the owning plugin's normal server-thread API |

The workload must use a trusted `CompositeChunkRevision` whose coverage
satisfies the descriptor's required revision components. The revision token
does not replace validation. The validation callback must check the current
source state. Return `DEFERRED` to spread expensive validation across ticks;
return `STALE` whenever the source changed, disappeared, or cannot be proven
current.

## Built-in chunk snapshot helper

`TopologyPaperWorkloads.captureChunkSnapshot(world, chunk)` captures a loaded chunk's block `Material` identities on the Paper server thread. The snapshot contains only primitive IDs, chunk coordinates, world bounds, and a load-generation token; `copyMaterialIds()` returns an owned copy for detached computation. The corresponding `isChunkSnapshotCurrent(world, chunk, snapshot)` rechecks that the same chunk generation is loaded and compares a fresh full-height Material-ID snapshot.

The IDs are Topology-local and deterministic by Material name for the running Paper API version. They are not Minecraft's internal BlockState IDs. This helper represents only block Material identity: it cannot distinguish properties such as facing, waterlogging, or age, and it does not cover block entities, entities, biomes, lighting, scheduled ticks, or plugin-owned state. Do not declare a workload eligible for any of those domains based on this helper.

## Native kernels

The API exposes a restricted `nativeKernels` facade. It deliberately does
not expose runtime lifecycle or close operations. A detached computer may
call an existing primitive-data native operation, such as a scheduled
chunk/region summary, from its worker thread. The call is synchronous from the JVM caller's perspective and must
not be moved onto the Paper server thread.

Never pass `World`, `Chunk`, `Block`, entities, block entities, Bukkit
collections, callbacks, or references into live game state across the native
boundary. Capture primitive arrays and stable identifiers on the server
thread. Validate the complete source snapshot again before publishing.

The Paper lifecycle uses `TopologyPaperWorkloads.NATIVE_WORLD_ID` as its native world ID and `nativeDimensionId(world)` for the world UUID-backed dimension ID. Pass these identifiers with the captured chunk coordinates to
`nativeKernels.summarizeChunk` or `nativeKernels.summarizeRegion`.

The current native summary kernels are specialized operations, not a general
native callback ABI. A custom computer that does not call a native kernel runs
on Topology's bounded JVM worker pool. Do not describe such work as
Rust-executed.

## Backpressure and shutdown

- Submission captures synchronously on the server thread.
- Admission is bounded. Handle `SATURATED`, `CLOSED`, and `Ineligible`
  outcomes without retrying in a tight loop.
- Completion draining is scheduled once per server tick with a bounded
  completion count and time budget.
- Closing the API cancels the drain task, stops accepting work, drains worker
  shutdown, and prevents pending results from being published.
- Topology closes the workload runtime before closing the native runtime, so
  worker downcalls do not intentionally outlive the native library lifetime.

## Support boundary

This API is Paper server-thread oriented. Folia is not supported: its region
ownership model requires a separate region-thread adapter and per-region
commit validation. This API does not make arbitrary Bukkit/Paper callbacks
safe for parallel execution and does not automatically parallelize vanilla
ticks, entity AI, block entities, or plugin event handlers.
