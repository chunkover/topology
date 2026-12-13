# Native runtime ABI contract (draft)

**Status:** Experimental v1 scalar control ABI implemented in Rust and connected through Java 25 FFM; lifecycle-event operations and stable ABI guarantees are not implemented.  
**Scope:** The first in-process JVM-to-Rust control boundary only.  
**Date:** 2026-12-13

## Goals

The first binding must prove that a JVM can load the native library, check compatibility, create an independent Rust Scheduler runtime, request cooperative cancellation, and destroy that runtime. It is not the Minecraft world API and must not move game objects or serialize per-task work.

## Experimental v1 surface

The initial ABI should remain scalar-only and avoid borrowed strings, buffers, callbacks, and pointers:

| Operation | Input | Output |
|---|---|---|
| ABI version | none | u32 |
| Create runtime | worker count u32 | opaque runtime handle |
| Cancel runtime | handle u64 | status i32 |
| Destroy runtime | handle u64 | status i32 |

The handle is process-local, opaque, non-zero on success, and valid only for the lifetime of the loaded native library instance. It must not be persisted, sent over IPC, or interpreted by callers. Rust's current RuntimeHandle is a u64 wrapper and remains the source of truth.

Create returns a packed u64: the high byte is the status code and the low 56 bits are the handle. Status zero means success; a zero handle is never valid. This limits handles to 56 bits. This encoding is experimental v1 and may change before a stable release.

## Exported symbols

The Rust crate `topology-abi` exports these symbols:

- `topology_abi_version() -> u32`
- `topology_runtime_create(worker_count: u32) -> u64`
- `topology_runtime_cancel(handle: u64) -> i32`
- `topology_runtime_destroy(handle: u64) -> i32`

The ABI crate is isolated from `topology-runtime`, which retains the workspace-level `unsafe_code = forbid` policy. The exported signatures use fixed-width scalar values only. Every entry point contains Rust panics with `catch_unwind`; this assumes the library is built with unwinding enabled rather than `panic=abort`.

The JVM side uses Java 25's finalized FFM API. `NativeFfmBindings` resolves the four symbols through a shared `Arena` and creates typed downcall MethodHandles. `NativeFfmRuntimeControl` decodes the packed create result, maps non-zero status values to `NativeRuntimeStatusException`, tracks handles created through that binding instance, and cancels/destroys remaining handles before closing the Arena. The current classpath-based test launch explicitly enables native access with `--enable-native-access=ALL-UNNAMED`.

The lifecycle-capable `NativeRuntimeApi` remains a separate interface because the scalar ABI does not yet contain world/dimension/chunk event functions. Do not route lifecycle events to no-op implementations or claim that the current FFM control API is a complete Minecraft bridge.

## Status model

The first status set should be stable and intentionally small:

- 0: success
- 1: invalid argument (including zero worker count)
- 2: unknown or already-destroyed handle
- 3: internal runtime failure
- 4: ABI/version mismatch (reported by the loader's version check)

Detailed Rust errors remain internal diagnostics. Never expose Rust enum layout, String, Result, panic payloads, or compiler-specific types over the ABI.

## Ownership and concurrency

- The native library owns the process-local runtime registry.
- A handle identifies exactly one Scheduler instance.
- Calls may arrive concurrently from JVM threads.
- Destroy first closes admission/removes the handle from lookup, then invokes Scheduler shutdown. Existing accepted work is cooperatively cancelled and drained according to Scheduler's lifecycle contract.
- Calls that race with destroy may either complete before shutdown or receive the unknown-handle/shutdown status. They must not access freed memory.
- Destroy is not a force-stop mechanism. Tasks that ignore cancellation can delay destruction.
- The JVM bridge owns the handle and must destroy it exactly once. A failed destroy is surfaced to the caller; it must not silently pretend cleanup succeeded.

## Panic and exception containment

No Rust panic may unwind across an extern C boundary. Every exported operation must contain panics at the boundary and map them to the internal failure status. The boundary must also define what happens if a panic poisons the runtime registry.

On the JVM side, status values become typed exceptions or explicit results. Do not rely on native crashes or platform-specific error strings for control flow.

## Safety and implementation decision

The project selected a narrowly isolated `topology-abi` crate for exported C symbols. The core `topology-runtime` crate retains `unsafe_code = forbid`; the ABI crate uses fixed-width scalar signatures and does not accept pointers or expose native memory. This is an experimental boundary, not a blanket relaxation of the core runtime policy.

Java 25 is the initial JVM baseline. FFM is preferred over JNI for the control boundary. The current Linux CI integration proves library loading and scalar downcalls; symbol packaging and runtime loading still need platform-specific validation on Windows and macOS. A scalar-only signature reduces memory-safety surface but does not remove the need to review symbol export, panic containment, calling convention, library loading, and packaging.

## Explicitly out of scope for v1

- Minecraft World/Dimension/Chunk objects or identifiers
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

The Rust scalar ABI and Java 25 FFM control downcalls now exist and are exercised together in Linux CI. This is a working experimental control bridge, not yet a complete production Minecraft bridge: lifecycle events, cross-platform packaging, and game integration remain outstanding.
