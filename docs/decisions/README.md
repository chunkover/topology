# Architecture decision records

This directory records decisions that materially affect Topology's architecture. A decision can be superseded; do not silently rewrite history.

## Accepted direction

- **ADR-0001 — Multi-language architecture:** Kotlin and Java for JVM integration and loader; Rust for native runtime and selected compute kernels.
- **ADR-0002 — Interop boundaries:** FFM preferred where supported, JNI as a fallback; Cap'n Proto for control/schema/IPC rather than per-task hot paths.
- **ADR-0003 — Parallel safety:** explicit ownership and dependency contracts; unknown and legacy callbacks remain serialized.
- **ADR-0004 — SIMD policy:** scalar baseline, runtime feature detection, optional optimized kernels.
- **ADR-0005 — Elixir deferred:** not in the initial in-process runtime.
- **ADR-0006 — Heterogeneous compute:** SIMD as a first-class target, optional GPU compute for eligible batch kernels, and an explainable Adaptive Execution Planner. See ADR-0006-HETEROGENEOUS-COMPUTE.md.
- **ADR-0007 — Product principles:** performance, compatibility, safety, scoped determinism, observability, adaptability, developer experience, and reliability. See ADR-0007-PRODUCT-PRINCIPLES.md.
- **ADR-0008 — Native runtime distribution:** platform-neutral primary Modrinth JAR plus platform-specific native supplementary files, direct CDN downloads, and a release-generated SHA-512 manifest. Publication is gated on Modrinth policy confirmation. See ADR-0008-MODRINTH-NATIVE-DISTRIBUTION.md.

## Open decisions

- Native library packaging and platform support matrix.
- Final public mod API and ABI stability policy.
- Exact SIMD abstraction/dependency after scalar kernels and benchmark fixtures exist.
- GPU API/backend selection after evaluating portable and native options against a real kernel.
- First GPU-eligible Minecraft workload and its numeric determinism requirements.
- Exact public metrics/trace schema and diagnostic export format.

New records should state context, decision, alternatives, consequences, status, and date.
