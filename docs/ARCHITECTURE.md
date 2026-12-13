# Architecture

## System overview

Topology is divided into a JVM control/integration plane and a native execution plane. The JVM remains the host for Minecraft and Java/Kotlin mods. Rust is used where native execution provides a measurable benefit and where data can be represented safely across the boundary.

```text
Topology
├── Loader (Kotlin / Java)
│   ├── discovery, metadata, dependency resolution
│   ├── lifecycle and public mod APIs
│   ├── Minecraft-version adapters
│   ├── bytecode transformation (ASM)
│   └── compatibility adapters
├── JVM integration
│   ├── hooks and task submission
│   ├── Java FFM / JNI boundary
│   └── client, integrated-server, dedicated-server adapters
├── Native runtime (Rust)
│   ├── scheduler and task graph
│   ├── ownership / synchronization primitives
│   ├── data-parallel kernels
│   ├── chunk and simulation support as validated
│   └── portable SIMD dispatch
└── Protocol / tooling
    ├── Cap'n Proto control and IPC schemas
    ├── diagnostics and metrics
    └── benchmark and compatibility harnesses
```

This is a logical architecture, not a requirement that every component run in a separate process. The default design is one Minecraft process with an in-process native library.

## Responsibilities

### JVM side

The JVM side owns Minecraft-facing lifecycle integration, mod discovery, class loading, bytecode transformation, and APIs exposed to Java/Kotlin mods. It is responsible for validating that a submitted operation is eligible for the execution mode requested by the caller.

### Native side

The Rust side owns native scheduling machinery and selected computational kernels. It must not directly mutate opaque JVM objects from worker threads. Data crossing into Rust should be explicit, bounded, and represented in stable native-friendly structures.

### Minecraft adapters

Version-specific code isolates mappings, internal method signatures, lifecycle hooks, and changes in Minecraft internals. Core scheduling code must not depend directly on obfuscated game classes. The loader now defines a version-neutral `RuntimeBridge` lifecycle contract and a `RuntimeLifecycle` coordinator: adapters report world, dimension, and chunk transitions using stable identifiers and coordinates, while the coordinator validates parent/child ordering and closes children before parents. This is an integration seam, not a Minecraft adapter; no game classes or native calls are wired to it yet.

## Execution boundary

Use Java's Foreign Function & Memory API (FFM) as the preferred modern interop direction, subject to the minimum supported Java version. JNI remains a fallback where compatibility or ecosystem constraints justify it. The boundary should batch work and exchange compact data rather than make chatty per-entity calls.

Cap'n Proto is intended for schemas, diagnostics, configuration, and optional process boundaries. It is not the default representation for every hot-path task.

## Class transformation

ASM is the JVM bytecode transformation tool. Transformations must be narrowly scoped, version-aware, deterministic, inspectable, and testable. Rust is not a substitute for JVM bytecode tooling: native Rust code cannot directly replace ASM's role in transforming Java class files.

## Failure containment

Native initialization failure must produce a clear diagnostic and, where safe, allow a documented JVM fallback. A native crash can terminate the process, so native code must be kept small at the boundary, fuzzed where practical, and covered by stress tests. The project must never silently continue after detecting corrupted world state.

## Architectural constraints

- No implicit thread-safety assumptions about third-party mods.
- No blocking wait on the main thread for work that itself requires the main thread.
- No unbounded task queues.
- No hidden serialization on high-frequency paths.
- No platform-specific optimization without runtime feature detection and fallback.
