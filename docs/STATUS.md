# Implementation status

Updated: 2026-12-13

## Repository state

Topology has a working Rust scheduler foundation, experimental ABI v3, Java 25 FFM lifecycle bridge, and an initial Fabric 26.4 server-side lifecycle adapter. Native ABI release artifacts are built on Linux, Windows, and macOS in CI; Java FFM integration tests remain Linux-only. Fabric compilation and mod JAR assembly run in Linux CI. Live Minecraft launch and runtime event-order verification remain outstanding.

**SIMD Engine, GPU Compute Backend, and Adaptive Execution Planner are accepted roadmap targets, not implemented features.** A first pure-Rust chunk snapshot summary kernel now exists, but it is not yet connected to Fabric, the native ABI, or live Minecraft data.

The eight product principles are documented and accepted as design requirements. Existing scheduler metrics and bounded traces are implemented; no further observability expansion is currently prioritized.

## Implemented

- Kotlin/JVM Gradle subproject targeting Java 25, with a version-neutral lifecycle contract and Fabric 26.4 server-side event adapter. It forwards identifiers and chunk coordinates only.
- Rust Cargo workspace, bounded Rayon scheduler, deterministic dependency graph, dynamic ready queue, declared access sets, conflict-aware scheduling, task contexts, cancellation, epochs, ownership/lifecycle primitives, and region task/message primitives.
- Experimental Native ABI v3 and Java 25 FFM downcalls for runtime/world/dimension/chunk lifecycle plus synchronous bounded chunk snapshot summarization.
- **Initial immutable chunk compute input and Rayon column-summary kernel** in `native/topology-runtime/src/chunk_compute.rs`, plus ABI v3 bulk transfer and Java 25 FFM/Kotlin wrapper. The native call copies bounded block-state IDs into Rust-owned storage, computes deterministic Z/X column summaries, and returns fixed-layout records in one synchronous downcall. Synthetic Rust and JVM integration tests have been added but have not yet been executed in this work session.
- Linux Rust and JVM/native lifecycle validation; cross-platform native ABI compile/artifact jobs for Linux, Windows, and macOS; Fabric compile and JAR assembly in Linux CI.
- Product principles document and ADR-0007 defining performance, compatibility, safety, determinism, observability, adaptability, developer experience, and reliability as accepted design requirements.

## Not implemented yet

- Live Minecraft 26.4 dedicated/integrated-server launch and event-order verification.
- Fabric/JVM extraction of immutable block-state snapshots from live Minecraft chunks and epoch/ownership-validated JVM-thread commit. The ABI now accepts synthetic/copied JVM arrays, but Fabric does not yet call it.
- Actual chunk/entity/world task execution against Minecraft state.
- SIMD Engine and optimized SIMD kernels; current kernel uses Rayon parallelism and ordinary scalar operations.
- GPU compute API/backend, GPU kernels, device selection, and GPU fallback.
- Adaptive Execution Planner and measured CPU/SIMD/GPU crossover policies.
- Data-oriented reusable chunk batch storage and measured SoA/AoS decisions.
- Benchmark harness and reproducible Vanilla/Topology end-to-end performance results. Existing performance documentation defines methodology only.
- Per-kernel determinism classification and cross-backend reproducibility/equivalence suites.
- Compatibility conformance suites and broad loading/API/behavior compatibility for existing mod ecosystems.
- Stable public mod API, example mods, and developer-facing profiling/debugging tools.
- Complete failure-path validation, documented supported fault boundaries, and cross-platform JVM FFM runtime validation.
- Client hooks, general mod compatibility, ASM transformation, and metadata/dependency lifecycle.

## Accepted product direction

ADR-0006 formalizes SIMD as a first-class optimization target, GPU compute as a long-term optional capability, and an explainable Adaptive Execution Planner. ADR-0007 adopts the eight product principles as design requirements. They are not implemented-feature claims. See docs/PRODUCT-PRINCIPLES.md, docs/ROADMAP.md, docs/ARCHITECTURE.md, docs/TECHNOLOGY.md, and docs/PERFORMANCE.md.

## Current native/JVM boundary

The experimental ABI v3 exposes scalar runtime/world/dimension/chunk lifecycle operations and one bounded synchronous chunk-summary bulk operation. Java 25 FFM invokes both. The bulk operation receives caller-owned memory only for the duration of the call, copies input into Rust-owned storage, and returns column summaries. No Minecraft object or callback crosses the ABI. The Fabric adapter still reports lifecycle only; it does not yet extract live chunk data or execute Minecraft computation on native workers.
