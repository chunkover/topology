# ADR-0006 — Heterogeneous compute and adaptive execution

- **Status:** Accepted direction; implementation details remain staged
- **Date:** 2026-12-13

## Context

A Rust scheduler and multithreading alone are not a durable differentiator. Rust-based Minecraft server projects such as Pumpkin and FerrumC demonstrate that native Rust implementations and parallel execution are already active approaches. Topology's distinct product boundary remains improving the execution of the existing Minecraft JVM environment while preserving a deliberately tiered compatibility path for Java mods and established loader ecosystems.

Topology should therefore pursue measured use of the whole host compute system: CPU parallelism, SIMD, and selected GPU compute. These are execution capabilities, not goals that justify moving arbitrary Minecraft game logic off its owning thread.

## Decision

1. **SIMD is a first-class optimization target.** Every optimized kernel must have a scalar reference implementation, runtime CPU/OS feature detection, a safe fallback, equivalence tests, and benchmark evidence. Start with compiler auto-vectorization and stable Rust architecture intrinsics where justified. Do not require a particular CPU vendor or instruction set.
2. **GPU compute is a formal long-term capability.** It is limited initially to large, data-parallel, explicitly marshalled kernels such as noise/density evaluation, voxel transforms, and selected meshing stages. The Minecraft JVM remains authoritative for world state and commit.
3. **A backend-neutral compute interface is required before committing to a GPU API.** Evaluate wgpu first as a portable abstraction; retain the option of backend-specific Vulkan/DirectX 12/Metal implementations if measurements justify the complexity. CUDA is optional and must never be required. No GPU backend is selected by this ADR.
4. **Adaptive Execution Planner becomes a first-class architecture component.** It chooses among scalar CPU, SIMD CPU, and eligible GPU kernels using declared capabilities, input size, transfer/setup costs, device availability, workload history, and explicit policy. Initial decisions are deterministic thresholds and measured profiles, not opaque machine learning.
5. **Data-oriented memory layout is a prerequisite.** Prefer compact, contiguous, batch-oriented representations (including SoA where it helps) and explicit ownership. Avoid copying JVM object graphs or retaining raw Minecraft object aliases in native memory.
6. **Correctness and compatibility dominate dispatch.** A kernel is eligible only if its data contract, deterministic behavior requirements, and commit validation are satisfied. Unknown/legacy mod callbacks remain on their established thread unless explicitly proven safe.
7. **NUMA, cache locality, work-stealing policy, and asynchronous I/O** are optimization dimensions to measure after the core workload and telemetry exist; they are not blanket assumptions.

## Execution model

```text
Minecraft JVM state
      |
version-specific snapshot adapter
      |
validated immutable native-friendly batch
      |
Task/dependency/access analysis
      |
Adaptive Execution Planner
   |          |             |
scalar CPU   SIMD CPU     GPU compute
   |          |             |
   +----------+-------------+
              |
       result validation
              |
  epoch + ownership checked commit
              |
Minecraft JVM owner thread
```

The planner may choose a different backend per kernel invocation, but it must not change observable game semantics. GPU work is asynchronous and may be cancelled or discarded when its source epoch is stale. No GPU result is committed directly into live Minecraft state.

## Staged consequences

- Add reproducible benchmark fixtures and telemetry before tuning dispatch.
- Implement one representative CPU kernel and its scalar/SIMD equivalence tests before broad SIMD work.
- Implement a backend-neutral compute contract and CPU backend before a GPU backend.
- Prototype GPU acceleration only for a workload large enough to amortize transfer and dispatch costs.
- Compare end-to-end performance, not just isolated kernel throughput.
- Keep GPU unavailable / driver failure as a normal CPU fallback path.
- Do not claim support for a kernel/backend until correctness, fallback, cancellation, lifecycle, and real Minecraft integration tests pass.

## Explicit non-goals

- Moving arbitrary entity AI, redstone, block entities, mod callbacks, or mutable world objects to GPU.
- Replacing the Minecraft server or JVM.
- Requiring CUDA, a discrete GPU, AVX-512, or a specific vendor.
- Claiming linear speedup with worker count or claiming that GPU is always faster.
