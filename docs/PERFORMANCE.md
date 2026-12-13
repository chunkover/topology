# Performance and validation

## No unmeasured speedup claims

Topology will publish performance claims only with reproducible workloads, baselines, hardware details, software versions, and correctness results. More threads do not guarantee faster execution.

## Metrics

Capture at minimum:
- tick duration and percentile distribution;
- frame time and percentile distribution on clients;
- task queue depth and wait time;
- worker utilization and idle time;
- task throughput and scheduler overhead;
- JVM/native boundary call count and duration;
- allocation rate, GC pauses, and memory footprint;
- chunk generation/load throughput where applicable;
- correctness failures, timeouts, and save/load consistency.

## Benchmark layers

1. **Microbenchmarks:** scheduler, bridge, serialization, SIMD kernels.
2. **Subsystem benchmarks:** chunk preparation, lighting, selected data transforms.
3. **Integration benchmarks:** representative worlds, entity counts, redstone and modded workloads.
4. **End-to-end benchmarks:** client frame times and server tick performance under controlled conditions.

Compare against unmodified Minecraft and relevant established optimizations where fair and reproducible. Record configuration differences.

## Correctness gates

A faster result is invalid if it changes required behavior or corrupts state. Benchmark runs should include invariant checks and repeatable seeds where possible. Stress tests should include chunk/region boundaries, entity movement, world unload, save operations, and high task contention.

## CPU optimization policy

Start with scalar code and profile first. Add SIMD only when:
- a specific kernel is demonstrably hot;
- the data layout is suitable;
- the optimized implementation passes equivalence tests;
- runtime dispatch and fallback work;
- end-to-end benchmarks show a meaningful improvement.

## Reporting

Every benchmark report should include CPU model and feature set, core/thread count, memory, OS, JVM, Minecraft version, loader/mod set, world seed or fixture, warm-up policy, sample count, and raw results. Avoid comparing numbers from materially different environments without qualification.
