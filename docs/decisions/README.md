# Architecture decision records

This directory records decisions that materially affect Topology's architecture. A decision can be superseded; do not silently rewrite history.

## Accepted direction

- **ADR-0001 — Multi-language architecture:** Kotlin and Java for JVM integration and loader; Rust for native runtime and selected compute kernels.
- **ADR-0002 — Interop boundaries:** FFM preferred where supported, JNI as a fallback; Cap'n Proto for control/schema/IPC rather than per-task hot paths.
- **ADR-0003 — Parallel safety:** explicit ownership and dependency contracts; unknown and legacy callbacks remain serialized.
- **ADR-0004 — SIMD policy:** scalar baseline, runtime feature detection, optional optimized kernels.
- **ADR-0005 — Elixir deferred:** not in the initial in-process runtime.

## Open decisions

- Initial Minecraft version and supported version policy.
- Minimum Java version and FFM availability.
- Initial mappings and loader integration approach.
- First existing-loader compatibility target.
- Region size and whether region ownership is the primary world execution model.
- Native library packaging and platform support matrix.
- Final native ABI result encoding and the reviewed unsafe/binding boundary (draft contract: `docs/interop/NATIVE-ABI.md`).
- Public mod API and ABI stability policy.

New records should state context, decision, alternatives, consequences, status, and date.
