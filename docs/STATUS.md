# Implementation status

Updated: 2026-12-13

## Repository state

Topology has a working Rust scheduler foundation, experimental ABI v2, Java 25 FFM lifecycle bridge, and an initial Fabric 26.4 server-side lifecycle adapter. Native ABI release artifacts are built on Linux, Windows, and macOS in CI; Java FFM integration tests remain Linux-only. Fabric compilation and mod JAR assembly run in Linux CI. Live Minecraft launch and runtime event-order verification remain outstanding.

**SIMD Engine, GPU Compute Backend, and Adaptive Execution Planner are accepted roadmap targets, not implemented features.** No SIMD kernel, GPU backend, Minecraft snapshot/commit adapter, or adaptive backend dispatch is currently implemented.

The eight product principles are documented and accepted as design requirements. Basic aggregate scheduler metrics, per-worker task execution aggregates and estimated lifetime worker utilization, and bounded dynamic execution traces (including prerequisite blocking/release, worker assignment, and dispatch-to-start wait) are implemented. Full observability, compatibility conformance, deterministic replay, developer tooling, and reliability validation remain incomplete.

## Implemented

- Kotlin/JVM Gradle subproject targeting Java 25, with a version-neutral lifecycle contract and Fabric 26.4 server-side event adapter. It forwards identifiers and chunk coordinates only.
- Rust Cargo workspace, bounded Rayon scheduler, deterministic dependency graph, dynamic ready queue, declared access sets, conflict-aware scheduling, task contexts, cancellation, epochs, ownership/lifecycle primitives, and region task/message primitives.
- Experimental scalar Native ABI v2 and Java 25 FFM downcalls for runtime/world/dimension/chunk lifecycle.
- Linux Rust and JVM/native lifecycle validation; cross-platform native ABI compile/artifact jobs for Linux, Windows, and macOS; Fabric compile and JAR assembly in Linux CI.
- Product principles document and ADR-0007 defining performance, compatibility, safety, determinism, observability, adaptability, developer experience, and reliability as accepted design requirements.

## Not implemented yet

- Live Minecraft 26.4 dedicated/integrated-server launch and event-order verification.
- Minecraft game-data snapshot and validated commit adapters; actual chunk/entity/world task execution.
- SIMD Engine and optimized SIMD kernels; current Rust runtime has no project SIMD kernel implementation.
- GPU compute API/backend, GPU kernels, device selection, and GPU fallback.
- Adaptive Execution Planner and measured CPU/SIMD/GPU crossover policies.
- Data-oriented chunk batch storage, reusable compute buffers, and measured SoA/AoS decisions.
- Benchmark harness and reproducible Vanilla/Topology end-to-end performance results. Existing performance documentation defines metrics and methodology only.
- Basic aggregate scheduler task metrics and a bounded 4096-event FIFO trace across dynamic graph APIs are implemented. The trace records prerequisite blocked/satisfied edges, ready/dispatched/started/completed/panicked phases, worker assignment, and dispatch-to-start queue wait. Per-worker snapshots report task counts, active/peak tasks, and execution durations. Full idle/busy timelines, cancellation/backend-decision telemetry, dependency-edge origin classification, deterministic replay, and diagnostic export are not implemented.
- Per-kernel determinism classification and cross-backend reproducibility/equivalence suites.
- Compatibility conformance suites and broad loading/API/behavior compatibility for existing mod ecosystems.
- Stable public mod API, example mods, and developer-facing profiling/debugging tools.
- Complete failure-path validation, documented supported fault boundaries, and cross-platform JVM FFM runtime validation.
- Client hooks, general mod compatibility, ASM transformation, and metadata/dependency lifecycle.

## Accepted product direction

ADR-0006 formalizes SIMD as a first-class optimization target, GPU compute as a long-term optional capability, and an explainable Adaptive Execution Planner. ADR-0007 adopts the eight product principles as design requirements. They are not implemented-feature claims. See docs/PRODUCT-PRINCIPLES.md, docs/ROADMAP.md, docs/ARCHITECTURE.md, docs/TECHNOLOGY.md, and docs/PERFORMANCE.md.

## Current native/JVM boundary

The experimental ABI v2 exposes scalar runtime, world, dimension, and chunk lifecycle operations through opaque handles. Java 25 FFM invokes those operations. No Minecraft object, string identifier, pointer, game-state payload, or callback crosses the ABI. The Fabric adapter currently reports lifecycle only; it does not execute Minecraft computation on native workers.
