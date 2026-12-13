# Client and server execution

## Supported environments

Topology is designed for three environments:

1. **Client:** rendering, input, client world, networking, asset and chunk preparation.
2. **Dedicated server:** authoritative world simulation, networking, persistence, and server lifecycle.
3. **Integrated server:** client and server workloads in one process, sharing finite CPU and memory resources.

## Shared core

The scheduler, task model, ownership primitives, diagnostics, and native bridge should be shared. Environment-specific adapters provide lifecycle hooks, priorities, and workload registration.

## Client requirements

- Keep frame-critical work responsive.
- Separate background preparation from work required to submit a frame.
- Prevent background tasks from starving input and networking.
- Coordinate client-world work with rendering resource lifetimes.
- Handle world transitions and resource reloads by cancelling or draining dependent tasks.

Rendering parallelization is not assumed to be solved by the general world scheduler. Graphics API context ownership and driver constraints require a separate design.

## Server requirements

- Preserve authoritative world state and save integrity.
- Apply bounded backpressure when the server is overloaded.
- Expose tick duration, scheduling delay, queue depth, and worker utilization.
- Support dedicated server lifecycle and headless operation.
- Keep mod callbacks on their documented thread unless a safe contract exists.

## Integrated server

The integrated server must not monopolize all workers. The scheduler should support workload classes or budgets so client responsiveness is not lost to server simulation. Defaults require measurement on low-core and high-core systems.

## Networking and consistency

Network I/O may remain asynchronous, but packet handling that mutates world state must be routed through the appropriate ownership/synchronization mechanism. Client and server do not share authoritative world state merely because they share a process.
