# Implementation status

Updated: 2026-12-13

## Repository state

Topology has a working Rust scheduler foundation, experimental Native ABI v4, Java 25 FFM bridge, and an initial Fabric 26.4 server-side adapter. The opt-in `/topology analyze-chunk` command captures real block-state IDs on the Minecraft server thread, submits the detached snapshot from a bounded JVM executor, and runs the compute task through the runtime's persistent Rust Scheduler/Rayon pool. Chunk unload cancels and invalidates native chunk work. Before publishing a successful result, the server thread verifies both the load generation and exact equality of the current block-state snapshot with the submitted snapshot; changes during computation therefore cause the result to be discarded.

CI run [49085868459](https://github.com/chunkover/topology/actions/runs/49085868459) passed all five jobs on commit `cb4124e80856338e02f43d3d1c803ceb6a4fb70c`: Rust format/tests/Clippy, Linux/macOS/Windows native ABI builds, Java 25 FFM integration tests, Fabric Kotlin compilation, and JAR assembly. This verifies the block-entity lifecycle epoch tracker and Fabric event registration compile and pass the repository CI suite. A live Minecraft 26.4 server launch and in-game command execution have not yet been performed.

CI run [49086529009](https://github.com/chunkover/topology/actions/runs/49086529009) passed all five jobs on commit `05e885e53e22aa8b8cdfb41bf77aaefa0a0eb9be`. This verifies the adapter-defined membership revision values, Fabric live/pending membership snapshot adapter, loader tests, and Fabric compilation. The subsequent `main` commits only updated documentation. A live Minecraft 26.4 server launch and in-game command execution have not yet been performed.

**Important boundary:** the current workload is an asynchronous, read-only chunk summary. It does not mutate Minecraft state or run automatically during normal ticks. The completion notification is marshalled back to the server thread through a reusable owner-thread commit gate. The gate reads the chunk generation on the owner thread before and after recapturing the exact block-state snapshot, and invokes the publication action only if both generation reads and the snapshot match. This brackets snapshot validation against lifecycle-generation changes; the owner-thread adapter must still ensure the snapshot reader and publication action are synchronous and non-reentrant. A general owner-thread world-state mutation API and complete mutation-revision coverage are not implemented; the current gate protects read-only result publication.

**SIMD Engine, GPU Compute Backend, and Adaptive Execution Planner are accepted roadmap targets, not implemented features.** The current chunk kernel uses scalar operations with Rayon parallelism; no performance gain is claimed.

The eight product principles are documented and accepted as design requirements. Existing scheduler metrics and bounded traces are implemented; no further observability expansion is currently prioritized.

## Implemented

- Deterministic JVM publication-race tests now cover a compute result completing after chunk unload and after unload/reload at the same coordinates. Both cases prove that the old generation is rejected before a replacement snapshot is recaptured or any result is published. These tests exercise the JVM owner-thread gate; they do not substitute for a live Minecraft runtime race test.

- Kotlin/JVM Gradle subproject targeting Java 25, with a version-neutral lifecycle contract and Fabric 26.4 server-side event adapter.
- Rust Cargo workspace, bounded persistent Rayon scheduler, deterministic dependency graph, dynamic ready queue, declared access sets, conflict-aware scheduling, task contexts, cancellation, epochs, ownership/lifecycle primitives, and region task/message primitives.
- Experimental Native ABI v4 with runtime/world/dimension/chunk lifecycle, synchronous test summary operation, and scheduler-backed chunk-summary operation.
- Immutable Rust-owned chunk snapshots and deterministic Rayon column-summary kernel. The ABI copies bounded block-state IDs into Rust-owned storage and returns fixed-layout per-column summaries.
- Scheduler-backed native operation retrieves the loaded chunk context, submits a task to the runtime's persistent Scheduler, captures the chunk epoch, observes chunk cancellation, and publishes the result only while that epoch remains current.
- Java 25 FFM/Kotlin wrapper for ABI v4, including scheduler-backed summary calls. The downcall itself is synchronous and is invoked only from a bounded background executor by the Fabric adapter.
- Fabric command `/topology analyze-chunk`: copies the current player's loaded 16×16 chunk across the world's full build height on the server thread, then submits only primitive data for native compute. It immediately acknowledges queueing and posts the result on the server thread when finished.
- Bounded JVM submission executor (up to four bridge threads, queue capacity 16). Queue saturation is rejected rather than allowing unbounded pending work.
- Chunk load-generation tracking stores only currently loaded chunk keys and uses a monotonic sequence so unload/reload invalidates prior results without retaining an unbounded history.
- Fabric 26.4 block-entity load/unload lifecycle events advance a per-chunk membership epoch independently of native runtime availability. A `BlockEntity.setChanged()` Mixin advances the same epoch for explicit server-side dirty marks in tracked chunks. A GameTest asserts that invoking the real method advances the observed epoch through the registered Mixin. Both are invalidation hints only; direct field writes and MOD paths that omit `setChanged()` remain undetected. `FabricBlockEntityMembershipAdapter` captures the union of live and pending block-entity positions without promoting pending entries. Both live entities (via `saveWithFullMetadata` on the server thread) and pending entries are represented by owned `CompoundTag` copies and compared structurally. A new GameTest changes a chest's inventory contents and verifies that the persisted-NBT revision becomes stale even when the supplied lifecycle epoch is held constant. This covers serialized/persisted Block Entity data only: transient in-memory state omitted by serialization, arbitrary MOD side effects, and completeness across all Block Entity implementations are not guaranteed. It is not accepted as full `BLOCK_ENTITIES` coverage and is not yet wired into the generic owner-thread commit gate.
- Native chunk epoch/cancellation invalidation on unload, plus JVM generation and exact block-state snapshot validation before successful result publication. Native work never receives Minecraft objects and never mutates live world state.
- Native ABI release builds on Linux, Windows, and macOS; Rust format/tests/Clippy; Linux Java 25 FFM tests; Fabric Kotlin compilation and JAR assembly. CI also inspects the produced Fabric JAR to ensure the Mixin config, dirty-mark Mixin class, and `fabric.mod.json` registration are packaged together. This is a packaging check only; it does not prove runtime Mixin application or successful injection.
- Product principles document and ADR-0007 defining performance, compatibility, safety, determinism, observability, adaptability, developer experience, and reliability as accepted design requirements.

## Not implemented yet

- Live Minecraft 26.4 dedicated/integrated-server launch and in-game command/event-order verification.
- General world-state mutation API and complete revision coverage for block entities, entities, biomes, lighting, scheduled ticks, fluids, and mod-owned state. The [chunk revision coverage contract](interop/CHUNK-REVISION-COVERAGE.md) records the current per-component capture/revalidation matrix and the evidence required before any component is promoted. A workload-scoped coverage declaration now lists these state domains and rejects requirements not represented by the current block-state-only snapshot. The reusable owner-thread gate validates block-state snapshots and protects read-only result publication. It now also accepts an optional synchronous workload-specific revision guard inside the same owner-thread validation window. This is an integration point for additional immutable tokens (including the Block Entity NBT token), not a declaration of BLOCK_ENTITIES coverage: callers must still request only domains represented by the base revision coverage, and must supply the extra guard explicitly.
- General mutation revision hooks for every vanilla/MOD chunk mutation, including block-entity internal data, biomes, lighting, and other non-block-state data. Block-entity insertion/removal notifications and explicit `setChanged()` dirty marks are tracked as conservative invalidation hints, but `BLOCK_ENTITIES` remains unsupported because arbitrary internal data mutations are not comprehensively captured or revalidated. The current read-only command instead performs an exact full block-state snapshot comparison on the server thread before publishing its result.
- Actual chunk generation, lighting, fluid, entity, block-entity, redstone, or other vanilla game workload execution.
- Integration of multiple Minecraft task types into region DAGs and cross-region dependencies.
- SIMD Engine and optimized SIMD kernels; current chunk kernel uses scalar operations and Rayon parallelism.
- GPU compute API/backend, GPU kernels, device selection, and GPU fallback.
- Adaptive Execution Planner and measured CPU/SIMD/GPU crossover policies.
- Data-oriented reusable chunk batch storage and measured SoA/AoS decisions.
- Benchmark harness and reproducible Vanilla/Topology end-to-end performance results. No speedup is claimed.
- Per-kernel determinism classification and cross-backend reproducibility/equivalence suites.
- Compatibility conformance suites and broad loading/API/behavior compatibility for existing mod ecosystems.
- Stable public mod API, example mods, and developer-facing profiling/debugging tools.
- Complete failure-path validation, documented supported fault boundaries, and cross-platform JVM FFM runtime validation.
- Client hooks, general mod compatibility, ASM transformation, and metadata/dependency lifecycle.

## Accepted product direction

ADR-0006 formalizes SIMD as a first-class optimization target, GPU compute as a long-term optional capability, and an explainable Adaptive Execution Planner. ADR-0007 adopts the eight product principles as design requirements. They are not implemented-feature claims. See docs/PRODUCT-PRINCIPLES.md, docs/ROADMAP.md, docs/ARCHITECTURE.md, docs/TECHNOLOGY.md, and docs/PERFORMANCE.md.

## Current native/JVM boundary

ABI v4 exposes lifecycle operations, a synchronous synthetic-data summary function, and an epoch-aware scheduler-backed summary function. The Fabric adapter captures live block-state IDs on the Minecraft server thread. A bounded JVM executor invokes the synchronous FFM downcall off-thread; the native ABI copies input into Rust-owned storage, obtains the active chunk context, and executes the summary task on the runtime's persistent Scheduler/Rayon pool. The native task observes chunk cancellation and only publishes its local result if its captured epoch remains current. The JVM posts completion to the server thread, then the owner-thread commit gate checks the chunk's load generation, recaptures the full block-state snapshot for exact comparison, and invokes the read-only publication action only when the revision is current. No Minecraft object or callback crosses the ABI, and native workers never mutate live world state.


## Fabric GameTest foundation

An isolated `topology-gametest` source set is configured through Fabric Loom. Its server GameTests (1) place a vanilla stone block, obtain the actual `LevelChunk`, call the production `FabricChunkSnapshotAdapter`, and check the full-height snapshot length and stone state ID at its Y/Z/X-major offset; (2) place a vanilla chest, capture membership through the production `FabricBlockEntityMembershipAdapter`, then remove the chest and verify that the prior revision no longer matches; and (3) change a live chest's inventory contents and verify that its serialized-NBT snapshot no longer matches. CI compiles the GameTest Java source and processes its separate mod metadata. The workflow does not launch the GameTest server: Minecraft EULA acceptance is intentionally not automated, so these tests have not yet executed in a live server. Mixin application and explicit `setChanged()` epoch integration now have a dedicated GameTest: it obtains the tracked epoch for a real chest chunk, calls the real `BlockEntity#setChanged()` method, and asserts that the epoch advances. The lifecycle tracker is now maintained independently of native-runtime initialization, so these invalidation events remain active even when the optional native library is not configured. The GameTest is compiled in CI but still requires an explicitly EULA-enabled local server run to execute.
