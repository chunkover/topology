# Implementation status

Updated: 2026-12-13

## Repository state

Topology has a working Rust scheduler foundation, experimental ABI v3, Java 25 FFM bridge, and an initial Fabric 26.4 server-side adapter. Native ABI release artifacts are built on Linux, Windows, and macOS in CI; Java FFM integration tests and Fabric compilation/JAR assembly run in Linux CI. The CI run for commit `104a674` passed all five jobs. A live Minecraft launch and in-game command execution have not yet been performed.

**SIMD Engine, GPU Compute Backend, and Adaptive Execution Planner are accepted roadmap targets, not implemented features.** The first real Minecraft chunk snapshot path now exists, but it is synchronous, read-only, and manually invoked; it is not yet part of the normal tick or scheduler workload.

The eight product principles are documented and accepted as design requirements. Existing scheduler metrics and bounded traces are implemented; no further observability expansion is currently prioritized.

## Implemented

- Kotlin/JVM Gradle subproject targeting Java 25, with a version-neutral lifecycle contract and Fabric 26.4 server-side event adapter.
- Rust Cargo workspace, bounded Rayon scheduler, deterministic dependency graph, dynamic ready queue, declared access sets, conflict-aware scheduling, task contexts, cancellation, epochs, ownership/lifecycle primitives, and region task/message primitives.
- Experimental Native ABI v3 and Java 25 FFM downcalls for runtime/world/dimension/chunk lifecycle plus synchronous bounded chunk snapshot summarization.
- Immutable Rust-owned chunk snapshots and deterministic Rayon column-summary kernel. ABI v3 copies bounded block-state IDs into Rust-owned storage and returns fixed-layout per-column summaries in one synchronous call.
- Java 25 FFM/Kotlin wrapper for the bulk transfer. Synthetic Rust and JVM integration tests pass in CI.
- Fabric command `/topology analyze-chunk`: on the Minecraft server thread, it copies the current player's loaded 16×16 chunk across the world's full build height into primitive block-state IDs, calls the native CPU summary kernel, and reports the summary. This is opt-in and does not run automatically during chunk loading or normal ticks.
- Native ABI release builds on Linux, Windows, and macOS; Rust format/tests/Clippy; Linux Java 25 FFM tests; Fabric Kotlin compilation and JAR assembly.
- Product principles document and ADR-0007 defining performance, compatibility, safety, determinism, observability, adaptability, developer experience, and reliability as accepted design requirements.

## Not implemented yet

- Live Minecraft 26.4 dedicated/integrated-server launch and in-game command/event-order verification.
- Asynchronous execution of real chunk work through the Topology scheduler.
- Chunk generation/epoch tracking for compute jobs, stale-result rejection, and ownership-validated JVM-thread commit. The current summary command is synchronous and read-only, so it does not mutate Minecraft state.
- Actual chunk/entity/world task execution against Minecraft state.
- SIMD Engine and optimized SIMD kernels; current chunk kernel uses Rayon parallelism and ordinary scalar operations.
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

The experimental ABI v3 exposes scalar runtime/world/dimension/chunk lifecycle operations and one bounded synchronous chunk-summary bulk operation. Java 25 FFM invokes both. The bulk operation receives caller-owned memory only for the duration of the call, copies input into Rust-owned storage, and returns column summaries. The Fabric adapter extracts live block-state IDs on the server thread and invokes this operation only when `/topology analyze-chunk` is requested. No Minecraft object or callback crosses the ABI, and native workers never mutate live world state.
