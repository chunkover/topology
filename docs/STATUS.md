# Implementation status

Updated: 2026-12-13

## Repository state

Topology has a working Rust scheduler foundation, experimental ABI v2, Java 25 FFM lifecycle bridge, and an initial Fabric 26.4 server-side adapter. Rust and JVM/native lifecycle tests run in Linux CI; the Fabric module compiles and assembles its mod JAR in CI. A live Minecraft server launch and runtime event-order verification are not yet complete.

## Implemented

- Kotlin/JVM Gradle subproject targeting Java 25, with a minimal loader identity entry point and a version-neutral `RuntimeBridge`/`RuntimeLifecycle` contract. The coordinator validates world → dimension → chunk load/unload ordering, forwards identifier-only lifecycle events, and drains children before parents on close. A Fabric 26.4 server-side entrypoint now subscribes to ServerLevelEvents and ServerChunkEvents, forwarding identifiers and coordinates through the tested JVM/native lifecycle bridge. Client-only lifecycle hooks are not yet implemented; integrated-server event delivery is expected to use the same server callbacks but has not been launch-tested.
- Rust Cargo workspace and a native runtime library crate.
- Bounded Rayon worker pool for batches of independent caller-owned tasks, with configurable worker count and input-order result collection.
- Dependency-aware graph execution in deterministic waves; all closures are validated before execution, and each wave completes before the next begins.
- Dynamic ready-queue execution for closure-only and capability-checked `ContextTask` tasks: dependency and resource-conflict predecessors are tracked in an effective DAG, and newly-ready work is dispatched without a global wave barrier.
- Dynamic graph tasks execute on the scheduler's persistent bounded Rayon pool; no per-invocation worker threads are created. Admission is capped at twice the configured worker count, so large ready frontiers do not flood Rayon’s submission queue. Panic handling stops further dispatch and drains already-running tasks.
- Cooperative cancellation for closure-only and context-aware dynamic execution: clonable `CancellationToken`, task-side polling (direct token or `TaskContext::is_cancelled()`), stop-new-dispatch behavior, draining of submitted tasks, and distinct `SchedulerError::Cancelled` outcome.
- Chunk ownership leases: exclusive acquisition, generation-based transfer/revocation, stale-lease rejection, and a mutex-linearized publication closure. These APIs serialize lease-sensitive publication against ownership transfer but do not intercept Minecraft objects or raw aliases.
- World, dimension, chunk, and region lifecycle primitives: `WorldContext` owns world lifecycle state; each `DimensionContext` has an immutable configurable `RegionLayout` (default 8 × 8 chunks), a canonical chunk registry, and a region registry. Signed chunk coordinates map using Euclidean division. Chunks in one partition share one `Arc<RegionContext>`; regions are created with their first registered chunk and closed/removed when their last chunk unloads. Region owner identifiers are unique and stable for each region-context lifetime; regions can acquire/release chunk ownership leases and reject chunks outside their partition. Region-labelled dynamic task graphs now execute on the existing bounded Scheduler, derive per-chunk access declarations, validate region liveness before dispatch, and expose region/task context to closures. These are Rust runtime primitives. They are reachable through the scalar World/Dimension/Chunk lifecycle ABI, and the first Fabric server-side adapter forwards lifecycle notifications. Game-world task adapters and safe parallel mutation remain unimplemented.
- Region task graphs support explicit cross-region prerequisite edges with validation for unknown tasks and same-region misuse; ordering is enforced by the existing dynamic scheduler, without implying automatic cross-region data transfer or boundary safety. Drained mailbox messages can now be converted into `RegionTask` closures with `RegionTaskGraph::add_message_task`; it validates the destination region and runs the handler through the existing bounded Scheduler with a normal `RegionTaskContext`.
- Region-to-region message passing: each active RegionContext owns a bounded FIFO mailbox for immutable byte payloads, with destination-local sequence numbers, same-dimension validation, a 256-message limit, 1 MiB per-message limit, 8 MiB queued-payload budget, and mailbox closure/queue discard on region unload. The queued-byte budget is reclaimed on receive. A Condvar-backed blocking receive wakes a dedicated external dispatcher on arrival and on region closure; it must not run on Rayon workers and does not itself submit RegionTasks. Typed event schemas, automatic scheduler task creation, retries, and region-message dispatch into Minecraft adapters are not implemented.
- Lifecycle epoch primitive and scheduler integration: `EpochDomain` and `EpochToken` provide generation snapshots, invalidation on advance, domain-identity checks, and lock-linearized publication. Epoch-aware dynamic scheduler APIs capture one generation per graph and attach it to every `TaskContext`; tasks can inspect the generation and use `commit_if_current` to reject stale publication. Tests cover token validity, cross-domain rejection, and stale publication after an epoch advances. The Fabric server-level lifecycle callbacks are connected; epoch tokens are not yet integrated with Minecraft game-state adapters.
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

- Live Minecraft 26.4 dedicated/integrated-server launch and event-order verification.
- Mod metadata discovery, dependency resolution, and lifecycle.
- ASM transformations.
- Production native library packaging and cross-platform Java FFM validation.
- Minecraft-aware dependency scheduling and actual world-task execution.
- Client-only lifecycle hooks, integrated-server launch verification, and entity/rendering/physics hooks. The Fabric 26.4 server-side event adapter is present, but it only forwards lifecycle notifications and retains no Minecraft objects.
- Configurable admission limits and scheduler metrics. Dynamic graph cancellation is cooperative; running tasks must poll and return. Dynamic admission currently has a fixed `2 * worker_count` window.
- Universal enforcement for arbitrary external aliases or legacy closure-only tasks.
- Cap'n Proto schemas or IPC.
- SIMD kernels.
- General Fabric mod-loading/API compatibility, Quilt compatibility, NeoForge compatibility, and Forge compatibility. The Fabric module currently depends on Fabric Loader/API only to host Topology's own lifecycle adapter.

## JVM baseline

The JVM baseline is Java 25, and CI uses Gradle 9.8.1 with Kotlin Gradle Plugin 2.5.0. The first game integration target is Minecraft 26.4 with Fabric Loader 0.20.1, Fabric API 0.169.3+26.4, Fabric Loom 1.19.7, and the non-remapping Loom plugin. Minecraft 26.x uses unobfuscated Mojang names, so no separate mappings dependency is configured.

A regression was identified in the context-aware dynamic executor: it blocked inside `ThreadPool::scope` while waiting for a worker event. With one configured worker, the coordinator occupied the only worker and deadlocked. The implementation now submits owned capability snapshots to the persistent pool and waits from the caller thread.

- Added bounded FIFO mailbox batch draining for region dispatch loops; batches are removed atomically, byte budgets are reclaimed on dequeue, and closed mailboxes reject drains. `RegionTaskGraph::add_message_task` now bridges a drained message to a scheduler task, validates its destination region, and keeps handler execution on the bounded worker pool. Dequeue and task submission are not transactional or exactly-once: the caller owns retry/discard policy if submission fails.

## Native runtime host and JVM bridge

- Rust `RuntimeHost` manages independent Scheduler instances and per-runtime
  lifecycle registries. Opaque runtime handles own WorldContext instances;
  world handles own dimensions, and dimension handles resolve signed chunk
  coordinates through the existing DimensionContext/ChunkContext registries.
  Runtime teardown closes lifecycle admission, invalidates world scopes, and
  then drains/shuts down the Scheduler.
- Experimental ABI v2 exports scalar-only runtime, world, dimension, and chunk
  operations. World/dimension handles are scoped to a runtime; dimension
  destruction validates its parent world. World destruction cascades through
  child dimensions and chunks. No Minecraft object, string identifier, pointer,
  or callback crosses the ABI.
- `NativeFfmBindings` and `NativeFfmRuntimeControl` implement Java 25 FFM
  downcalls for all ABI v2 operations. Kotlin retains Minecraft string IDs and
  maps them to opaque native handles. Linux CI tests the full
  runtime → world → dimension → chunk lifecycle through the real Rust library.
- `NativeRuntimeBridge` and `RuntimeLifecycle` are connected to the Fabric 26.4 server-side adapter. It forwards server-level and chunk lifecycle events; it does not pass Minecraft objects to Rust or execute game-state work on native workers. Native library packaging for Windows/macOS and actual game-state adapters remain outstanding.


## Experimental native ABI v2

- Added the isolated Rust crate `topology-abi` (`cdylib` + `rlib`) with scalar C symbols for runtime, world, dimension, and chunk lifecycle operations. Create operations return a packed `u64` (high byte status, low 56 bits handle); other operations return integer status codes.
- The ABI crate is separate from `topology-runtime`, which retains the workspace `unsafe_code = forbid` lint. The ABI has no pointer parameters or raw-memory operations. Exported entry points contain unwinding panics with `catch_unwind`; do not build this library with `panic=abort` if panic-to-status containment is required.
- Added Rust tests for version, create/cancel/destroy, invalid worker count, invalid handles, and duplicate destruction. CI now builds the release `topology-abi` cdylib after Rust format/tests/Clippy.
- Java 25 FFM downcalls are implemented for runtime control and World/Dimension/Chunk lifecycle through `NativeFfmBindings` and `NativeFfmRuntimeControl`. Linux CI builds the Rust cdylib and runs JVM integration tests for version lookup, independent runtimes, world/dimension/chunk lifecycle forwarding, cancellation, and destruction.
- The FFM control binding owns a shared Arena and tracks runtime handles; closing it cancels/destroys owned runtimes before closing the Arena. Native access is explicitly enabled for tests with `--enable-native-access=ALL-UNNAMED`.
- Still not connected: live server launch verification, client-only hooks and integrated-server launch verification, native library packaging for non-Linux targets, and full game-state integration. The ABI remains experimental and may change before stable release.
