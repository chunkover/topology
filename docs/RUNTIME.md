# Runtime and scheduling

## Purpose

The native runtime is the performance core of Topology. It provides bounded task execution, dependency-aware scheduling, work distribution, and selected native kernels. It does not make arbitrary Minecraft callbacks safe to run concurrently.

## Proposed components

- **Executor:** owns worker lifecycle, task admission, shutdown, and backpressure.
- **Task graph:** represents tasks and their read/write dependencies.
- **Work distribution:** balances independent tasks; work stealing is a candidate strategy.
- **Priority and budgets:** distinguish latency-sensitive client work from throughput-oriented background work.
- **Ownership manager:** tracks exclusive or shared access to data partitions.
- **Batch interface:** minimizes JVM/native boundary crossings.
- **Diagnostics:** queue depth, task duration, wait time, worker utilization, and failures.

## JVM workload contract registry

The loader exposes a declarative `WorkloadRegistry` API. A `WorkloadDescriptor` declares a stable identifier, required chunk revision components, determinism class, and execution mode. The registry accepts either a descriptor or a typed `WorkloadDefinition<C, S, R>`. Definition registration retains the exact definition and its generic contract for discovery through `findDefinition` / `definitionsSnapshot`; the returned `WorkloadRegistration` handle removes both the descriptor and definition idempotently. Registration remains metadata-only: it does not invoke providers or computers, access Minecraft objects, or submit native tasks. Duplicate IDs and non-deterministic descriptors are rejected, and registry shutdown is terminal.

The Fabric module exposes `TopologyWorkloadEvents.register(callback)`. A callback is invoked on the Minecraft server thread for each initialized Topology server runtime and receives that server's registry, allowing MODs to register definitions without a compile-time dependency on Topology internals beyond the public API. Callback failures are isolated and logged so one MOD cannot prevent other registrations. `/topology workloads` lists the descriptors currently registered for that server. Removing an event callback prevents future server registrations; it does not remove definitions already registered into a running server registry, which is closed with that server runtime.

Executable work is a separate, explicit opt-in. MODs may register a `TopologyWorkloadExecutionEvents.register(factory)` factory. Once per server runtime, after metadata callbacks have run, Topology invokes each factory on the server owner thread and collects its `WorkloadExecutionBinding`s. Every binding must exactly match a descriptor registered in that server's `WorkloadRegistry`. Each factory batch is accepted atomically: duplicate IDs, missing/mismatched metadata, or factory exceptions reject that factory's batch without discarding other factories' valid batches. The registration handle removes the factory for future server runtimes; an already-created server session retains its existing bindings until shutdown.

The collected MOD bindings form one finite dependency graph per server. The session is pumped from `END_SERVER_TICK` using the server's adaptive cooperative tick budget, so independent bindings can be admitted in parallel while completion publication and dependent admission remain on the owner thread. A binding executes at most once in that session; this API is not a recurring tick callback and does not imply that vanilla Minecraft tick logic is parallelized.

The server runtime now owns a bounded FIFO `WorkloadExecutionQueue` backed by the same per-server coordinator. It limits pending batches (32 by default) and pumps only the head batch on each tick, so adding more queued batches cannot multiply the server's cooperative tick budget. Initial factory-produced bindings are submitted as one batch. MODs may also call `TopologyWorkloadExecutionEvents.submit(server, bindings)` from their own server-thread gameplay/event handlers to enqueue additional finite batches repeatedly. Submission is owner-thread-only and returns `ACCEPTED`, `EMPTY`, `SATURATED`, `CLOSED`, or `INVALID` (descriptor metadata is unregistered/mismatched, IDs are duplicated, or the batch dependency graph is invalid); each accepted batch still uses the existing dependency graph, capture/compute separation, revision validation, and owner-thread publication. This creates a recurring event-driven integration seam, but does not autonomously discover arbitrary vanilla work or make arbitrary MOD callbacks safe. The built-in `/topology analyze-chunk` diagnostic is also routed through a one-binding execution session; pending command sessions are bounded, and all sessions share one cooperative per-tick budget rather than receiving a full budget apiece. Chunk snapshot capture is deferred until tick admission, so queuing the command itself does not perform the full chunk scan. These APIs establish a safe integration seam for audited workloads, not an automatic game-wide optimizer.

### Automatic chunk-summary workload

The Fabric adapter now treats chunk load as a built-in workload trigger. It places chunk coordinates (never live chunk objects) into a bounded per-server FIFO, admits at most one automatic summary per END_SERVER_TICK, and runs the existing detached Rust column-summary kernel. A 512-entry access-ordered cache stores results only with the chunk load generation and observed `LevelChunk#setBlockState` mutation epoch that were current after successful owner-thread validation. The mutation hook invalidates the cached entry and coalesces a refresh request. Owner-thread notifications enter the scheduler queue directly; off-thread notifications enter a separate coalescing mailbox capped at 256 chunk keys, drained at no more than 64 invalidations per server tick. If a computation is already in flight, the refresh waits behind it and is retried after the in-flight key becomes available. Chunk unload and dimension unload invalidate queued/cache state. The queue is capped at 256 keys, cache at 512 entries, and the existing shared coordinator/tick budget remains the admission authority. Exact block-state recapture and generation validation remain mandatory because the mutation hook is only an early hint and may be bypassed by other mutation paths. `/topology status` exposes queue/cache counts. The cache remains an internal runtime facility: it is not exposed as an authoritative public data source because the observed mutation hook can be bypassed by direct section/palette writes or other MOD paths. Consumers that need correctness must capture and validate their own complete source revision. This is automatic detached derived-data computation, not automatic parallel execution of vanilla gameplay logic or a claim of improved TPS.

Eligibility is evaluated against trusted `ChunkRevisionCoverage` values. With the current Fabric provider, only `BLOCK_STATES` is covered; descriptors requiring block entities, fluids, lighting, entities, or other unsupported domains remain explicitly ineligible. The only accepted execution mode is detached read-only computation. A reserved mutation mode exists solely to make the current rejection boundary explicit and is not executable.

The loader also defines typed `WorkloadDefinition<C, S, R>`, `WorkloadSnapshotProvider<C, S>`, `WorkloadCapture<S>`, and `WorkloadComputer<S, R>` contracts. A definition binds a context type, owned snapshot type, and result type without unchecked result casts. Its eligibility check compares the capture's trusted revision coverage with the descriptor's requirements.

The snapshot provider is specified to run on the Minecraft owner thread and return detached, immutable data; the computer is specified to operate only on that detached value. These are documented contracts, not yet mechanically enforced. Generic Kotlin types cannot prove deep immutability or prevent a closure from capturing live game objects. Construction and capture are not automatically invoked by the registry, and the computer is not yet submitted to the native scheduler.

A bounded `WorkloadExecutionCoordinator` now provides an initial JVM execution path. Submission is restricted to the designated owner thread; capture runs synchronously there, detached computation runs on a fixed-size worker pool with a bounded queue, and results enter a separately bounded completion queue. The owner thread explicitly drains completions; each result is revalidated before its typed publication callback runs. In addition to immediate Boolean validation, `submitWithDeferredValidation` supports multi-pass owner-thread checks: a validator can return `DEFERRED`, keeping its admission permit and requeueing the result for a later drain pass. Deferred callbacks are promoted only at the start of the next drain, so they cannot spin repeatedly within one tick. Pending completion diagnostics include deferred entries. Saturation, ineligible captures, stale results, task failure, and cancellation are represented explicitly. Queued work is skipped when dequeued; running computations are not interrupted by the task handle, and cancellation discards their result after compute returns.

The Fabric adapter now owns one coordinator per initialized server runtime. `ServerTickEvents.END_SERVER_TICK` drains completed results on the Minecraft server thread, and server shutdown closes the coordinator before the native runtime. The opt-in `/topology analyze-chunk` command remains a typed workload with exact block-state revalidation. The opt-in `/topology analyze-region` command selects a deterministic bounded sample of already-tracked loaded chunks in the player's 8×8 region, captures at most one chunk per tick under the shared adaptive budget, and submits detached arrays through ABI v5 from the bounded background executor. Native code verifies every requested chunk is registered as loaded, links cancellation to every contributing chunk lifecycle, and runs the deterministic region summary kernel. Owner-thread result validation uses deferred completion passes to check one contributor's identity and load generation per pass. After all contributors pass, `OwnerThreadCommitProtocol` performs one final exact all-chunk block-state comparison before publication. This final callback is bounded by the region cell cap but is non-preemptible and may exceed the cooperative tick budget at the maximum size; the command is manual and never scheduled automatically. No Minecraft object is read by native workers or passed through FFM. This is a one-shot read-only diagnostic workload, not automatic background world optimization or arbitrary gameplay parallelization. MOD-provided definitions remain opt-in and are not automatically executed.

## Implemented initial executor

The current Rust crate exposes a deterministic task graph and a bounded Rayon worker pool.

- `TaskGraph::execution_levels` groups tasks into deterministic waves. Every prerequisite of a task is in an earlier wave, and conflicting declared resource accesses are separated into different waves.
- `TaskAccess` declares per-resource read or write access using opaque `ResourceId` values. Read/read is compatible; any access involving a write conflicts. If one task declares both read and write for a resource, write takes precedence.
- Conflict handling is deterministic and conservative: ready tasks are considered in ascending task-ID order, and a conflicting task is deferred to a later wave.
- `Scheduler::execute_graph` accepts one `FnOnce` closure per graph task, validates the closure set before starting, executes each wave in parallel, and waits for that wave before advancing.
- `Scheduler::execute_batch` remains available for independent homogeneous-result batches and returns `Result` so it can reject submissions after shutdown.
- `DeterministicExecutor` executes the same validated graph waves serially in task-ID order. It provides a reproducible reference path for tests and debugging; it is not intended as the production throughput path.
- `Resource<T>` stores protected data behind an `RwLock` and exposes reads/writes only when a task supplies the matching `TaskContext` capability. Context-aware graph tasks receive permissions derived from their declarations; each context owns an immutable snapshot of its task's access declaration. The context is deliberately !Send, so it cannot be moved into detached cross-thread work after the scheduler considers the task complete.
- The context-aware API is opt-in. The original closure-only graph API remains available for generic tasks and does not enforce resource capabilities. The resource API protects access made through `Resource`; it cannot police unrelated aliases, interior-mutability handles embedded in T, or external state. Prefer moving owned data into Resource and avoid alternate mutable aliases.
- `TaskGraph::scheduling_dependencies` derives a stable acyclic dependency plan by adding serialization edges for conflicting access declarations without reversing original prerequisite order.
- `Scheduler::execute_graph_dynamic` submits ready closure-only tasks to the scheduler's persistent, bounded Rayon pool. `Scheduler::execute_graph_dynamic_with_context` provides the same ready-queue behavior for `ContextTask` closures and constructs each `TaskContext` from that task's graph-owned access declaration inside a task submitted to the persistent Rayon pool. Its cancellable variant, `execute_graph_dynamic_with_context_cancellable`, exposes the shared cooperative cancellation signal through `TaskContext::is_cancelled()`. The coordinator waits outside the pool, so even a one-worker scheduler can make progress. It dispatches newly-ready dependents as soon as their prerequisites complete, without waiting for unrelated tasks. Both APIs validate the complete task set before dispatch, serialize conflicting declared accesses, and return observed completion order (which is not deterministic across runs).
- The caller thread coordinates completion events while Rayon workers execute tasks; no per-invocation OS worker pool is created. Dynamic execution admits at most twice the configured worker count at a time, bounding scheduler-owned in-flight work even when the graph contains a very large ready frontier. Capability contexts own an Arc-backed access snapshot and are !Send to prevent escaping to detached threads. On task panic, no new tasks are submitted and already-running tasks are drained before returning `SchedulerError::TaskPanicked`.
- Dynamic execution contains task panics and returns `SchedulerError::TaskPanicked`; already-running tasks are allowed to finish, while tasks not yet dispatched are not run. Dynamic dispatch applies a fixed admission window of `2 * worker_count` queued-or-running tasks. The window is refilled as completion events arrive; configurable limits remain unimplemented.
- `CancellationToken` is a clonable cooperative signal. Linked tokens observe multiple independent sources without coupling ownership. `Scheduler::cancel()` requests scheduler-wide cancellation; both cancellable dynamic graph APIs combine it with the caller-provided token, stop dispatching after cancellation is observed, drain already-submitted work, and return `SchedulerError::Cancelled`. Context-aware level-synchronous tasks also receive a token that observes scheduler-wide cancellation, but that API does not itself abort or change its success result. Tasks must poll `is_cancelled()` and return promptly; arbitrary closures cannot be forcibly interrupted. Batch and closure-only level-synchronous execution remain non-cancellable.
- `execute_graph` and `execute_graph_with_context` remain level-synchronous APIs. Both closure-only and capability-checked dynamic APIs use the ready queue.
- Scheduler lifecycle is explicit: `shutdown()` atomically closes admission, requests scheduler-wide cooperative cancellation, and waits for every accepted execution call to finish; repeated calls are safe. Calls begun after shutdown return `SchedulerError::Shutdown` (including batch execution). Cancellation is cooperative and does not forcibly interrupt task closures; non-cancellable work must still return naturally. Calling shutdown from one of the scheduler's own tasks would wait on itself and is unsupported.

This is a generic executor primitive, not a Minecraft integration. Access sets are declarations, not memory protection: the runtime cannot yet enforce that closures only touch declared resources, and it cannot infer hidden reads, writes, aliases, or mod side effects. Empty access sets therefore mean the caller asserts independence from all resources tracked by this graph. Incorrect declarations can still cause data races or semantic bugs.

## Region partition and registry

- Each `DimensionContext` has an immutable `RegionLayout`. The default bootstrap layout is 8 × 8 chunks; callers can select another positive width/depth with `WorldContext::create_dimension_with_region_layout`. This is a runtime partitioning default, not a claim that 8 × 8 is the optimal Minecraft scheduling granularity.
- Region coordinates use Euclidean division (`div_euclid`) of signed chunk coordinates by the configured width/depth. This avoids the truncation-toward-zero error around negative chunk coordinates.
- A region is created lazily when its first chunk is registered. All loaded chunks mapping to the same region coordinates share one `Arc<RegionContext>`. Its owner identifier is unique and stable for that RegionContext's lifetime.
- `DimensionContext::get_region_for_chunk` returns the active region containing a chunk coordinate, and `region_count` reports active region contexts. The registry removes and closes a region when its last registered chunk unloads; a later reload receives a new RegionContext and owner identifier.
- `RegionContext::acquire_chunk` and `release_chunk` issue and revoke chunk ownership leases under the region's stable owner identifier. They reject chunks from another dimension or outside the region's partition. Region closure is serialized against new lease acquisition, and chunk unload revokes any active lease. This is the first ownership bridge, not a complete scheduler: it does not yet execute region tasks, coordinate cross-region interactions, migrate entities, or hook into Minecraft's chunk lifecycle.
- `RegionTaskGraph` labels each task with a live `RegionContext`, and `Scheduler::execute_region_graph_dynamic` executes it through the existing bounded dynamic scheduler. `add_chunk_task` derives a resource declaration from a chunk's opaque resource ID; tasks on disjoint chunks can run concurrently, while conflicting accesses are ordered by the existing dependency planner. Multi-resource tasks can supply an explicit `TaskAccess` set. All closure IDs and region liveness are validated before dispatch. `RegionTaskContext` exposes region identity, task capabilities, cancellation, and epoch-validated commit.
- `RegionTaskGraph::add_cross_region_dependency(task, dependency)` explicitly declares a prerequisite between tasks assigned to distinct regions. The dependency task completes before the dependent task is eligible; this is an ordering edge only, not data transfer, ownership transfer, or a claim that boundary interactions are safe. Unknown task IDs and same-region pairs are rejected. The same underlying DAG validation catches cycles before execution.
- Each active RegionContext owns a bounded FIFO mailbox for immutable byte payloads. RegionContext::send_message_to appends to another region in the same dimension and returns a destination-local sequence number; concurrent senders are ordered by successful mailbox-lock acquisition, not by a global deterministic clock. RegionContext::try_receive_message removes the oldest accepted message. The mailbox has a fixed limit of 256 pending messages, a 1 MiB maximum per payload, and an 8 MiB aggregate queued-payload budget. Oversized payloads return RegionMessageError::MessageTooLarge; exceeding the aggregate byte budget returns RegionMessageError::ByteCapacityExceeded; exceeding the message-count limit returns RegionMessageError::Full. The queued-byte counter is reclaimed when a message is received and reset when the mailbox closes. These limits bound payload bytes retained by the queue, not memory retained by sender-owned Arc clones or metadata/allocator overhead. Send remains non-blocking. A dedicated dispatcher/control thread may call RegionContext::wait_receive_message; the mailbox Condvar wakes it when a message is enqueued and wakes all waiters when the region closes. This blocking receive must not run on a Rayon worker because it occupies the calling thread. It is a wake-up primitive for an external dispatcher, not automatic creation or submission of a RegionTask. There is no configurable mailbox policy or serialization format yet.
- Region shutdown closes its mailbox and discards messages that have not been received. Sends from a closed source, sends to a closed destination, same-region sends, and cross-dimension sends are rejected. Successful enqueue means accepted by the destination queue, not processed by a task. Message payloads are opaque bytes; Cap'n Proto schemas and typed Minecraft boundary events are not implemented.
- Region tasks still require complete caller-supplied access declarations. Region labels do not automatically acquire chunk leases, infer cross-region dependencies, migrate entities, or hook into Minecraft's chunk lifecycle. If a region closes after dispatch, task code must poll `RegionTaskContext::is_cancelled()` and avoid publishing stale work; chunk unload revokes ownership leases independently.

## Lifecycle epochs and validated commits

- `EpochDomain` represents one lifecycle boundary, such as a world instance or dimension. Work captures an `EpochToken` with `snapshot()` before it starts.
- Advancing the domain with `advance()` invalidates all previously captured tokens. A token from another domain is not interchangeable, even when numeric generations match.
- Workers may compute against immutable snapshots, but mutations that publish results must pass through `EpochDomain::commit_if_current` or the equivalent `EpochToken::commit_if_current`. Both check generation while holding the domain lock across the short commit closure. Validation and publication are therefore linearizable against generation advancement.
- `Scheduler::execute_graph_dynamic_with_context_epoch` and its cancellable counterpart capture one token before dispatch and attach that same generation to every `TaskContext`, including tasks released later. Contexts expose `epoch_generation()`, `epoch_token()`, and `commit_if_current()`. A context without epoch-aware execution has no token and its `commit_if_current` returns `Ok(None)` without running the closure.
- Epoch-aware execution does not automatically cancel tasks when a domain advances. It lets compute finish while making stale publication fail. Pair it with cooperative cancellation when early termination is desirable. The caller remains responsible for advancing the domain at lifecycle boundaries.
- Commit closures must remain short and must not call `advance()` on the same domain. A panic inside a commit closure poisons the epoch lock; subsequent operations return `EpochError::Poisoned`.
- Epochs complement cancellation: cancellation asks work to stop; epochs prevent stale work from publishing even if it did not stop in time. World unload, dimension replacement, and server restart integrations must advance the relevant domain before releasing or replacing state.
- This primitive does not yet bind tokens to Minecraft objects, automatically cancel task graphs, or protect mutations that bypass `commit_if_current`. Integration code must route externally visible world mutations through validated commits.

## World and dimension lifecycle scopes

- `WorldContext` represents one loaded world instance. Create a new context for each load, even when reopening the same save. It owns a world epoch, a world cancellation source, and a registry of active dimension contexts.
- `WorldContext::create_dimension` creates a named `DimensionContext`. Empty and duplicate identifiers are rejected. A dimension cancellation token observes both its own local cancellation and cancellation of its parent world.
- `WorldContext::unload_dimension` removes and closes one dimension. Its local cancellation is signalled and its epoch advances; sibling dimensions remain active.
- `WorldContext::unload` closes admission for new dimensions, signals world cancellation, advances the world epoch, and closes every registered dimension. It is idempotent. Call it before releasing or replacing world-owned state.
- A dimension can be closed independently with `DimensionContext::close`. Existing handles remain closed; they are not silently reactivated if a dimension with the same identifier is later created.
- To submit work for a dimension, pass its cancellation token and epoch domain to `Scheduler::execute_graph_dynamic_with_context_epoch_cancellable`. For world-scoped work, use the world context's corresponding accessors. The scheduler also links its own shutdown/cancellation source.
- These types are lifecycle primitives only. They do not observe Minecraft unload events, hold Minecraft world objects, serialize access to game state, or automatically submit/cancel work. The future JVM adapter must call unload methods at the correct game lifecycle boundary and route task publication through the supplied epoch-aware `TaskContext`.

Example dimension-scoped submission:

```rust
let epoch = dimension.epoch_domain();
let cancellation = dimension.cancellation_token();
scheduler.execute_graph_dynamic_with_context_epoch_cancellable(
    &graph,
    tasks,
    cancellation,
    &epoch,
)?;
```

## Chunk lifecycle and access declarations

- `ChunkId` identifies a chunk by dimension identifier and signed chunk coordinates. Coordinates are not restricted to non-negative values.
- `DimensionContext::get_or_create_chunk(x, z)` is the canonical creation and lookup path. A dimension-scoped registry guarantees that concurrent lookups for the same signed coordinates return the same `Arc<ChunkContext>` while that chunk remains loaded. Direct chunk construction and unload are crate-private so external callers cannot bypass registry identity.
- `DimensionContext::get_chunk(x, z)` looks up an existing context without creating one; `unload_chunk(x, z)` unregisters and closes it before another context can be created at those coordinates. `chunk_count()` reports the current registry size.
- A chunk cancellation token observes both local chunk unload and parent-dimension/world cancellation. Registry-managed unload signals local cancellation and advances the chunk epoch; repeated or missing unloads are handled safely.
- Use `chunk.access_resource_id()` with `TaskAccess::read` or `TaskAccess::write` to declare scheduling conflicts for tasks that operate on that chunk. Distinct chunk contexts receive distinct resource IDs, so independent chunks can remain eligible for parallel execution.
- `ChunkLease` provides an explicit exclusive owner claim for a chunk. `acquire_ownership(owner)` succeeds only when unowned; `transfer_ownership(old_lease, new_owner)` increments a generation and invalidates the previous lease; `release_ownership` revokes a lease. Leases are non-cloneable and opaque apart from their owner/generation diagnostics.
- `with_ownership(lease, closure)` checks the current lease and runs a short publication-sensitive closure while holding the ownership mutex. This linearizes publication against ownership transfer: a transfer waits for an in-flight closure, and stale leases cannot begin a new closure. The closure must not re-enter ownership methods on the same chunk. Parent cancellation and chunk unload reject new ownership operations.
- This ownership primitive governs only operations routed through these methods. It does not automatically move Minecraft chunk objects between threads, protect raw aliases, establish region scheduling, or prove cross-chunk operations safe. Callers must treat owner IDs as scheduler/region identities and use the same lease-checked publication boundary for every state mutation that requires exclusive ownership.
- The dimension registry prevents duplicate runtime contexts for one loaded coordinate pair, but this is not automatic ownership enforcement for Minecraft objects. It does not intercept Minecraft chunk access or prove that cross-chunk operations are safe. Callers must declare every relevant cross-chunk/global resource as well.
- Chunk-scoped publication should use the chunk epoch. Work that also depends on the dimension lifetime should additionally use the dimension epoch (or dimension cancellation token); a chunk epoch alone does not represent every parent lifecycle boundary.

Example:

```rust
let chunk = dimension.get_or_create_chunk(chunk_x, chunk_z)?;
let chunk_resource = chunk.access_resource_id();
let mut access = TaskAccess::new();
access.write(chunk_resource);
// Add this access declaration to the task before scheduling it.
```

These primitives are not connected to Minecraft's chunk load/unload callbacks yet.

## Rayon

Rayon is a strong candidate for data-parallel Rust workloads and scoped parallel iterators. It should not be treated as the complete game scheduler. Minecraft tasks have ordering, ownership, latency, and lifecycle constraints that need a higher-level model. The runtime may use Rayon internally for kernels whose input/output boundaries are explicit.

## Scheduling model

A task should declare:
- the data it reads;
- the data it writes;
- the partition or resource it owns;
- prerequisites and ordering constraints;
- whether it is latency-sensitive;
- cancellation and failure behavior.

The scheduler may run tasks concurrently only when their declared access sets do not conflict and required dependencies have completed. The level-synchronous APIs conservatively separate conflicts into waves; the dynamic API encodes the same conflict ordering as additional DAG edges and releases work as soon as possible. The context-aware API adds capability checks and per-resource read/write locks for Resource values, but this is not a universal ownership system for arbitrary Minecraft objects. Unknown or legacy operations stay on the established serialized execution path.

## Scheduler metrics

The native `Scheduler` exposes `metrics()`, returning a point-in-time
`SchedulerMetricsSnapshot`. The initial snapshot contains bounded aggregate
counters:

- tasks started, completed, and panicked;
- currently active tasks and peak observed concurrency;
- cumulative and maximum task execution time in nanoseconds.

Metrics are maintained with atomic counters and do not retain task IDs, closures,
world data, or per-task records. The active gauge is released during unwinding,
so a caught task panic is counted without leaving the gauge elevated. A snapshot
is approximate while tasks are running because its fields are read independently.

The current counters cover tasks executed through the `Scheduler` batch,
graph, context-aware, and dynamic graph APIs. The single-threaded
`DeterministicExecutor` is a reference/testing utility and is not included.
These aggregates are a first observability primitive, not a tracing system:
queue wait time, per-task identity, dependency traces, cancellation counts,
backend decisions, export, retention controls, and instrumentation-overhead
benchmarks remain future work. Metrics do not make arbitrary task access safe.

## Bounded scheduler event trace

The scheduler retains a bounded FIFO event history (currently 4096 records)
for dynamic graph execution. Read it with `Scheduler::trace_snapshot()`.
Each record contains a monotonic sequence number, task index, event kind, and
timestamp relative to scheduler creation. The initial event kinds are
`PrerequisiteBlocked`, `PrerequisiteSatisfied`, `Ready`, `Dispatched`,
`Started`, `Completed`, and `Panicked`. Prerequisite events identify the
blocked task in `task_index` and the prerequisite in `related_task_index`.
They are emitted for the effective scheduling graph, which includes both
explicit graph edges and edges inserted to serialize conflicting declared
resource accesses; the current event schema does not yet distinguish those
edge origins. A `Started` event includes queue wait time measured from dispatch
to worker start; this includes time waiting in the executor queue and should
not be misrepresented as pure OS thread scheduling latency.

When capacity is reached, the oldest records are evicted. The trace stores no
task closure, world state, mod data, or arbitrary payload. Snapshot order is
sequence order. Trace collection is currently always enabled for dynamic graph
execution across the dynamic graph APIs, including cancellable and
context-aware variants; the fixed bound limits retained memory, but
instrumentation overhead has not yet been benchmarked. Worker indices are now attached to execution-phase events; the trace does not
capture idle spans, cancellation transitions, dependency-edge origin (explicit
versus access-conflict), or non-dynamic executor task events.

## Per-worker execution timeline

`Scheduler::worker_metrics()` returns one `WorkerMetricsSnapshot` per
configured Rayon worker. Each snapshot reports task starts, successful
completions, panics, current/peak active tasks, cumulative task execution time,
and maximum task execution time. The aggregate `Scheduler::metrics()` remains
available for whole-pool totals.

Dynamic trace events for `Started`, `Completed`, and `Panicked` include
`worker_index`, allowing task intervals to be grouped by Rayon worker.
`Started` events retain their dispatch-to-start queue-wait measurement.
Worker indices are Rayon pool-local indices, not stable operating-system thread
identities and must not be persisted as cross-run identities.

Each worker snapshot also reports `measurement_window_ns` and
`busy_basis_points`. The latter is an estimated lifetime occupancy ratio:
cumulative measured task execution time divided by elapsed time since the
Scheduler was constructed, expressed in basis points (10,000 = 100%) and
clamped to 100%. This denominator includes periods when the scheduler was idle;
it is not an instantaneous utilization gauge and should not be compared across
different measurement windows without accounting for that difference.

This is still not a complete worker idle/busy timeline. Rayon does not expose a
stable idle-transition callback through this API, so idle spans, OS CPU time,
and worker migration analysis are not reported. The metrics are cumulative
snapshots and are read independently; a snapshot during concurrent execution
is approximate.

## Region scheduling

Spatial regions are a useful first ownership strategy, inspired by regionized server designs. They are not a universal solution: entities can cross boundaries, redstone and fluids can span boundaries, and mods may access global state. Boundary interactions need explicit handoff, ordering, or serialized handling. Region size and scheduling policy must be measured rather than hard-coded as universally optimal.

The first read-only Fabric region workload now exercises the 8×8 chunk partition. It aggregates detached block-state snapshots only for currently loaded chunks, uses incremental capture and incremental per-contributor validation, and rejects the whole result if any source changes or unloads. It is a diagnostic summary kernel, not yet a general region task dispatcher and not a claim that cross-region interactions are safe.

## Tick semantics

Minecraft's tick behavior is observable. Parallel execution must preserve required happens-before relationships and avoid exposing partially updated state. The project will document any intentional semantic differences. Deterministic ordering is preferred when it does not erase the benefit of parallelism.

## Client scheduling

The Fabric client adapter now owns a separate `ClientWorkloadRuntime`, registry, bounded queue, and native runtime handle. It pumps accepted work from `ClientTickEvents.END_CLIENT_TICK`; client-local declarations are filtered by `WorkloadExecutionDomain.CLIENT_LOCAL`, and server-authoritative definitions are rejected by the client registry. In integrated single-player, the logical client and logical server still use separate runtime handles and lifecycle namespaces even though they share one process-scoped FFM library binding.

MODs can register client-local definitions with `TopologyClientWorkloadEvents.register(callback)` and submit explicit finite batches through `TopologyClientWorkloadExecutionEvents.submit(bindings)`. Submission is client-owner-thread-only and uses the same bounded capture/compute/revalidate/publish contract as the server side. Registration alone does not execute a workload.

The first built-in client workload is opt-in chunk-column analysis through `TopologyClientChunkWorkloads.summarizeChunk(level, chunk, publish, onFailure)`. It captures block-state IDs on the client owner thread, submits the detached primitive snapshot to ABI v5's native scheduler-backed chunk kernel from the workload worker, and performs exact block-state recapture plus load-generation validation on the client owner thread before publication. Chunk load/unload and world/dimension transitions are mirrored into the client native lifecycle, so native cancellation and epoch checks reject stale work. Only block-state identity is covered; this API does not validate block entities, entities, lighting, biomes, or other client data and must not be used as proof that those domains are unchanged. Native initialization failure leaves the generic JVM client executor available for other safe MOD workloads, but the built-in native chunk-summary API returns `CLOSED` when no native client runtime is available.

This is an explicit read-only integration seam, not automatic client gameplay acceleration. No vanilla client rendering, input, networking, or tick callbacks are automatically parallelized. Client work has frame deadlines and responsiveness constraints; MODs must submit only detached, bounded work and must avoid saturating background admission in ways that delay input, rendering submission, or networking.

## Resource management

Worker count should be configurable and bounded. Defaults should account for the JVM, integrated server, rendering, operating-system work, and available processors rather than blindly creating one worker per reported logical CPU. Shutdown, world unload, dimension change, and server stop must cancel or drain tasks safely.


## Bounded mailbox draining

A region dispatcher may use `RegionContext::drain_messages(maximum)` to take a
bounded FIFO batch without blocking a scheduler worker. The batch is removed
atomically under the mailbox mutex, and queued-byte accounting is released for
each returned message. A zero limit is an empty poll; a closed mailbox returns
`RegionMessageError::Closed`. Dispatchers should process the returned batch
outside the mailbox lock and yield between batches so one busy region cannot
monopolize a control loop. This API does not itself create scheduler tasks or
provide exactly-once handler execution.


## Message-to-task handoff

A dispatcher can drain a bounded batch with `RegionContext::drain_messages(maximum)`,
then convert each removed message into a scheduler-owned task with
`RegionTaskGraph::add_message_task(region, message, access, handler)`. The
helper validates that the message destination matches the task's region and
returns a task ID plus a `RegionTask` closure. Insert that closure into the
task map and submit the graph with `Scheduler::execute_region_graph_dynamic`.
The handler then runs on a bounded Rayon worker and receives both the message
and its normal `RegionTaskContext`; the mailbox polling thread does not execute
user handlers.

The dequeue and task submission are separate operations, not a durable
transaction. If graph construction or submission fails after draining, the
caller still owns the removed messages and must decide whether to retry,
persist, or deliberately discard them. This is not exactly-once delivery.
Handlers must be idempotent where retries are possible, and access declarations
must cover every resource the handler touches. The helper does not infer
Minecraft boundary semantics, create cross-region prerequisites, or make
legacy mod callbacks safe for parallel execution.
