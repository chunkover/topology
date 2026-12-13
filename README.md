# Topology

**Topology** is an experimental, performance-oriented execution platform and emerging mod loader for Minecraft: Java Edition. Its central goal is to make substantially better use of multicore CPUs on both the client and server while preserving Minecraft's observable behavior wherever practical.

The project combines a Kotlin/Java JVM integration layer with a Rust native runtime. It is intended to grow into an independent modding platform with its own APIs and carefully scoped compatibility layers for existing ecosystems.

> **Status:** early architecture and bootstrap stage. The design documents describe goals and proposed interfaces, not completed capabilities. No performance claims or compatibility guarantees are made yet.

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

## Initial implementation boundary

The first implementation milestone is a buildable multi-language workspace and a minimal JVM/native bridge boundary. It does **not** attempt to parallelize arbitrary Minecraft world mutation. Minecraft-version-specific hooks, mappings, loader integration, and compatibility targets must be selected and validated before invasive game integration begins.
