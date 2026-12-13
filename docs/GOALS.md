# Goals and scope

## Mission

Topology is an independent Minecraft: Java Edition execution platform and mod loader whose defining capability is safe, measured multicore execution across client and server workloads. It aims to improve CPU utilization without casually changing gameplay semantics or assuming that every legacy mod is thread-safe.

## In scope

- Client, dedicated-server, and integrated-server execution.
- A Kotlin/Java loader and integration layer.
- A Rust native runtime for scheduling primitives and suitable data-parallel workloads.
- Dependency-aware task scheduling, work distribution, and explicit data ownership.
- Parallel chunk-related work and other isolated workloads, introduced incrementally.
- A first-party mod API that makes execution constraints explicit.
- Compatibility adapters for existing mod ecosystems, developed and tested in stages.
- Portable CPU optimization, including runtime-dispatched SIMD implementations.
- Reproducible correctness, compatibility, and performance testing.

## Non-goals for the initial milestones

- Rewriting Minecraft or replacing the JVM.
- Automatically running arbitrary existing mod callbacks on worker threads.
- Promising linear speedup with core count.
- Requiring AVX-512 or any particular CPU vendor.
- Moving every game subsystem into Rust.
- Introducing distributed simulation or Elixir into the game tick path.
- Claiming Forge, NeoForge, Fabric, or Quilt compatibility before passing a defined test matrix.

## Success criteria

A milestone is successful only when it has:
1. A stated workload and baseline.
2. Correctness tests, including stress and repeatability tests where relevant.
3. A measured result on documented hardware and software.
4. A fallback path for unsupported platforms or CPUs.
5. Clear limits and compatibility notes.

Performance goals will be quantified after baseline measurements. Initial targets are architectural: low bridge overhead, bounded scheduling overhead, no unsafe cross-region mutation, and useful scaling on genuinely independent workloads.

## Terminology

- **Loader:** discovers mods, resolves metadata/dependencies, transforms or instruments classes, and initializes lifecycle entry points.
- **Runtime:** executes tasks and manages native resources.
- **Adapter:** integration code for a Minecraft version, mapping set, or external loader API.
- **Parallel-safe task:** a task whose inputs, outputs, ownership, and ordering constraints are declared and enforced.
- **Region:** a spatial partition used as one possible ownership/scheduling boundary; it is not assumed to be the only execution model.
