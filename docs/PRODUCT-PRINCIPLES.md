# Product principles

Topology is an execution platform for Minecraft: Java Edition. Its purpose is not merely to make selected workloads faster: it must make execution **fast, compatible, safe, explainable, predictable, usable, and resilient** while preserving Minecraft as the authority over game state.

These principles describe intended product behavior. They are not claims that every capability is implemented today. See [Implementation status](STATUS.md) and [Roadmap](ROADMAP.md).

## 1. Performance — measured acceleration

Topology should use available hardware effectively: multicore CPU execution, SIMD, and optional GPU compute for suitable workloads.

- Optimize complete workloads, not isolated headline numbers.
- Include scheduling, data movement, allocation, synchronization, and commit costs.
- Keep scalar CPU implementations as correctness references and universal fallback.
- Publish reproducible baselines, hardware/software details, distributions, and correctness results.
- Never promise linear scaling or assume that SIMD/GPU is always faster.

## 2. Compatibility — preserve the Minecraft ecosystem

Minecraft remains hosted by its JVM environment. Topology should provide its own coherent API while building existing-loader compatibility in explicit, tested stages.

- Publish a versioned compatibility matrix and conformance suites.
- Distinguish loading, API compatibility, behavior compatibility, and parallel-safe integration.
- Keep unknown and legacy callbacks on their established thread unless a specific contract proves otherwise.
- Do not describe a mod as parallel-safe merely because it loads.
- Isolate version-specific Minecraft internals behind adapters.

## 3. Safety — make concurrency contracts explicit

Parallel work is admitted only when its data ownership, access set, dependencies, lifecycle, and commit behavior are understood.

- Use bounded immutable snapshots and owned native buffers.
- Declare read/write access and task dependencies.
- Validate epoch, ownership, and relevant dependencies before applying results.
- Keep live Minecraft state authoritative on its owning JVM thread.
- Treat cancellation, unload, stale results, and resource limits as normal execution cases.
- Do not infer thread safety from profiling or runtime success.

## 4. Determinism — define and test reproducibility

Determinism is a scoped contract, not a blanket promise about all of Minecraft.

- Classify kernels and task groups by determinism requirements.
- For deterministic workloads, define stable inputs, ordering rules, numeric behavior, and observable outputs.
- Test repeated execution across worker counts and eligible backends.
- Record seeds, configuration, versions, and execution decisions for reproducible investigations.
- Where floating-point or backend behavior cannot be bit-identical, document and test an explicit tolerance or equivalence relation.
- Never silently weaken a determinism requirement to enable a faster backend.

## 5. Observability — explain execution

Developers and server operators should be able to understand what Topology did and why.

- Expose bounded metrics for queues, task latency, worker utilization, backend choice, memory, stale-result discards, cancellations, and failures.
- Provide task/decision traces with correlation identifiers and useful causal relationships.
- Explain planner decisions, including why a backend was selected or rejected.
- Offer diagnostics suitable for bug reports without requiring users to share world data or sensitive content.
- Keep instrumentation overhead measurable and configurable; avoid unbounded trace retention.

## 6. Adaptability — optimize for the actual machine and workload

Topology should adapt execution to available hardware and current workload conditions without compromising correctness.

- Select only implementations that satisfy a kernel's declared capability contract.
- Use deterministic, explainable policy and measured crossover thresholds first.
- Consider batch size, transfer/setup cost, device availability, memory budget, and resource pressure.
- Support manual overrides and a conservative CPU-only mode.
- Profile history may tune performance thresholds but must never grant safety or compatibility eligibility.

## 7. Developer experience — make correct integrations practical

Topology APIs should help mod authors express intent without requiring them to implement a scheduler.

- Provide clear Kotlin/Java APIs and documented Rust/native kernel contracts where appropriate.
- Make thread affinity, data ownership, cancellation, and commit rules visible in types or explicit declarations.
- Supply examples, compatibility diagnostics, conformance tests, profiling tools, and benchmark helpers.
- Version public APIs deliberately and document migration paths.
- Prefer safe defaults and actionable errors over implicit behavior.

## 8. Reliability — fail visibly and contain failures

Topology should handle routine failure modes without corrupting world state or silently losing work.

- Bound queues, memory use, and in-flight device work.
- Define cancellation, shutdown, unload, and device-loss behavior.
- Reject stale or invalid results rather than applying them.
- Report failures with enough context to diagnose them, while avoiding sensitive world-data capture by default.
- Provide a documented safe fallback where one is valid; otherwise stop the affected operation visibly.
- Test repeated load/unload, contention, cancellation, panic/exception paths, and save/load integrity.

## Cross-cutting rule: correctness gates every optimization

A backend or integration is eligible only when it satisfies the relevant safety, compatibility, determinism, and resource contracts. Performance policy chooses among eligible implementations; it cannot make an ineligible implementation safe.

## Product promise and non-promises

Topology aims to be a high-performance, observable, compatibility-conscious execution platform for Minecraft. It does **not** promise universal compatibility with every mod, arbitrary parallel execution of legacy callbacks, bit-identical results for every floating-point backend, protection from every process-level native failure, or automatic speedups on every machine.

Capabilities become supported only after their documented tests and release gates pass.
