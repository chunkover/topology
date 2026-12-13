# Roadmap

This roadmap is directional. Milestones are gated by evidence and may be reordered.

## Phase 0 — Specification and workspace bootstrap

- [x] Establish project mission, scope, and initial architecture.
- [x] Record technology choices and deferred decisions.
- [x] Define parallel-safety and compatibility principles.
- [x] Establish initial Kotlin/Java Gradle and Rust Cargo workspace skeletons.
- [x] Add CI workflows for Rust formatting/tests/Clippy and Kotlin tests.
- [x] Confirm CI passes for Rust formatting/tests/Clippy and Kotlin Gradle tests.

## Phase 1 — JVM loader foundation

- [x] Select Java 25 as the initial JVM baseline for the Minecraft 26.x generation.
- [x] Select Minecraft 26.4, Mojang's unobfuscated names, and Fabric Loader/Fabric API as the first version-specific integration target.
- [x] Add a Fabric 26.4 dedicated-server entrypoint for server-level and chunk lifecycle events; compile it in CI.
- Launch an unmodified dedicated server through the development environment and verify event ordering against real server lifecycle logs.
- Implement metadata discovery, dependency validation, lifecycle, and diagnostics.
- Add ASM transformation infrastructure with transformation tests.
- Launch an unmodified client and dedicated server through the development environment.

## Phase 2 — Native boundary

- [x] Implement a minimal Rust native library and process-local runtime host.
- [x] Define experimental scalar ABI ownership, error, and shutdown contracts.
- [x] Implement the scalar C ABI in an isolated crate while keeping unsafe Rust forbidden in the core runtime.
- [x] Implement Java 25 FFM downcalls for ABI version, runtime creation, cancellation, and destruction.
- [x] Add Linux JVM↔Rust integration tests to CI.
- [x] Add experimental ABI v2 world/dimension/chunk lifecycle operations with opaque handles and explicit parent validation.
- [x] Forward Kotlin world/dimension/chunk lifecycle events through Java 25 FFM and exercise the path in Linux CI.
- Benchmark bridge overhead and batched calls.
- Add a scalar native kernel and equivalence tests.

## Phase 3 — Scheduler foundation

- [x] Add an initial deterministic dependency-graph model with cycle detection and unit tests.
- [x] Implement an initial bounded Rayon worker pool for independent task batches.
- [x] Implement initial task-graph-aware execution in deterministic parallel waves.
- Implement bounded admission, cancellation, lifecycle, metrics, and backpressure.
- [x] Add declared resource access sets and deterministic conflict-aware execution waves.
- [x] Add a deterministic single-threaded reference executor for tests and debugging.
- [x] Add an opt-in capability-checked Resource<T> API for context-aware graph tasks.
- [x] Add dynamic ready-queue execution with dependency and resource-conflict predecessor tracking.
- [x] Add capability-checked dynamic execution using scoped task contexts.
- Extend ownership enforcement to Minecraft state adapters and eliminate unsafe alternate aliases.
- Evaluate Rayon for isolated data-parallel kernels.

## Phase 4 — First safe parallel workloads

- Profile Minecraft and choose a narrowly scoped workload.
- Implement immutable snapshot → parallel compute → validated commit.
- Add save/load and lifecycle tests.
- Publish before/after benchmarks and known limitations.

## Phase 5 — World and entity execution

- Specify region/partition ownership and cross-boundary interactions.
- Prototype region scheduling behind an opt-in flag.
- Validate entities, block entities, fluids, redstone, and mod callbacks separately.
- Expand only where correctness and measured benefit justify it.

## Phase 6 — Client and server maturation

- Add client frame-aware scheduling and dedicated-server tuning.
- Validate integrated-server resource arbitration.
- Add profiling and diagnostics usable by mod developers.

## Phase 7 — Mod ecosystem

- Stabilize first-party API and documentation.
- Build example mods and compatibility test suites.
- Add existing-loader adapters one at a time, with published compatibility levels.

## Phase 8 — Native optimization

- Profile native kernels.
- Add AVX2/AVX-512 and other SIMD paths with runtime dispatch and scalar fallback.
- Consider optional external orchestration only if a real deployment need appears.

## Release gates

No stable release until installation, upgrade, crash reporting, world-save integrity, supported version matrix, API stability policy, and compatibility limitations are documented and tested.
