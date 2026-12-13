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

## Implemented initial executor

The current Rust crate exposes a deterministic task graph and a bounded Rayon worker pool.

- `TaskGraph::execution_levels` groups tasks into deterministic waves. Every prerequisite of a task is in an earlier wave.
- `Scheduler::execute_graph` accepts one `FnOnce` closure per graph task, validates the closure set before starting, executes each wave in parallel, and waits for that wave before advancing.
- `Scheduler::execute_batch` remains available for independent homogeneous-result batches.
- The graph executor currently uses a level barrier. It does not yet dispatch newly-ready tasks immediately, perform conflict/access-set analysis, support cancellation, or recover from task panics.

This is a generic executor primitive, not a Minecraft integration. A graph only captures dependencies explicitly declared by its caller; it cannot infer hidden reads, writes, or mod side effects.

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

The scheduler may run tasks concurrently only when their declared access sets do not conflict and required dependencies have completed. Unknown or legacy operations stay on the established serialized execution path.

## Region scheduling

Spatial regions are a useful first ownership strategy, inspired by regionized server designs. They are not a universal solution: entities can cross boundaries, redstone and fluids can span boundaries, and mods may access global state. Boundary interactions need explicit handoff, ordering, or serialized handling. Region size and scheduling policy must be measured rather than hard-coded as universally optimal.

## Tick semantics

Minecraft's tick behavior is observable. Parallel execution must preserve required happens-before relationships and avoid exposing partially updated state. The project will document any intentional semantic differences. Deterministic ordering is preferred when it does not erase the benefit of parallelism.

## Client scheduling

Client work has frame deadlines and responsiveness constraints. The scheduler must distinguish frame-critical tasks from background preparation and must never let background saturation starve input, rendering submission, or networking.

## Resource management

Worker count should be configurable and bounded. Defaults should account for the JVM, integrated server, rendering, operating-system work, and available processors rather than blindly creating one worker per reported logical CPU. Shutdown, world unload, dimension change, and server stop must cancel or drain tasks safely.
