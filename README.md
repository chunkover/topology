# Topology

**Topology** is an experimental, performance-oriented execution platform and emerging mod loader for Minecraft: Java Edition. Its central goal is to make substantially better use of multicore CPUs on both the client and server while preserving Minecraft's observable behavior wherever practical.

The project combines a Kotlin/Java JVM integration layer with a Rust native runtime. It is intended to grow into an independent modding platform with its own APIs and carefully scoped compatibility layers for existing ecosystems.

> **Status:** early implementation stage. The Rust scheduler foundation and an experimental Java 25 FFM bridge (runtime, world, dimension, and chunk lifecycle) are implemented and tested in Linux CI. Minecraft lifecycle hooks, game integration, compatibility layers, and performance claims are not ready; no compatibility or performance guarantees are made.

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

The multi-language workspace and scalar JVM/native lifecycle bridge are implemented. The current FFM bridge can create and manage Rust Scheduler runtimes, WorldContext, DimensionContext, and ChunkContext lifecycle scopes. It does **not** attempt to parallelize arbitrary Minecraft world mutation. Minecraft-version-specific hooks, mappings, loader integration, and compatibility targets must be selected and validated before invasive game integration begins.
