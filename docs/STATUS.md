# Implementation status

Updated: 2026-12-13

## Repository state

Topology is in its initial bootstrap stage. The architecture and scope documents are committed, and the first multi-language workspace skeleton is present.

## Implemented

- Kotlin/JVM Gradle subproject with a minimal loader identity entry point.
- Rust Cargo workspace and a native runtime library crate.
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
- Native worker pool, Rayon integration, or actual parallel task execution.
- World, entity, chunk, rendering, or physics hooks.
- Cap'n Proto schemas or IPC.
- SIMD kernels.
- Fabric, Quilt, NeoForge, or Forge compatibility.

## Important build caveat

The initial JVM scaffold currently uses a provisional Java 21 toolchain. This is a bootstrap choice, not a finalized Minecraft support commitment. The supported Minecraft and Java matrix must be decided before game integration.

No build or test execution has been reported from a local checkout in this implementation session. CI/build verification remains an explicit next task; the presence of tests in source is not evidence that they have passed.
