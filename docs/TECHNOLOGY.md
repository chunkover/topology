# Technology decisions

## Primary languages

### Kotlin

Kotlin is the preferred language for the loader's high-level implementation, public ergonomics, configuration, and mod-facing APIs where Java interoperability is important.

### Java

Java remains a first-class implementation and compatibility language. Minecraft and much of its mod ecosystem are Java-based; Java is appropriate for low-level JVM integration and compatibility surfaces.

### Rust

Rust is used for the native runtime, scheduler internals where appropriate, data-oriented representations, and selected compute kernels. Native code must justify its complexity with measured benefits.

## Libraries and interfaces

- **ASM:** JVM bytecode inspection and transformation.
- **Rayon:** candidate engine for data-parallel Rust kernels, not a substitute for dependency-aware game scheduling.
- **Java FFM:** preferred Java/native interface where supported by the selected Java baseline; JNI remains a compatibility option.
- **Cap'n Proto:** schema-driven control messages, diagnostics, configuration, and IPC if a process boundary is later justified. Avoid serialization in hot loops.
- **Gradle:** JVM build and multi-project coordination.
- **Cargo:** Rust workspace and native builds.

## SIMD

Provide scalar baseline implementations first. Add runtime-dispatched SIMD implementations such as AVX2 and AVX-512 only for kernels where profiling shows a bottleneck and benchmarks demonstrate a benefit. Detect CPU and OS state at runtime, preserve portable fallbacks, and avoid requiring a specific vendor. Consider ARM NEON/SVE and other targets as the portability matrix evolves.

AVX-512 availability varies across processors and instruction subsets; code must check the exact features it needs. Wider vectors can also affect frequency or fail to help memory-bound workloads. SIMD is an optimization, not an architectural assumption.

## Elixir

Elixir is not part of the initial runtime or tick path. It may be reconsidered for optional external operations such as fleet orchestration, supervision, dashboards, or distributed control if a concrete requirement emerges. It is not needed to supervise threads inside a single Minecraft process.

## Decision summary

The chosen direction is Kotlin + Java + Rust, with ASM, Rayon, FFM/JNI, and Cap'n Proto used for distinct purposes. Elixir is deferred. The initial JVM baseline is Java 25, matching the target Minecraft 26.x generation. The first concrete integration matrix is Minecraft 26.4, Java 25, Fabric Loader 0.20.1, Fabric API 0.169.3+26.4, official Mojang names, Loom 1.19.7, and Gradle 9.8.1. This first adapter is dedicated-server lifecycle-only.

## Native runtime ownership boundary

The Rust crate includes a process-local `RuntimeHost` that creates,
tracks, cancels, and shuts down independent Scheduler instances through
opaque integer handles. The isolated `topology-abi` crate exports scalar C ABI operations for runtime, world, dimension, and chunk lifecycle. The core
`topology-runtime` crate retains the workspace-level `unsafe_code = forbid`
policy.

Java 25 is the initial JVM baseline. The loader uses the finalized Foreign
Function & Memory API (FFM), with native access explicitly enabled at process
startup (for example, `--enable-native-access=ALL-UNNAMED` for the current
classpath-based loader). A Java helper owns the shared FFM Arena and
MethodHandles; Kotlin exposes the typed control API and tracks handles owned
by that library instance. The current ABI v2 also forwards world/dimension/chunk lifecycle operations using opaque integer handles and signed coordinates; Minecraft objects and strings remain on the JVM side.


## Native ABI draft

The experimental JVM/native control and lifecycle surface is specified in `docs/interop/NATIVE-ABI.md`. It uses scalar values and opaque handles only; it is not an accepted ABI stability commitment.


## Experimental native ABI implementation

The scalar ABI is implemented in the separate `topology-abi` crate. This isolates exported symbol attributes from the core runtime crate, which retains `unsafe_code = forbid`. The ABI exposes runtime, world, dimension, and chunk lifecycle operations; it carries no Minecraft objects, pointers, strings, or task payloads. Java 25 FFM downcalls invoke these symbols in integration tests. A Fabric 26.4 dedicated-server adapter now forwards real server-level and chunk lifecycle events. Cross-platform packaging, client hooks, and game-state task adapters remain outstanding.
