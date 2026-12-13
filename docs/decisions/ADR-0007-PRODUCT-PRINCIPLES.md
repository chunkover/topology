# ADR-0007 — Product principles beyond performance

- **Status:** Accepted
- **Date:** 2026-12-13

## Context

Topology needs a durable identity beyond raw throughput and native parallelism. Minecraft server reimplementations and optimization projects already explore Rust, multicore scheduling, and low-level performance. Topology's product boundary is an execution platform integrated with the existing Minecraft JVM and mod ecosystem.

A credible platform must also be compatible in explicit stages, safe under concurrency, reproducible where required, observable, adaptable to different machines, practical for developers, and resilient to routine failures. These qualities must be treated as product requirements rather than marketing claims.

## Decision

Adopt the eight principles in [Product principles](../PRODUCT-PRINCIPLES.md) as the project's product-level design constraints:

1. **Performance:** optimize measured end-to-end workloads, with portable fallbacks.
2. **Compatibility:** preserve the JVM ecosystem through explicit compatibility levels and conformance tests.
3. **Safety:** require explicit ownership, dependency, lifecycle, and validated-commit contracts.
4. **Determinism:** define reproducibility guarantees per workload and test them across execution configurations.
5. **Observability:** expose bounded metrics, traces, and explainable planner decisions.
6. **Adaptability:** select among eligible implementations using explainable, measured policies.
7. **Developer experience:** provide clear APIs, safe defaults, diagnostics, examples, and migration paths.
8. **Reliability:** bound resources, contain failures where possible, reject invalid results, and define shutdown/fallback behavior.

Correctness is a cross-cutting gate: performance policy may select only implementations already proven eligible under the relevant compatibility, safety, determinism, and resource contracts.

## Scope and guarantees

- These principles are accepted design requirements, not a statement that the features are implemented.
- Determinism is scoped to declared workloads; Topology does not promise that every Minecraft behavior is globally deterministic.
- Compatibility levels must remain distinct. Successful loading is not evidence of behavioral compatibility or parallel safety.
- Observability must be bounded and configurable; diagnostic collection must not silently capture world contents.
- Reliability does not imply that an in-process native crash can always be contained. The project must document the actual fault boundary.
- Adaptive profiling may tune cost thresholds but cannot infer correctness, thread safety, or compatibility.

## Consequences

- Product principles become a first-class documentation entry and a review checklist for architecture and API changes.
- Roadmap work must include compatibility conformance, deterministic replay/verification, telemetry, diagnostics, and failure-path tests alongside performance work.
- Release readiness requires evidence for the advertised compatibility and reliability level, not just successful compilation or microbenchmarks.
- Documentation must label accepted targets, implemented components, and supported capabilities separately.

## Alternatives considered

- **Performance-only positioning:** rejected because it is easier to imitate and does not address ecosystem trust or operational usability.
- **Promise universal mod compatibility:** rejected because loader APIs and mod callback assumptions differ, and loading does not imply concurrency safety.
- **Use opaque adaptive/ML decisions:** rejected for initial dispatch because correctness and reproducibility require explainable eligibility and policy.
