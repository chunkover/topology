# Implementation status

Updated: 2026-12-13

## Repository state

Topology has a working Rust scheduler foundation, experimental ABI v2, Java 25 FFM lifecycle bridge, and an initial Fabric 26.4 server-side lifecycle adapter. Native ABI release artifacts are built on Linux, Windows, and macOS in CI; Java FFM integration tests remain Linux-only. Fabric compilation and mod JAR assembly run in Linux CI. Live Minecraft launch and runtime event-order verification remain outstanding.

**SIMD Engine, GPU Compute Backend, and Adaptive Execution Planner are accepted roadmap targets, not implemented features.** No SIMD kernel, GPU backend, Minecraft snapshot/commit adapter, or adaptive backend dispatch is currently implemented.

## Implemented

- Kotlin/JVM Gradle subproject targeting Java 25, with a version-neutral lifecycle contract and Fabric 26.4 server-side event adapter. It forwards identifiers and chunk coordinates only.
- Rust Cargo workspace, bounded Rayon scheduler, deterministic dependency graph, dynamic ready queue, declared access sets, conflict-aware scheduling, task contexts, cancellation, epochs, ownership/lifecycle primitives, and region task/message primitives.
- Experimental scalar Native ABI v2 and Java 25 FFM downcalls for runtime/world/dimension/chunk lifecycle.
- Linux Rust and JVM/native lifecycle validation; cross-platform native ABI compile/artifact jobs for Linux, Windows, and macOS; Fabric compile and JAR assembly in Linux CI.

## Not implemented yet

- Live Minecraft 26.4 dedicated/integrated-server launch and event-order verification.
- Minecraft game-data snapshot and validated commit adapters; actual chunk/entity/world task execution.
- SIMD Engine and optimized SIMD kernels; current Rust runtime has no project SIMD kernel implementation.
- GPU compute API/backend, GPU kernels, device selection, and GPU fallback.
- Adaptive Execution Planner and measured CPU/SIMD/GPU crossover policies.
- Data-oriented chunk batch storage, reusable compute buffers, and measured SoA/AoS decisions.
- Benchmark harness and reproducible Vanilla/Topology end-to-end performance results. Existing performance documentation defines metrics and methodology only.
- Windows/macOS Java FFM runtime validation and automatic native library packaging.
- Client hooks, general mod compatibility, ASM transformation, and metadata/dependency lifecycle.

## Accepted performance direction

ADR-0006 formalizes SIMD as a first-class optimization target, GPU compute as a long-term optional capability, and an explainable Adaptive Execution Planner. Implementation is deliberately gated on real Minecraft snapshots, scalar reference kernels, benchmark evidence, ownership/epoch-validated commit, and CPU fallback. See docs/ROADMAP.md, docs/ARCHITECTURE.md, docs/TECHNOLOGY.md, and docs/PERFORMANCE.md.

## Current native/JVM boundary

The experimental ABI v2 exposes scalar runtime, world, dimension, and chunk lifecycle operations through opaque handles. Java 25 FFM invokes those operations. No Minecraft object, string identifier, pointer, game-state payload, or callback crosses the ABI. The Fabric adapter currently reports lifecycle only; it does not execute Minecraft computation on native workers.
