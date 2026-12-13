# Architecture

## Product-level constraints

Topology is designed around eight principles: measured performance, staged compatibility, explicit concurrency safety, scoped determinism, observability, adaptive execution, developer experience, and reliability. Their definitions and non-promises are normative in [Product principles](PRODUCT-PRINCIPLES.md).

These principles constrain the architecture; they do not imply that every capability is implemented. See [Implementation status](STATUS.md).

## System overview

Topology is divided into a JVM control/integration plane and a native execution plane. The JVM remains the host for Minecraft and Java/Kotlin mods. Rust is used where native execution provides a measurable benefit and where data can be represented safely across the boundary.

```text
Topology
├── Loader (Kotlin / Java)
│   ├── discovery, metadata, dependency resolution
│   ├── lifecycle and public mod APIs
│   ├── Minecraft-version adapters
│   ├── bytecode transformation (ASM)
│   └── compatibility adapters + conformance
├── JVM integration
│   ├── hooks and task submission
│   ├── Java FFM / JNI boundary
│   └── client, integrated-server, dedicated-server adapters
├── Native runtime (Rust)
│   ├── dependency/access-aware scheduler
│   ├── ownership, epochs, synchronization
│   ├── data-oriented batch storage and memory pools
│   ├── scalar and runtime-dispatched SIMD kernels
│   ├── backend-neutral compute API
│   └── optional GPU compute backends
├── Adaptive Execution Planner
│   ├── kernel capability / determinism contracts
│   ├── CPU vs SIMD vs GPU eligibility
│   ├── size thresholds and transfer-cost model
│   └── explainable policy and decision traces
└── Protocol / tooling
    ├── Cap'n Proto control and IPC schemas
    ├── bounded diagnostics, metrics, and traces
    └── benchmark, determinism, and compatibility harnesses
```

This is a logical architecture, not a requirement that every component run in a separate process. The default design is one Minecraft process with an in-process native library. A GPU backend, if enabled, is another execution device within that process, not a second authority for game state.

## Responsibilities

### JVM side

The JVM side owns Minecraft-facing lifecycle integration, mod discovery, class loading, bytecode transformation, and APIs exposed to Java/Kotlin mods. It is responsible for validating that a submitted operation is eligible for the execution mode requested by the caller.

### Native side

The Rust side owns native scheduling machinery and selected computational kernels. It must not directly mutate opaque JVM objects from worker threads. Data crossing into Rust should be explicit, bounded, and represented in stable native-friendly structures.

### Minecraft adapters

Version-specific code isolates mappings, internal method signatures, lifecycle hooks, and changes in Minecraft internals. Core scheduling code must not depend directly on game classes. The loader defines a version-neutral RuntimeBridge lifecycle contract and RuntimeLifecycle coordinator. The Fabric 26.4 server-side adapter forwards server-level and chunk lifecycle events using identifiers and coordinates. The opt-in `/topology analyze-chunk` path additionally copies a bounded block-state ID snapshot on the server thread for detached native read-only computation. It does not provide general mutation hooks or broad game-data coverage; see [Chunk revision coverage](interop/CHUNK-REVISION-COVERAGE.md).

## Execution boundary

Use Java's Foreign Function & Memory API (FFM) as the preferred modern interop direction, subject to the minimum supported Java version. JNI remains a fallback where compatibility or ecosystem constraints justify it. The boundary should batch work and exchange compact data rather than make chatty per-entity calls.

Cap'n Proto is intended for schemas, diagnostics, configuration, and optional process boundaries. It is not the default representation for every hot-path task.

## Heterogeneous compute path

All compute kernels expose explicit input/output contracts, supported execution backends, determinism requirements, cancellation behavior, and maximum batch/resource bounds. The Adaptive Execution Planner may choose scalar CPU, SIMD CPU, or GPU only among implementations that satisfy the same kernel contract.

- **Scalar CPU** is the reference implementation and universal fallback.
- **SIMD CPU** is selected through runtime CPU and OS-state feature detection. The binary must remain runnable when optimized features are unavailable.
- **GPU** is restricted to large, batchable numeric workloads. Inputs are copied into owned staging/device buffers; asynchronous results carry their source epoch and are discarded if stale. GPU code never dereferences JVM objects or commits directly to live world state.
- **Commit** is performed through the owning Minecraft/JVM thread after validation of epoch, chunk/region ownership, and relevant dependencies.

The planner begins with deterministic, benchmark-derived thresholds. It records decision reason, estimated transfer/setup cost, selected backend, and observed duration. Profile data may refine thresholds, but correctness eligibility is never learned or guessed.

## Determinism and replay

Determinism is specified per kernel or task group, not assumed globally for Minecraft. Contracts identify stable input requirements, ordering constraints, numeric equivalence (bitwise or tolerance-based), and permitted backend variation. Scheduler traces should capture enough metadata to reproduce Topology's scheduling decisions without recording world contents by default. Replay and comparison tooling must distinguish deterministic workloads from workloads whose contract permits bounded variation.

## Observability and diagnostics

The runtime should expose bounded metrics and traces for queue depth, wait/run time, worker utilization, task outcomes, cancellation, stale-result rejection, memory pressure, and backend decisions. Planner decisions must be explainable, including rejected backends and their eligibility/cost reason. Instrumentation overhead must be measurable and configurable; trace storage must be bounded. Diagnostic bundles should avoid collecting world data or other sensitive content by default.

## Compatibility and developer contracts

Compatibility adapters publish explicit levels: loading, API compatibility, behavior compatibility, and parallel-safe integration. These levels are not interchangeable. Public task APIs must make thread affinity, access declarations, cancellation, ownership, and result application visible. Unknown or legacy callbacks retain their established execution affinity until a specific integration has passed conformance and safety tests.

## Failure containment

Native initialization failure must produce a clear diagnostic and, where safe, allow a documented JVM fallback. GPU initialization or device loss must disable that backend and return eligible work to CPU execution. A native crash can terminate the process, so native code must be kept small at the boundary, fuzzed where practical, and covered by stress tests. The project must never silently continue after detecting corrupted world state.

## Class transformation

ASM is the JVM bytecode transformation tool. Transformations must be narrowly scoped, version-aware, deterministic, inspectable, and testable. Rust is not a substitute for JVM bytecode tooling.

## Architectural constraints

- No implicit thread-safety assumptions about third-party mods.
- No blocking wait on the main thread for work that itself requires the main thread.
- No unbounded task queues, trace retention, or GPU submission queues.
- No hidden serialization on high-frequency paths.
- No platform-specific optimization without runtime feature detection and fallback.
- No GPU/CPU backend may bypass ownership, epoch, or result validation.
- Profiling history may tune cost estimates but cannot grant compatibility or safety eligibility.
