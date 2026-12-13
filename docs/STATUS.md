# Implementation status

Updated: 2026-12-13

## Repository state

Topology is in its initial bootstrap stage. The architecture and scope documents are committed, and the first multi-language workspace skeleton is present.

## Implemented

- Kotlin/JVM Gradle subproject with a minimal loader identity entry point.
- Rust Cargo workspace and a native runtime library crate.
- Bounded Rayon worker pool for batches of independent caller-owned tasks, with configurable worker count and input-order result collection.
- Dependency-aware graph execution in deterministic waves; all closures are validated before execution, and each wave completes before the next begins.
- Single-threaded deterministic reference executor using the same dependency and access-conflict waves as the Rayon scheduler.
- Declared per-task resource access sets with read/read compatibility and write/read or write/write conflict separation.
- Opt-in context-aware graph execution with borrowed task capabilities and synchronized Resource<T> storage; undeclared reads/writes are rejected by Resource accessors.
- CI verification: Rust formatting, all Rust workspace tests, Clippy with warnings denied, and Kotlin Gradle tests passed in GitHub Actions run `49055795727`.
- Deterministic task dependency graph:
  - stable graph-local task identifiers;
  - prerequisite edge insertion;
  - deterministic topological ordering;
  - unknown-task validation;
  - cycle detection;
  - unit tests for these behaviors.
- Project-level safety policy forbidding unsafe Rust in the workspace.

## Not implemented yet

- Minecraft-version-specific loader integration.
- Mod metadata discovery, dependency resolution, and lifecycle.
- ASM transformations.
- JNI or Java FFM bridge.
- Minecraft-aware dependency scheduling and actual world-task execution.
- World, entity, chunk, rendering, or physics hooks.
- Universal enforcement for arbitrary external aliases or legacy closure-only tasks.
- Cap'n Proto schemas or IPC.
- SIMD kernels.
- Fabric, Quilt, NeoForge, or Forge compatibility.

## Important build caveat

The initial JVM scaffold currently uses a provisional Java 21 toolchain. This is a bootstrap choice, not a finalized Minecraft support commitment. The supported Minecraft and Java matrix must be decided before game integration.

GitHub Actions CI is green for the current runtime implementation: Rust formatting, Rust tests, Clippy, and Kotlin Gradle tests all passed in run `49055795727`.
