# Topology

**Topology** is an experimental, performance-oriented execution platform and emerging mod loader for Minecraft: Java Edition. Its central goal is to make substantially better use of multicore CPUs on both the client and server while preserving Minecraft's observable behavior wherever practical.

The project combines a Kotlin/Java JVM integration layer with a Rust native runtime. It is intended to grow into an independent modding platform with its own APIs and carefully scoped compatibility layers for existing ecosystems.

> **Status:** early implementation stage. The Rust scheduler foundation and an experimental Java 25 FFM bridge (runtime, world, dimension, and chunk lifecycle) are implemented and tested in Linux CI. CI also builds native ABI artifacts on Linux, Windows, and macOS. A first Fabric 26.4 server-side lifecycle adapter is now present and compiled in Linux CI. Client hooks, game-state adapters, parallel workloads, compatibility guarantees, and performance claims are not ready.

## Documentation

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

1. Multicore execution is the primary technical objective, not a marketing label.
2. Correctness, determinism where required, and world-save safety take precedence over throughput.
3. Parallelize only work whose data ownership and dependencies are understood.
4. Keep the hot path in-process and avoid unnecessary serialization.
5. Support client, dedicated server, and integrated server from the architecture's beginning.
6. Provide an independent mod API; treat legacy-loader compatibility as a staged, explicit project.
7. Measure improvements against reproducible baselines on representative hardware.
8. Retain scalar and portable fallbacks for hardware-specific optimizations.

## Build requirements

- Java 25 (JDK), including FFM native access enabled at runtime for the current classpath-based loader: `--enable-native-access=ALL-UNNAMED`.
- Gradle 9.8.1 or newer within the supported Kotlin Gradle Plugin compatibility range (CI currently validates with Gradle 9.8.1 and Kotlin 2.5.0).
- Rust stable toolchain with Cargo.

## Initial implementation boundary

The multi-language workspace and scalar JVM/native lifecycle bridge are implemented. A Fabric 26.4 server adapter forwards server-level and chunk load/unload events through Java 25 FFM into Rust lifecycle registries. CI builds OS-specific native libraries for Linux, Windows, and macOS; Java FFM runtime validation remains Linux-only. It does **not** yet schedule Minecraft world work or mutate game state from native workers. The first supported development matrix is Minecraft 26.4 + Fabric Loader 0.20.1 + Fabric API 0.169.3+26.4; this is an integration target, not a claim of general Fabric-mod compatibility.
