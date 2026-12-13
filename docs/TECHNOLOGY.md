# Technology decisions

## Primary languages

### Kotlin
Kotlin is preferred for loader high-level implementation, public ergonomics, configuration, and mod-facing APIs where Java interoperability matters.

### Java
Java remains a first-class implementation and compatibility language. Minecraft and much of its mod ecosystem are Java-based; Java is appropriate for low-level JVM integration and compatibility surfaces.

### Rust
Rust is used for the native runtime, scheduler internals where appropriate, data-oriented representations, and selected compute kernels. Native code must justify its complexity with measured benefits.

## Libraries and interfaces

- **ASM:** JVM bytecode inspection and transformation.
- **Rayon:** candidate engine for data-parallel Rust kernels, not a substitute for dependency-aware game scheduling.
- **Java FFM:** preferred Java/native interface for the Java 25 baseline; JNI remains a compatibility option.
- **Cap'n Proto:** schema-driven control messages, diagnostics, configuration, and IPC if a process boundary is later justified. Avoid serialization in hot loops.
- **Gradle:** JVM build and multi-project coordination.
- **Cargo:** Rust workspace and native builds.

## SIMD strategy

SIMD is a first-class optimization target, but optimized code must be evidence-driven.

1. Keep a scalar implementation as the correctness oracle and universal fallback.
2. First improve data layout and enable compiler auto-vectorization.
3. Use stable Rust architecture intrinsics for kernels that remain demonstrably hot; isolate target-feature code behind runtime CPU and OS-state detection.
4. Dispatch among scalar, AVX2, AVX-512 subsets, and ARM NEON/SVE only when the exact required features are present. Keep architecture-specific code isolated and tested.
5. Run equivalence/property tests across implementations, including boundary values, alignment, tails, overflow, and deterministic behavior.
6. Benchmark end-to-end workloads. Wider vectors can reduce clock frequency or fail to help memory-bound workloads.

Do not make the entire binary require AVX2/AVX-512 or a particular vendor. A portable scalar path is mandatory. Portable SIMD abstractions may be evaluated, but the project must not depend on unstable Rust language features for its stable toolchain.

## GPU compute strategy

GPU compute is a formal long-term target for selected numeric/data-parallel kernels, not a requirement for all Minecraft work.

- Define a backend-neutral kernel contract and CPU implementation before adding a GPU API.
- Evaluate wgpu as the initial cross-platform abstraction candidate; this is an evaluation target, not yet a dependency or final backend decision.
- Keep Vulkan, DirectX 12, and Metal backend choices behind the abstraction. CUDA may be an optional specialized backend, never a requirement.
- Start with high-arithmetic-intensity, large-batch workloads such as noise/density evaluation, voxel transforms, and selected mesh stages.
- Account for host/device transfer, dispatch, synchronization, memory pressure, device loss, and cancellation. GPU execution is selected only when the estimated total cost beats CPU.
- GPU outputs are immutable candidate results tagged with source epochs. They are validated and committed by the JVM owner thread; no GPU kernel mutates live Minecraft state.

## Adaptive Execution Planner

The planner chooses only among implementations registered for a kernel and eligible under its correctness contract. Initial policy is deterministic and explainable:

- scalar CPU for small batches, unsupported hardware, or uncertain conditions;
- SIMD CPU for eligible batches when required features exist;
- GPU only when device availability, memory budget, batch size, and measured transfer/dispatch thresholds justify it.

Planner inputs include batch size, data shape, kernel capabilities, determinism requirements, hardware features, device state, measured cost profiles, and current resource pressure. Every choice records a reason. The planner must always have a safe CPU fallback and must not infer thread safety from profiling.

## Data-oriented and platform optimization

Prefer contiguous bounded buffers, batching, cache-aware traversal, and SoA/AoS layouts selected by measurement. Reuse owned buffers where safe; avoid allocator churn and hidden copies across FFM. Work stealing, CPU affinity, NUMA-aware placement, asynchronous I/O, and memory pools are later tuning areas gated by profiling and platform-specific tests.

## Elixir
Elixir is not part of the initial runtime or tick path. It may be reconsidered for optional external operations such as fleet orchestration, supervision, dashboards, or distributed control if a concrete requirement emerges.

## Decision summary
The chosen direction is Kotlin + Java + Rust, with ASM, Rayon, FFM/JNI, and Cap'n Proto used for distinct purposes. Java 25 is the initial JVM baseline. The first concrete integration matrix is Minecraft 26.4, Java 25, Fabric Loader 0.20.1, Fabric API 0.169.3+26.4, official unobfuscated names, Loom 1.19.7, and Gradle 9.8.1. The first adapter is server-side lifecycle-only.

The heterogeneous-compute direction is accepted, but no GPU API, GPU backend, SIMD dependency, or adaptive learning system is committed yet.

## Native runtime ownership boundary
The Rust RuntimeHost manages independent Scheduler instances and lifecycle registries through opaque integer handles. The isolated topology-abi crate exports scalar C ABI operations; the core topology-runtime crate retains unsafe_code = forbid.

Java 25 FFM downcalls invoke experimental ABI v2. Kotlin retains Minecraft string IDs and maps them to opaque native handles. Minecraft objects and strings remain on the JVM side.

## Native ABI
The experimental JVM/native control and lifecycle surface is specified in docs/interop/NATIVE-ABI.md. It is not an accepted ABI stability commitment.
