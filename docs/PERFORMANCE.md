# Performance and validation

## No unmeasured speedup claims

Topology will publish performance claims only with reproducible workloads, baselines, hardware details, software versions, distributions, and correctness results. More threads, wider SIMD vectors, or a GPU do not guarantee faster execution. Performance is one of eight product principles; compatibility, safety, determinism, observability, adaptability, developer experience, and reliability are defined in [Product principles](PRODUCT-PRINCIPLES.md).

## Metrics

Capture at minimum:
- server tick duration and p50/p95/p99 distribution;
- client frame time and p50/p95/p99 distribution;
- task queue depth, wait time, scheduler overhead, and admission rejections;
- worker utilization, idle time, and work-stealing activity;
- scalar/SIMD/GPU kernel throughput and selected backend;
- CPU feature set, per-core utilization, cache misses where available;
- GPU utilization, memory use, transfer time, dispatch time, and device queue depth;
- JVM/native boundary call count and duration;
- allocation rate, GC pauses, native memory, and peak resident memory;
- chunk generation/load/save throughput where applicable;
- correctness failures, timeouts, stale-result discards, cancellations, and save/load consistency;
- trace/metrics collection overhead and retained diagnostic size;
- compatibility level and conformance outcomes for the tested mod/version matrix.

## Benchmark layers

1. **Microbenchmarks:** scheduler, bridge, memory layout, scalar/SIMD kernels, GPU dispatch and transfer overhead.
2. **Kernel benchmarks:** fixed-size and scaling sweeps for noise/density, voxel transforms, and selected meshing kernels.
3. **Subsystem benchmarks:** chunk preparation, lighting candidates, and selected data transforms.
4. **Integration benchmarks:** representative worlds, entity counts, redstone and modded workloads.
5. **End-to-end benchmarks:** client frame times and server tick performance under controlled conditions.

For each eligible kernel compare scalar CPU, SIMD CPU, and GPU where implemented. Include small, medium, and large batch sizes to identify crossover points rather than reporting only the best GPU case.

## Baselines and comparison matrix

Compare unmodified Minecraft; Minecraft with Topology lifecycle/loader only; Topology CPU parallel scheduler without SIMD specialization; Topology with SIMD kernels; Topology with GPU kernels; and combined eligible optimizations. Compare against relevant established optimizations where fair and reproducible. Record exact versions, mod sets, configuration, world fixture/seed, hardware, warm-up, sample counts, and raw results. Competitor server implementations such as Pumpkin or FerrumC are not direct substitutes for JVM/modded-Minecraft baselines; compare them only on carefully matched protocol/server workloads and label the architectural difference.

## Correctness and determinism gates

A faster result is invalid if it changes required behavior or corrupts state. Benchmark runs should include invariant checks and repeatable seeds where possible. Stress tests should include chunk/region boundaries, entity movement, world unload, save operations, high task contention, cancellation, and stale asynchronous GPU results.

Each kernel/task group declares whether its result must be bitwise deterministic, deterministically ordered, or equivalent within a documented tolerance. Run repeated trials across worker counts and every eligible backend. Record seeds, configuration, runtime versions, and planner decisions. Do not compare outputs using a looser tolerance than the declared contract.

SIMD implementations require scalar equivalence tests, including tails, alignment, overflow, and deterministic output. GPU implementations require CPU/GPU equivalence tolerances appropriate to the kernel, explicit determinism classification, device-loss handling, cancellation, and stale-epoch rejection.

## Observability overhead

Metrics and traces must be bounded and configurable. Benchmark with instrumentation disabled, metrics enabled, and detailed tracing enabled to quantify overhead. Diagnostic exports should include execution metadata and failure context without collecting world contents by default. Avoid unbounded per-task logs in production workloads.

## CPU optimization policy

Start with scalar code, suitable data layout, and profiling. Add SIMD only when a specific kernel is hot, the layout is suitable, equivalence and fallback tests pass, and end-to-end benchmarks show a meaningful improvement.

## GPU admission policy

GPU is not a default execution destination. Include transfer, staging allocation, dispatch, synchronization, contention, and result validation in the cost model. The planner should select GPU only above a measured crossover threshold. CPU fallback must remain available when the GPU is absent, busy, unsupported, or loses its device.

## Reporting

Every benchmark report should include CPU model and feature set, core/thread count, memory, GPU model/driver/API, OS, JVM, Minecraft version, loader/mod set, world seed or fixture, warm-up policy, sample count, raw results, correctness outcomes, backend decisions, and instrumentation configuration.
