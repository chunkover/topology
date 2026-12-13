# Native runtime ABI contract (draft)

**Status:** Experimental ABI v2 control and lifecycle operations implemented in Rust and connected through Java 25 FFM; ABI stability and Minecraft game hooks are not implemented.  
**Scope:** The first in-process JVM-to-Rust control boundary only.  
**Date:** 2026-12-13

## Goals

The binding proves that a JVM can load the native library, check compatibility, create a Rust Scheduler runtime, and manage opaque World/Dimension/Chunk lifecycle scopes. It is not the Minecraft world API: no Minecraft objects cross the ABI, and lifecycle events carry only opaque handles and signed chunk coordinates.

## Experimental v2 surface

The ABI remains scalar-only and avoids borrowed strings, buffers, callbacks, and pointers:

| Operation | Input | Output |
|---|---|---|
| ABI version | none | u32 |
| Create runtime | worker count u32 | packed status + runtime handle |
| Create world | runtime handle | packed status + world handle |
| Create dimension | runtime handle, world handle | packed status + dimension handle |
| Load chunk | runtime handle, dimension handle, x/z i32 | status i32 |
| Unload chunk | runtime handle, dimension handle, x/z i32 | status i32 |
| Destroy dimension | runtime handle, world handle, dimension handle | status i32 |
| Destroy world | runtime handle, world handle | status i32 |
| Cancel runtime | runtime handle | status i32 |
| Destroy runtime | runtime handle | status i32 |

The handle is process-local, opaque, non-zero on success, and valid only for the lifetime of the loaded native library instance. It must not be persisted, sent over IPC, or interpreted by callers. Rust's current RuntimeHandle is a u64 wrapper and remains the source of truth.

Create operations return a packed u64: the high byte is the status code and the low 56 bits are the handle. Status zero means success; a zero handle is never valid. Runtime, world, and dimension handles are opaque, non-zero, and limited to 56 bits. Child handles are scoped to their owning runtime; a dimension handle is also bound to its parent world. This encoding is experimental v2 and may change before a stable release.

## Exported symbols

The Rust crate `topology-abi` exports these symbols:

- `topology_abi_version() -> u32`
- `topology_runtime_create(worker_count: u32) -> u64`
- `topology_world_create(runtime: u64) -> u64`\n- `topology_dimension_create(runtime: u64, world: u64) -> u64`\n- `topology_chunk_load(runtime: u64, dimension: u64, x: i32, z: i32) -> i32`\n- `topology_chunk_unload(runtime: u64, dimension: u64, x: i32, z: i32) -> i32`\n- `topology_dimension_destroy(runtime: u64, world: u64, dimension: u64) -> i32`\n- `topology_world_destroy(runtime: u64, world: u64) -> i32`\n- `topology_runtime_cancel(handle: u64) -> i32`
- `topology_runtime_destroy(handle: u64) -> i32`

The ABI crate is isolated from `topology-runtime`, which retains the workspace-level `unsafe_code = forbid` policy. The exported signatures use fixed-width scalar values only. Every entry point contains Rust panics with `catch_unwind`; this assumes the library is built with unwinding enabled rather than `panic=abort`.

The JVM side uses Java 25's finalized FFM API. `NativeFfmBindings` resolves the ABI v2 symbols through a shared `Arena` and creates typed downcall MethodHandles. `NativeFfmRuntimeControl` decodes packed create results, maps non-zero status values to `NativeRuntimeStatusException`, retains Minecraft world/dimension string IDs in Kotlin-side maps, and forwards only opaque handles and signed coordinates. It cancels/destroys remaining runtimes before closing the Arena. The current classpath-based test launch explicitly enables native access with `--enable-native-access=ALL-UNNAMED`.

The Java 25 FFM implementation now implements the lifecycle-capable `NativeRuntimeApi`. Kotlin retains Minecraft's string identifiers and maps them to opaque native handles; only numeric handles and chunk coordinates cross the ABI. This remains a lifecycle registry bridge, not a Minecraft object adapter or a game hook.

## Status model

The first status set should be stable and intentionally small:

- 0: success
- 1: invalid argument (including zero worker count)
- 2: unknown or already-destroyed handle
- 3: internal runtime failure
- 4: reserved for ABI/version mismatch (reported by the loader's version check)

Detailed Rust errors remain internal diagnostics. Never expose Rust enum layout, String, Result, panic payloads, or compiler-specific types over the ABI.

## Ownership and concurrency

- The native library owns the process-local runtime registry.
- A handle identifies exactly one Scheduler instance.
- Calls may arrive concurrently from JVM threads.
- Runtime destroy first removes the runtime from lookup, closes lifecycle admission, cancels/unloads all world scopes (cascading through dimensions and chunks), then shuts down the Scheduler and drains accepted work. Child destroy operations invalidate their descendants before returning.
- Calls that race with destroy may either complete before shutdown or receive the unknown-handle/shutdown status. They must not access freed memory.
- Destroy is not a force-stop mechanism. Tasks that ignore cancellation can delay destruction.
- The JVM bridge owns the handle and must destroy it exactly once. A failed destroy is surfaced to the caller; it must not silently pretend cleanup succeeded.

## Panic and exception containment

No Rust panic may unwind across an extern C boundary. Every exported operation must contain panics at the boundary and map them to the internal failure status. The boundary must also define what happens if a panic poisons the runtime registry.

On the JVM side, status values become typed exceptions or explicit results. Do not rely on native crashes or platform-specific error strings for control flow.

## Safety and implementation decision

The project selected a narrowly isolated `topology-abi` crate for exported C symbols. The core `topology-runtime` crate retains `unsafe_code = forbid`; the ABI crate uses fixed-width scalar signatures and does not accept pointers or expose native memory. This is an experimental boundary, not a blanket relaxation of the core runtime policy.

Java 25 is the initial JVM baseline. FFM is preferred over JNI for the control boundary. The current Linux CI integration proves library loading and scalar lifecycle downcalls; symbol packaging and runtime loading still need platform-specific validation on Windows and macOS. A scalar-only signature reduces memory-safety surface but does not remove the need to review symbol export, panic containment, calling convention, library loading, and packaging.

## Explicitly out of scope for v2

- Minecraft World/Dimension/Chunk objects, game registries, or object references
- Scheduler task submission and closures
- Resource pointers, raw memory views, or shared mutable buffers
- Cap'n Proto serialization
- cross-process IPC
- ABI stability guarantees beyond the initial experimental version

## Required validation before calling it connected

1. Build the native library for each supported OS/architecture.
2. Load it from a JVM integration test using the selected Java baseline.
3. Verify ABI version mismatch is rejected before runtime creation.
4. Create two independent runtimes and verify handle isolation.
5. Cancel and destroy one runtime while the other remains usable.
6. Exercise concurrent cancel/destroy calls and invalid handles.
7. Verify no panic crosses the ABI and all errors map deterministically.
8. Run Rust format, tests, Clippy, Kotlin tests, and native integration tests.

The Rust ABI v2 and Java 25 FFM downcalls now include runtime, world, dimension, and chunk lifecycle operations. Linux CI exercises the lifecycle path end-to-end. Cross-platform packaging, race-stress tests, Minecraft hooks, and game integration remain outstanding.
