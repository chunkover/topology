# Implementation status

Updated: 2026-12-13

## Repository state

Topology is in its initial bootstrap stage. The architecture and scope documents are committed, and the first multi-language workspace skeleton is present.

## Implemented

- Kotlin/JVM Gradle subproject targeting Java 25, with a minimal loader identity entry point and a version-neutral `RuntimeBridge`/`RuntimeLifecycle` contract. The coordinator validates world → dimension → chunk load/unload ordering, forwards identifier-only lifecycle events, and drains children before parents on close. Minecraft hooks remain unconnected.
- Rust Cargo workspace and a native runtime library crate.
- Bounded Rayon worker pool for batches of independent caller-owned tasks, with configurable worker count and input-order result collection.
- Dependency-aware graph execution in deterministic waves; all closures are validated before execution, and each wave completes before the next begins.
- Dynamic ready-queue execution for closure-only and capability-checked `ContextTask` tasks: dependency and resource-conflict predecessors are tracked in an effective DAG, and newly-ready work is dispatched without a global wave barrier.
- Dynamic graph tasks execute on the scheduler's persistent bounded Rayon pool; no per-invocation worker threads are created. Admission is capped at twice the configured worker count, so large ready frontiers do not flood Rayon’s submission queue. Panic handling stops further dispatch and drains already-running tasks.
- Cooperative cancellation for closure-only and context-aware dynamic execution: clonable `CancellationToken`, task-side polling (direct token or `TaskContext::is_cancelled()`), stop-new-dispatch behavior, draining of submitted tasks, and distinct `SchedulerError::Cancelled` outcome.
- Chunk ownership leases: exclusive acquisition, generation-based transfer/revocation, stale-lease rejection, and a mutex-linearized publication closure. These APIs serialize lease-sensitive publication against ownership transfer but do not intercept Minecraft objects or raw aliases.
- World, dimension, chunk, and region lifecycle primitives: `WorldContext` owns world lifecycle state; each `DimensionContext` has an immutable configurable `RegionLayout` (default 8 × 8 chunks), a canonical chunk registry, and a region registry. Signed chunk coordinates map using Euclidean division. Chunks in one partition share one `Arc<RegionContext>`; regions are created with their first registered chunk and closed/removed when their last chunk unloads. Region owner identifiers are unique and stable for each region-context lifetime; regions can acquire/release chunk ownership leases and reject chunks outside their partition. Region-labelled dynamic task graphs now execute on the existing bounded Scheduler, derive per-chunk access declarations, validate region liveness before dispatch, and expose region/task context to closures. These are Rust runtime primitives, not connected to Minecraft lifecycle hooks or game-world task adapters yet.
- Region task graphs support explicit cross-region prerequisite edges with validation for unknown tasks and same-region misuse; ordering is enforced by the existing dynamic scheduler, without implying automatic cross-region data transfer or boundary safety. Drained mailbox messages can now be converted into `RegionTask` closures with `RegionTaskGraph::add_message_task`; it validates the destination region and runs the handler through the existing bounded Scheduler with a normal `RegionTaskContext`.
- Region-to-region message passing: each active RegionContext owns a bounded FIFO mailbox for immutable byte payloads, with destination-local sequence numbers, same-dimension validation, a 256-message limit, 1 MiB per-message limit, 8 MiB queued-payload budget, and mailbox closure/queue discard on region unload. The queued-byte budget is reclaimed on receive. A Condvar-backed blocking receive wakes a dedicated external dispatcher on arrival and on region closure; it must not run on Rayon workers and does not itself submit RegionTasks. Typed event schemas, automatic scheduler task creation, retries, and Minecraft boundary adapters are not implemented.
- Lifecycle epoch primitive and scheduler integration: `EpochDomain` and `EpochToken` provide generation snapshots, invalidation on advance, domain-identity checks, and lock-linearized publication. Epoch-aware dynamic scheduler APIs capture one generation per graph and attach it to every `TaskContext`; tasks can inspect the generation and use `commit_if_current` to reject stale publication. Tests cover token validity, cross-domain rejection, and stale publication after an epoch advances. Minecraft world/dimension hooks are not connected yet.
- Scheduler-wide cooperative cancellation: `Scheduler::cancel()` signals active cancellable dynamic graphs, and both closure-only and context-aware dynamic APIs combine scheduler cancellation with caller-owned tokens. Cancellation stops new dispatch and drains already-submitted work.
- Scheduler lifecycle management: idempotent `shutdown()` closes admission, requests scheduler-wide cooperative cancellation, waits for accepted execution calls to drain, and rejects later submissions with `SchedulerError::Shutdown`. This does not forcibly interrupt non-cooperative or non-cancellable work.
- Dynamic executor validation covers early dependent release while unrelated work remains active, completion accounting, and contained task panics. Context-aware dynamic tests cover dependency ordering, rejection of undeclared access, the single-worker execution path, cancellation visibility, stop-new-dispatch behavior, and draining of submitted tasks.
- Single-threaded deterministic reference executor using the same dependency and access-conflict waves as the Rayon scheduler.
- Declared per-task resource access sets with read/read compatibility and write/read or write/write conflict separation.
- Opt-in context-aware graph execution with owned, non-Send task capability contexts and synchronized Resource<T> storage; undeclared reads/writes are rejected by Resource accessors in both level-synchronous and dynamic execution.
- GitHub Actions CI passed for the bounded region message mailbox and dispatcher wake-up baseline (run #231: Rust format, all 75 unit tests, Clippy, and Kotlin/Gradle validation). Subsequent message-to-task handoff and JVM bridge work must be validated against their own latest CI runs; run #231 is historical validation only. It covered the then-current region layout/registry, chunk lease integration, region-labelled task execution, explicit cross-region prerequisite ordering, FIFO mailbox lifecycle, payload/queued-byte limits, and Condvar wake-up on message arrival or region closure.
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
- Minecraft world/dimension/chunk load and unload event hooks, entity/rendering/physics hooks. The JVM lifecycle coordinator is tested independently but is not wired to Minecraft classes.
- Configurable admission limits and scheduler metrics. Dynamic graph cancellation is cooperative; running tasks must poll and return. Dynamic admission currently has a fixed `2 * worker_count` window.
- Universal enforcement for arbitrary external aliases or legacy closure-only tasks.
- Cap'n Proto schemas or IPC.
- SIMD kernels.
- Fabric, Quilt, NeoForge, or Forge compatibility.

## JVM baseline

The initial JVM baseline is Java 25, and CI uses Gradle 9.8.1 with Kotlin Gradle Plugin 2.5.0. This aligns the loader with the Minecraft 26.x generation. The exact Minecraft patch, mappings, and version-specific loader adapter remain to be selected before game integration.

A regression was identified in the context-aware dynamic executor: it blocked inside `ThreadPool::scope` while waiting for a worker event. With one configured worker, the coordinator occupied the only worker and deadlocked. The implementation now submits owned capability snapshots to the persistent pool and waits from the caller thread.

- Added bounded FIFO mailbox batch draining for region dispatch loops; batches are removed atomically, byte budgets are reclaimed on dequeue, and closed mailboxes reject drains. `RegionTaskGraph::add_message_task` now bridges a drained message to a scheduler task, validates its destination region, and keeps handler execution on the bounded worker pool. Dequeue and task submission are not transactional or exactly-once: the caller owns retry/discard policy if submission fails.

## Native runtime host and JVM bridge

- Rust `RuntimeHost` manages multiple Scheduler instances using opaque
  process-local integer handles. It supports create, cancel, destroy/shutdown,
  unknown-handle rejection, and a process-wide host accessor. The separate
  `topology-abi` crate exposes its scalar control operations through C ABI.
- Kotlin now defines an injectable `NativeRuntimeApi` contract and
  `NativeRuntimeBridge`. It validates an expected ABI version before runtime
  creation, forwards world/dimension/chunk lifecycle events, and cancels then
  destroys its handle on close. Unit tests use a fake API; no native library is
  loaded and no JVM-to-Rust call is connected yet.
- The Java 25 FFM control binding is implemented separately in
  `NativeFfmRuntimeControl`. It does not implement the lifecycle-capable
  `NativeRuntimeApi`, because Rust ABI v2 has no world/dimension/chunk event
  functions. The Minecraft version-specific adapter and exact patch/mappings
  are still not finalized.


## Experimental native ABI v2

- Added the isolated Rust crate `topology-abi` (`cdylib` + `rlib`) with scalar C symbols for ABI version, runtime creation, cancellation, and destruction. Create returns a packed `u64` (high byte status, low 56 bits handle); other operations return stable integer status codes.
- The ABI crate is separate from `topology-runtime`, which retains the workspace `unsafe_code = forbid` lint. The ABI has no pointer parameters or raw-memory operations. Exported entry points contain unwinding panics with `catch_unwind`; do not build this library with `panic=abort` if panic-to-status containment is required.
- Added Rust tests for version, create/cancel/destroy, invalid worker count, invalid handles, and duplicate destruction. CI now builds the release `topology-abi` cdylib after Rust format/tests/Clippy.
- Java 25 FFM downcalls are implemented for runtime control and World/Dimension/Chunk lifecycle through `NativeFfmBindings` and `NativeFfmRuntimeControl`. Linux CI builds the Rust cdylib and runs JVM integration tests for version lookup, independent runtimes, world/dimension/chunk lifecycle forwarding, cancellation, and destruction.
- The FFM control binding owns a shared Arena and tracks runtime handles; closing it cancels/destroys owned runtimes before closing the Arena. Native access is explicitly enabled for tests with `--enable-native-access=ALL-UNNAMED`.
- Still not connected: the Java FFM implementation now forwards world/dimension/chunk lifecycle operations through ABI v2. Kotlin retains Minecraft string identifiers and maps them to opaque native handles; the ABI never receives Minecraft objects. Minecraft hooks, native library packaging for non-Linux targets, and full end-to-end game integration are not implemented. The ABI remains experimental and may change before stable release.
