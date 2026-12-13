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

The chosen direction is Kotlin + Java + Rust, with ASM, Rayon, FFM/JNI, and Cap'n Proto used for distinct purposes. Elixir is deferred. Exact dependency versions and minimum supported Java/Minecraft versions remain open until the compatibility and build matrix is selected.

## Native runtime ownership boundary

The Rust crate now includes a process-local `RuntimeHost` that creates,
tracks, cancels, and shuts down independent Scheduler instances through
opaque integer handles. It owns no raw pointers and exposes no C ABI symbols.
This gives the future JVM binding a lifecycle model to map onto, but it is not
yet callable from Java.

The workspace currently forbids unsafe Rust. Exporting stable C ABI symbols
or implementing JNI/FFM downcalls may require a narrowly-scoped unsafe boundary
or a different generated binding strategy. Do not weaken the workspace safety
policy implicitly. The selected Minecraft/Java baseline and FFM availability
must be settled before choosing the concrete binding. The loader therefore
defines an injectable `NativeRuntimeApi` contract and `NativeRuntimeBridge`
owner, but no production implementation loads a native library yet.


## Native ABI draft

The initial JVM/native control surface is specified in `docs/interop/NATIVE-ABI.md`. It is intentionally limited to ABI version, runtime creation, cancellation, and destruction with scalar values and opaque handles. The draft is not an accepted ABI stability commitment and does not authorize weakening the workspace unsafe-code policy. Native symbols and a production JVM binding remain unimplemented.


## Experimental native ABI implementation

The scalar ABI is implemented in the separate `topology-abi` crate. This isolates exported symbol attributes from the core runtime crate, which retains `unsafe_code = forbid`. The ABI exposes version/create/cancel/destroy only; it carries no Minecraft objects, pointers, strings, or task payloads. CI builds the release cdylib. A JVM FFM/JNI binding and cross-platform packaging are still outstanding.
