# Implementation status

Updated: 2026-12-13

## Repository state

Topology is in its initial bootstrap stage. The architecture and scope documents are committed, and the first multi-language workspace skeleton is present.

## Implemented

- Kotlin/JVM Gradle subproject with a minimal loader identity entry point.
- Rust Cargo workspace and a native runtime library crate.
- Bounded Rayon worker pool for batches of independent caller-owned tasks, with configurable worker count and input-order result collection.
- Dependency-aware graph execution in deterministic waves; all closures are validated before execution, and each wave completes before the next begins.
- Dynamic ready-queue execution for closure-only and capability-checked `ContextTask` tasks: dependency and resource-conflict predecessors are tracked in an effective DAG, and newly-ready work is dispatched without a global wave barrier.
- Dynamic graph tasks execute on the scheduler's persistent bounded Rayon pool; no per-invocation worker threads are created. Admission is capped at twice the configured worker count, so large ready frontiers do not flood Rayon’s submission queue. Panic handling stops further dispatch and drains already-running tasks.
- Cooperative cancellation for closure-only dynamic execution: clonable `CancellationToken`, task-side polling, stop-new-dispatch behavior, draining of submitted tasks, and distinct `SchedulerError::Cancelled` outcome. Tests cover pre-cancelled graphs and cancellation while two tasks are running.
- Dynamic executor validation covers early dependent release while unrelated work remains active, completion accounting, and contained task panics. Context-aware dynamic tests cover dependency ordering, rejection of undeclared access, and the single-worker execution path.
- Single-threaded deterministic reference executor using the same dependency and access-conflict waves as the Rayon scheduler.
- Declared per-task resource access sets with read/read compatibility and write/read or write/write conflict separation.
- Opt-in context-aware graph execution with owned, non-Send task capability contexts and synchronized Resource<T> storage; undeclared reads/writes are rejected by Resource accessors in both level-synchronous and dynamic execution.
- GitHub Actions CI passed for commit `fe9a19ec1e0430119bd0dd34e9dd0f97b5adbf61`: Rust format, tests, Clippy, and Kotlin/Gradle validation all completed successfully. Cooperative cancellation changes are awaiting CI.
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
- Cancellation support for context-aware, batch, and level-synchronous APIs; configurable admission limits; lifecycle-aware shutdown; and scheduler metrics. The current cancellation API is cooperative and only covers closure-only dynamic graph execution. Dynamic admission currently has a fixed `2 * worker_count` window.
- Universal enforcement for arbitrary external aliases or legacy closure-only tasks.
- Cap'n Proto schemas or IPC.
- SIMD kernels.
- Fabric, Quilt, NeoForge, or Forge compatibility.

## Important build caveat

The initial JVM scaffold currently uses a provisional Java 21 toolchain. This is a bootstrap choice, not a finalized Minecraft support commitment. The supported Minecraft and Java matrix must be decided before game integration.

A regression was identified in the context-aware dynamic executor: it blocked inside `ThreadPool::scope` while waiting for a worker event. With one configured worker, the coordinator occupied the only worker and deadlocked. The implementation now submits owned capability snapshots to the persistent pool and waits from the caller thread; CI is being rerun to validate the fix.
