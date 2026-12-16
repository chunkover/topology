# Roadmap

This roadmap is directional. Milestones are gated by evidence and may be reordered. SIMD and GPU are explicit product capabilities, but they must follow working game-data adapters and reproducible benchmarks rather than being implemented as disconnected demos. The eight product principles are defined in [Product principles](PRODUCT-PRINCIPLES.md).

## Phase 0 — Specification and workspace bootstrap
- [x] Establish project mission, scope, and initial architecture.
- [x] Record technology choices and deferred decisions.
- [x] Define parallel-safety and compatibility principles.
- [x] Establish initial Kotlin/Java Gradle and Rust Cargo workspace skeletons.
- [x] Add CI workflows for Rust formatting/tests/Clippy and Kotlin tests.
- [x] Confirm CI passes for Rust formatting/tests/Clippy and Kotlin Gradle tests.
- [x] Adopt eight product principles and explicit non-promises.

## Phase 1 — JVM loader foundation
- [x] Select Java 25 as the initial JVM baseline for the Minecraft 26.x generation.
- [x] Select Minecraft 26.4, Mojang's unobfuscated names, and Fabric Loader/Fabric API as the first version-specific integration target.
- [x] Add a Fabric 26.4 server-side entrypoint for server-level and chunk lifecycle events; compile it in CI.
- [x] Add a declarative workload descriptor/registry with revision-coverage eligibility and deterministic-contract checks (metadata only; execution is not yet exposed).
- [x] Define typed workload definitions, snapshot-provider captures, and result-typed compute contracts with revision-coverage eligibility (interfaces only; provider affinity and snapshot immutability are not yet enforced).
- [x] Implement per-server MOD workload-definition registration, callback lifecycle, and `/topology workloads` diagnostics (metadata discovery only).
- [x] Add workload dependency declarations, deterministic prerequisite-first ordering, and parallelizable execution layers; missing dependencies and cycles fail closed.
- [x] Add a loader-independent ASM transformation registry/pipeline with deterministic priority ordering, class filters, registration lifecycle, failure context, and bytecode-level tests.
- [x] Bridge the ASM pipeline into Fabric's Mixin `preApply` lifecycle through an early-loaded config plugin, restricted to explicitly configured Mixin targets.
- [x] Register the first concrete allowlisted Minecraft transformation: inject a server-side `BlockEntity#setChanged` invalidation notification through ASM. The notification is conservative metadata only; it does not claim complete BlockEntity mutation coverage.
- [ ] Launch an unmodified client and dedicated server through the development environment.
- [ ] Build explicit compatibility-level conformance tests for the initial Fabric target.

## Phase 2 — Native boundary
- [x] Implement a minimal Rust native library and process-local runtime host.
- [x] Define experimental scalar ABI ownership, error, and shutdown contracts.
- [x] Implement the scalar C ABI in an isolated crate while keeping unsafe Rust forbidden in the core runtime.
- [x] Implement Java 25 FFM downcalls for ABI version, runtime creation, cancellation, and destruction.
- [x] Add Linux JVM↔Rust integration tests to CI.
- [x] Add experimental ABI v2 world/dimension/chunk lifecycle operations with opaque handles and explicit parent validation.
- [x] Forward Kotlin world/dimension/chunk lifecycle events through Java 25 FFM and exercise the path in Linux CI.
- [ ] Benchmark bridge overhead and batched calls.
- [x] Add a scalar/Rayon native chunk column-summary kernel and Rust-side reference tests.
- [x] Add experimental ABI v3 bounded bulk snapshot transfer and Java 25 FFM/Kotlin synthetic-data integration test.
- [x] Add experimental ABI v4 scheduler-backed chunk-summary operation using the persistent native Scheduler, chunk cancellation, and epoch-checked result publication.
- [x] Add experimental ABI v5 scheduler-backed multi-chunk region summaries, validating loaded native chunk contexts and linking cancellation to every contributing chunk lifecycle.

## Phase 3 — Scheduler, determinism, and observability foundation
- [x] Add deterministic dependency graph, bounded Rayon execution, access sets, conflict-aware scheduling, and dynamic ready queue.
- [x] Add capability-checked task contexts, cancellation, epochs, and lifecycle shutdown.
- [ ] Add configurable admission/backpressure.
- [x] Add initial bounded aggregate task metrics for scheduler task counts, active/peak concurrency, and execution durations.
- [x] Add a bounded dynamic-task lifecycle trace with dispatch-to-start queue-wait measurements.
- [x] Record prerequisite blocked/satisfied edges for dependency-wait diagnosis.
- [x] Add per-worker task execution counters, duration aggregates, and worker assignment to dynamic trace events.
- [x] Expose a bounded lifetime worker-utilization estimate with its measurement window.
- [ ] Add deterministic replay/trace support for scheduler decisions and dependency-edge origin explanations.
- [ ] Define per-kernel determinism classes and numeric equivalence policies.
- [ ] Add bounded metrics, trace retention, diagnostic export, and instrumentation-overhead benchmarks.
- [ ] Extend ownership enforcement to Minecraft state adapters and eliminate unsafe alternate aliases.
- [x] Add a bounded JVM-side detached workload coordinator with owner-thread capture/publication and revision revalidation.
- [x] Expose per-task JVM timing snapshots for owner-thread capture, executor queue wait, detached compute, completion-queue delay, and owner-thread completion handling.
- [x] Add session- and workload-level aggregate counters, active/peak concurrency, and duration summaries while bounding retained per-task samples.
- [x] Add cooperative per-owner-tick limits for completion draining and workload admission, with independent count caps; apply a conservative completion-drain preset to Fabric END_SERVER_TICK and document that a single callback/capture cannot be preempted.
- [x] Add deferred owner-thread workload validation that resumes across drain passes without retrying within the same tick; retain admission capacity until validation reaches a terminal state.
- [x] Add deterministic EWMA/hysteresis adaptive tick-pressure control for Fabric completion draining, bounded by minimum/maximum cooperative budgets.
- [ ] Add cross-session telemetry persistence/export, percentile histograms, and instrumentation-overhead benchmarks.
- [x] Connect the coordinator to Fabric END_SERVER_TICK and route the opt-in chunk-summary diagnostic through a typed workload definition and the existing scheduler-backed Rust ABI.
- [x] Add per-server registry-backed MOD definition registration and discovery (metadata only; no provider execution).
- [x] Add a dependency-aware workload execution state machine: only successful prerequisites release dependents; failure, stale results, and cancellation block dependent branches while independent branches remain runnable. Includes pending-work cancellation and terminal-state inspection for orderly session shutdown. This is a caller-driven state model, not automatic task submission.
- [x] Add an explicit dependency-aware JVM execution session that binds typed workload definitions through type-preserving closures, submits READY nodes to the bounded coordinator, and releases dependents only after owner-thread publication succeeds. Registry registration remains opt-in and metadata-only; the session requires explicit bindings.
- [x] Add a Fabric server-scoped executable workload factory event. Factories run on the owner thread, must return bindings matching registered metadata, are isolated transactionally, and feed one finite per-server dependency session pumped under the adaptive END_SERVER_TICK budget. This is an explicit MOD integration seam, not recurring scheduling or vanilla tick parallelization.
- [x] Add a bounded per-server FIFO workload-batch queue shared by the existing coordinator; cap pending batches and pump at most one batch per tick so queued work cannot multiply the cooperative tick budget.
- [x] Expose repeated owner-thread event-driven MOD submissions through `TopologyWorkloadExecutionEvents.submit(server, bindings)`, with explicit accepted/empty/saturated/closed outcomes. This permits recurring game-event-triggered batches while retaining finite per-batch dependency graphs; automatic discovery of arbitrary vanilla work remains unimplemented.
- [x] Route built-in `/topology analyze-chunk` requests through bounded one-binding execution sessions, defer snapshot capture until tick admission, and share the cooperative tick budget across MOD and diagnostic sessions.
- [x] Automatically enqueue loaded chunks for bounded read-only native column summaries; invalidate cached entries on observed block-state mutation and chunk/dimension unload, coalesce pending chunk keys, and publish only after owner-thread generation plus exact snapshot validation. Cache retention is bounded (512 entries); automatic admission is limited to one chunk per server tick.
- [x] Rework the native block-state column summary to scan contiguous X/Z planes in parallel vertical batches, then deterministically merge per-batch summaries; add cross-batch correctness coverage.
- [x] Add a bounded immutable native region snapshot, validating signed chunk membership, duplicate coordinates, consistent dimensions/Y ranges, deterministic ordering, and aggregate cell limits; compute independent chunk summaries concurrently.
- [x] Connect incremental Fabric region capture to the shared END_SERVER_TICK budget and add the opt-in `/topology analyze-region` workload. Transfer detached snapshots through ABI v5, schedule the native region kernel, and validate each contributing chunk across separate owner-thread completion passes before publication.
- [x] Add an incremental Fabric region-capture session with per-pump chunk/time allowances; it retains only coordinates and detached arrays, re-fetches already-loaded chunks without loading, and atomically revalidates all contributors. Integration with the global server tick budget, native FFM scheduling, and publication remains pending.
- [ ] Bind MOD-registered workload descriptors automatically to audited immutable snapshot providers, bounded native submission, cancellation propagation, and typed result publication.
- [ ] Evaluate Rayon for isolated data-parallel kernels.

## Phase 4 — Real Minecraft data and CPU baseline
- [ ] Launch and test Minecraft 26.4 dedicated and integrated servers; verify lifecycle ordering and clean shutdown.
- [x] Design bounded, immutable Chunk Snapshot API and JVM/native batch representation.
- [x] Implement opt-in `/topology analyze-chunk`: capture a real loaded chunk on the server thread and copy primitive block-state IDs through Java 25 FFM.
- [x] Dispatch snapshot compute from a bounded JVM executor into the persistent Rust Scheduler/Rayon pool; return the read-only result asynchronously to the server thread.
- [x] Add native chunk cancellation/epoch validation plus JVM load-generation validation to reject results after unload/reload.
- [x] Add a reusable owner-thread commit gate that validates generation and exact block-state snapshot before invoking a publication action; reject calls from non-owner threads.
- [x] Add workload-scoped revision component requirements and reject commit attempts whose captured revision does not cover every required state domain.
- [x] Audit Fabric 0.169.3+26.4 block-entity lifecycle event implementation and document its exact insertion/removal scope and gaps.
- [x] Track block-entity insertion/removal lifecycle epochs for currently loaded chunks; do not promote this to internal block-entity data coverage.
- [x] Add a JVM-side identity-based block-entity membership revision primitive with generation and exact-object comparison tests.
- [x] Add a Fabric block-entity membership adapter over live and pending positions; snapshot live object identity and pending packed NBT without promoting pending entries.
- [x] Wire block-entity membership capture/revalidation to tracked lifecycle-epoch reads; both operations are server-thread-only and reject missing or changed epochs. This remains a separate membership invalidation primitive, not generic commit-gate coverage or `BLOCK_ENTITIES` workload coverage.
- [x] Add a Fabric Mixin for server-side `BlockEntity.setChanged()` calls, advancing the tracked chunk invalidation epoch; explicitly treat it as a best-effort dirty-mark signal, not complete internal-data coverage.
- [x] Audit Minecraft 26.4 BlockEntity persistence/update APIs; reject generic live-instance serialization as a revision-capture mechanism because MOD-overridable save hooks are not proven side-effect-free or complete. Any future serializer must be workload- and type-scoped.
- [x] Add JVM-level regression tests for block-entity membership replacement, observed dirty-mark invalidation, unload/reload, and the direct-field-mutation blind spot.
- [ ] Add Minecraft runtime fixtures for vanilla and MOD block-entity NBT load/save behavior and verify actual Mixin/event ordering.
- [ ] Audit fluid-state mutation paths after the block-entity membership/content contract is established.
- [ ] Extend the gate into a world-state commit protocol with explicit mutation contracts and atomic owner-thread application, only after the required component coverage is demonstrated.
- [x] Add ABI integration coverage for scheduler-backed compute on a loaded chunk and rejection after unload.
- [x] Add unit tests for exact snapshot revision matching, generation mismatch, changed block-state IDs, length mismatch, owner-thread affinity, stale-action suppression, generation changes across snapshot reads, and commit failure propagation.
- [x] Add deterministic JVM publication-race tests for completion after unload and after unload/reload at identical coordinates; native scheduler cancellation remains separately covered by ABI tests.
- [x] Add an isolated Fabric Loom GameTest source set and real-server tests that place a vanilla stone block, capture its containing chunk through the production adapter, and verify the copied block-state ID and snapshot layout; place/remove a vanilla chest and verify the production Block Entity membership revision detects the membership change. CI compiles the GameTest source set; execution remains gated on an explicit local Minecraft EULA acceptance.
- [ ] Add a live Fabric server test of owner-thread revalidation and save/load lifecycle coverage.
- [ ] Establish reproducible Vanilla and Topology CPU-only benchmarks before optimization.
- [x] Add an initial bounded Rust-owned block-state snapshot type and deterministic parallel column-summary kernel; Fabric's opt-in command now exercises it with real chunk data.
- [ ] Select one hot, deterministic numeric kernel from profiling and add a scalar reference implementation.

## Phase 5 — Data-oriented memory and SIMD Engine
- [ ] Add reusable bounded native buffers and cache-aware traversal for the selected workload.
- [ ] Compare AoS and SoA layouts using workload-specific benchmarks; retain the measured winner.
- [ ] Add a SIMD kernel interface with scalar fallback and runtime CPU/OS feature dispatch.
- [ ] Implement the first architecture-specific optimized kernel (initial candidate: AVX2); add ARM NEON and wider-vector paths only when supported hardware and benchmarks justify them.
- [ ] Add scalar/SIMD equivalence, boundary, tail, alignment, overflow, and deterministic-output tests.
- [ ] Measure kernel-level and end-to-end gains; do not mark SIMD complete on microbenchmarks alone.

## Phase 6 — GPU Compute Backend
- [ ] Specify backend-neutral compute-kernel contracts, bounded buffers, cancellation, determinism, and device-loss behavior.
- [ ] Evaluate wgpu against direct Vulkan/DirectX 12/Metal options; select based on build footprint, platform coverage, driver behavior, and measured overhead.
- [ ] Implement a CPU backend first so every GPU kernel has a reference and fallback.
- [ ] Prototype GPU noise/density or voxel batch processing with explicit staging and transfer accounting.
- [ ] Add CPU/GPU equivalence tests, tolerances, stale-epoch rejection, cancellation, device-loss fallback, and memory-budget tests.
- [ ] Integrate one GPU kernel into a real chunk workload only if end-to-end measurements show a repeatable win.

## Phase 7 — Adaptive Execution Planner
- [ ] Define kernel capability descriptors: input shape, batch limits, determinism, required data, supported backends, and fallback.
- [ ] Implement explainable deterministic dispatch across scalar CPU, SIMD CPU, and GPU.
- [ ] Measure crossover thresholds including queueing, transfer, staging, dispatch, and commit costs.
- [ ] Collect per-kernel hardware/workload profiles and allow bounded profile-informed threshold tuning.
- [ ] Add planner decision traces and tests proving unsupported or stale paths cannot be selected.
- [ ] Preserve manual policy overrides and a CPU-only safe mode.

## Phase 8 — World, entity, client, and server maturation
- [ ] Specify region/partition ownership and cross-boundary interactions.
- [ ] Prototype region scheduling behind an opt-in flag.
- [ ] Validate entities, block entities, fluids, redstone, and mod callbacks separately.
- [ ] Add client frame-aware scheduling and dedicated-server tuning.
- [ ] Validate integrated-server resource arbitration.
- [ ] Expand only where correctness and measured benefit justify it.

## Phase 9 — Platform, reliability, and ecosystem maturation
- [ ] Add Windows/macOS FFM runtime validation and native library packaging/extraction.
- [ ] Evaluate NUMA-aware placement, cache locality, work-stealing policy, CPU affinity, and asynchronous I/O using representative large-server workloads.
- [ ] Define supported fault boundaries, safe fallback behavior, and actionable failure diagnostics.
- [ ] Add stress tests for shutdown, unload, cancellation, queue saturation, native errors, GPU device loss, and save/load integrity.
- [ ] Stabilize first-party API and document versioning/deprecation policy.
- [ ] Build example mods, API conformance suites, and published compatibility matrices.
- [ ] Add existing-loader adapters one at a time, with published compatibility levels.

## Release gates
No stable release until installation, upgrade, crash reporting, world-save integrity, supported version matrix, API stability policy, and compatibility limitations are documented and tested. No SIMD/GPU capability is considered supported until its fallback and correctness paths are validated in real workloads. Observability, determinism, and reliability claims must have corresponding tests and documented scopes.
