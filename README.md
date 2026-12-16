# Topology

**Topology** is an experimental, performance-oriented execution platform and emerging mod loader for Minecraft: Java Edition. Its goal is to make better use of multicore CPUs and heterogeneous hardware while preserving Minecraft's observable behavior and supporting the existing JVM mod ecosystem through explicit compatibility stages.

Topology is not performance-only: it is designed around eight product principles — performance, compatibility, safety, determinism, observability, adaptability, developer experience, and reliability.

The project combines a Kotlin/Java JVM integration layer with a Rust native runtime. It is intended to grow into an independent modding platform with its own APIs and carefully scoped compatibility layers for existing ecosystems.

> **Status:** early implementation stage. The Rust scheduler foundation and experimental Java 25 FFM bridge (runtime, world, dimension, chunk lifecycle, and scheduler-backed chunk compute) are implemented and tested in Linux CI. CI also builds native ABI artifacts on Linux, Windows, and macOS. A first Fabric 26.4 server-side adapter is present. The opt-in `/topology analyze-chunk` command captures a real loaded chunk on the server thread, dispatches the copied snapshot from a bounded JVM executor, and runs the summary task through the persistent Rust Scheduler/Rayon pool. Native chunk epochs/cancellation, JVM load-generation checks, and an owner-thread commit gate with exact block-state snapshot comparison reject results invalidated by unload/reload or intervening block-state changes. This remains a read-only integration prototype; live server execution, general world-state commits, broad compatibility guarantees, and performance claims are not ready.

## Documentation

- [Getting started: build and try the current prototype](docs/GETTING-STARTED.md)

- [Product principles](docs/PRODUCT-PRINCIPLES.md)
- [Project goals and scope](docs/GOALS.md)
- [Architecture](docs/ARCHITECTURE.md)
- [Runtime and scheduling](docs/RUNTIME.md)
- [Parallel-safety model](docs/PARALLEL-SAFETY.md)
- [Technology decisions](docs/TECHNOLOGY.md)
- [Client and server model](docs/CLIENT-SERVER.md)
- [Compatibility strategy](docs/COMPATIBILITY.md)
- [Performance and validation](docs/PERFORMANCE.md)
- [Roadmap](docs/ROADMAP.md)
- [Implementation status](docs/STATUS.md)
- [Fabric 26.4 integration](docs/FABRIC-26.4.md)
- [Architecture decision records](docs/decisions/README.md)

## Guiding principles

1. Optimize complete workloads using reproducible evidence; do not promise universal speedups.
2. Preserve the JVM and mod ecosystem through explicit, tested compatibility levels.
3. Make ownership, dependencies, thread affinity, and commit validation explicit.
4. Define determinism guarantees per workload and test them across eligible execution modes.
5. Make scheduler and planner behavior observable, explainable, bounded, and diagnosable.
6. Adapt execution to available hardware only among implementations that satisfy correctness contracts.
7. Make safe integration practical through stable APIs, examples, conformance tests, and actionable diagnostics.
8. Handle cancellation, unload, resource limits, and failures as normal design cases.

See [Product principles](docs/PRODUCT-PRINCIPLES.md) for the normative definitions and non-promises. These are accepted design requirements, not claims that all capabilities are implemented.

## Build requirements

- Java 25 (JDK), including FFM native access enabled at runtime for the current classpath-based loader: `--enable-native-access=ALL-UNNAMED`.
- Gradle 9.8.1 or newer within the supported Kotlin Gradle Plugin compatibility range (CI currently validates with Gradle 9.8.1 and Kotlin 2.5.0).
- Rust stable toolchain with Cargo (native development only; not required by mod users).

## Initial implementation boundary

The multi-language workspace and scalar JVM/native lifecycle bridge are implemented. A Fabric 26.4 server adapter forwards server-level and chunk load/unload events through Java 25 FFM into Rust lifecycle registries. CI builds OS-specific native libraries for Linux, Windows, and macOS; Java FFM runtime validation remains Linux-only. The `/topology analyze-chunk` command is an explicit manual integration workload, not normal tick scheduling. It does schedule the summary computation asynchronously through the native Scheduler, but Topology does **not** yet schedule vanilla tick workloads or mutate game state from native workers. A completion notification is posted to the server thread only through the owner-thread gate after load-generation and exact block-state snapshot revalidation. The first supported development matrix is Minecraft 26.4 + Fabric Loader 0.20.1 + Fabric API 0.169.3+26.4; this is an integration target, not a claim of general Fabric-mod compatibility.

## License

Shandy is licensed under the [Apache License, Version 2.0](LICENSE).
See [NOTICE](NOTICE) for attribution notices.
