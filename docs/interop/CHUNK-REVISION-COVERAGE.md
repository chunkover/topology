# Chunk revision coverage contract

**Status:** The revision model is present, but the only implemented capture and validation provider is the exact block-state ID snapshot used by the read-only `/topology analyze-chunk` command. No mutating workload is eligible.

## Why coverage is explicit

A computation result is valid only while every piece of source state it read remains valid. A chunk load generation alone detects unload/reload; it does not detect edits within the same loaded chunk. A block-state snapshot detects changes to block-state IDs, but cannot be treated as a proxy for every other game-data domain.

A workload must declare all revision components it depends on. The commit gate rejects it unless its revision token explicitly covers every requested component. Component names are requirements, not claims that a capture hook already exists.

## Coverage matrix

| Component | Current capture | Current revalidation | Eligible today |
|---|---|---|---|
| `BLOCK_STATES` | Full chunk block-state ID array on server thread | Exact full-array comparison on server thread | Read-only block-state summary only |
| `BLOCK_ENTITIES` | Fabric adapter captures the union of live and pending positions, bracketed by the tracked chunk lifecycle epoch. Live entries use JVM object identity; pending entries use a deep-copied persisted NBT value. It never invokes live Block Entity serialization hooks. | `matchesTracked` checks the current epoch before and after recapturing membership on the server thread. Explicit `setChanged()` calls advance the epoch, but unmarked field writes and transient state are not observed. | No |
| `FLUIDS` | None | None | No |
| `BIOMES` | None | None | No |
| `LIGHTING` | None | None | No |
| `SCHEDULED_TICKS` | None | None | No |
| `ENTITIES` | None | None | No |
| `MOD_OWNED_STATE` | None | None | No |

The current block-state capture uses the Minecraft chunk's block-state access path and copies primitive raw IDs. It does not retain a live chunk reference in native code.

## Composite revision tokens and trusted providers

`CompositeChunkRevision` groups trusted revision providers with zero or more supplemental invalidation predicates. The provider contract (`ChunkRevisionProvider`) is sealed and module-internal, so external callers cannot implement a provider that claims arbitrary component coverage. The only implementation today is `BlockStateRevisionProvider`, which delegates to the exact `ChunkSnapshotRevision` generation and full-array comparison.

The commit protocol evaluates supplemental predicates before its final block-state snapshot and generation check, then validates the trusted providers against that post-callback snapshot. This ordering means a guard that accidentally changes block states cannot make an earlier snapshot appear current; a false predicate rejects publication as `STALE`, and a thrown exception aborts the attempt without running the operation. Guards are still required to be short, synchronous, and read-only: the final snapshot does not validate arbitrary non-block-state mutations performed by a callback.

Coverage is derived from the components reported by trusted providers. Supplemental predicates cannot add components, satisfy `BLOCK_ENTITIES`, or make an unsupported workload eligible. This is now a provider-based composition boundary, but it is not yet a multi-domain revision bundle: only block states have a concrete provider. A future provider must pair an immutable typed token with audited write coverage, deterministic owner-thread revalidation, and mutation-path tests before it can contribute coverage.

## Block-entity lifecycle audit (Minecraft 26.4 / Fabric API 0.169.3+26.4)

The pinned Fabric API source provides `ServerBlockEntityEvents.BLOCK_ENTITY_LOAD` and `BLOCK_ENTITY_UNLOAD`. The event interface explicitly says load fires after the entity is in the level but its data may not yet be loaded; unload fires while it is still present. In the Fabric implementation, the server `LevelChunk` mixin fires load after a changed map insertion and unload around replacement/removal paths. The lifecycle implementation also emits unload notifications for block entities remaining in chunks during chunk and level unload.

Topology subscribes to these events and advances a per-chunk lifecycle epoch for tracked chunks. The tracker starts when the chunk-load event is observed and is removed on chunk/level unload. `FabricBlockEntityMembershipAdapter` now enumerates `ChunkAccess.getBlockEntitiesPos()`, which includes both instantiated and pending positions. It does not call `LevelChunk.getBlockEntity()` because that would promote pending data while observing it. Live entries are compared by strict object identity; pending entries are compared using a deep copy of their existing `CompoundTag`. The adapter deliberately does not call live Block Entity save/serialization hooks: those hooks are overridable by MODs and are not safe to invoke as passive observation. It exposes `captureTracked` and `matchesTracked`, which read the per-chunk epoch tracker themselves and reject untracked chunks or epoch changes around capture/revalidation. Both operations require the server thread. A Fabric Mixin also observes `BlockEntity.setChanged()` and advances the same invalidation epoch for server-side entities in tracked chunks. This conservatively rejects snapshots after explicit dirty marks.

**This is not `BLOCK_ENTITIES` coverage.** The adapter covers membership representation and conservative lifecycle invalidation only. Its tracked token can be supplied as an additional predicate to the owner-thread commit protocol, and a GameTest verifies that a dirty-marked chest rejects publication. The predicate is only a supplemental invalidation guard: it cannot satisfy a required component or promote `BLOCK_ENTITIES` coverage. If a workload declares `BLOCK_ENTITIES` as required, the generic gate returns `INSUFFICIENT_REVISION` before evaluating the predicate. It does not detect internal data changes to instantiated BlockEntity objects unless the implementation explicitly calls `setChanged()`; even then, only invalidation is observed, not the changed content. The event API does not report internal NBT/data mutations. The membership/dirty-mark check is not a `BLOCK_ENTITIES` revision component and is not accepted by the generic workload commit gate. Fabric's own attachment API documentation requires mutable BlockEntity attachments to call `BlockEntity.setChanged()` so persistence/update behavior occurs; that convention is useful evidence for future hooks, but it does not prove every third-party BlockEntity implementation obeys it. Topology now intercepts `setChanged` as a conservative invalidation hint. Live instances are represented by identity rather than serialized data, so no MOD-defined save hook is executed during revision capture; this does not mark `BLOCK_ENTITIES` as supported. A MOD that mutates fields without calling `setChanged()` remains undetected by this hook.

Pinned upstream implementation sources:
- [ServerBlockEntityEvents.java](https://github.com/FabricMC/fabric-api/blob/013e6114992cf78077009dda3988b3c56a1a44b8/fabric-lifecycle-events-v1/src/main/java/net/fabricmc/fabric/api/event/lifecycle/v1/ServerBlockEntityEvents.java)
- [Server LevelChunkMixin.java](https://github.com/FabricMC/fabric-api/blob/013e6114992cf78077009dda3988b3c56a1a44b8/fabric-lifecycle-events-v1/src/main/java/net/fabricmc/fabric/mixin/event/lifecycle/server/LevelChunkMixin.java)
- [LifecycleEventsImpl.java](https://github.com/FabricMC/fabric-api/blob/013e6114992cf78077009dda3988b3c56a1a44b8/fabric-lifecycle-events-v1/src/main/java/net/fabricmc/fabric/impl/event/lifecycle/LifecycleEventsImpl.java)
- [AttachmentTarget.java](https://github.com/FabricMC/fabric-api/blob/013e6114992cf78077009dda3988b3c56a1a44b8/fabric-data-attachment-api-v1/src/main/java/net/fabricmc/fabric/api/attachment/v1/AttachmentTarget.java)

## Dirty-mark hook scope

The Mixin injects at the head of `BlockEntity.setChanged()` and advances the tracked chunk epoch only when the block entity belongs to a server level and its chunk is currently tracked. Client-side calls and untracked chunks are ignored. The hook may produce safe false positives when `setChanged()` is called without a meaningful persisted-data change. It cannot detect direct field writes, mutations to external objects, or code paths that omit `setChanged()`. It also does not provide a stable serialized snapshot of a live BlockEntity. Consequently, this hook is an invalidation optimization only and does not increase revision coverage.

## Mutation-hook policy

Chunk load/unload lifecycle events are not mutation notifications. They cannot establish that every block, block entity, fluid, biome, light, scheduled-tick, entity, or mod-owned write has been observed.

Likewise, a generic event listener is not sufficient evidence of complete coverage unless all relevant mutation paths are enumerated and tested for the exact Minecraft version and supported mod surface. Direct writes, internal bulk operations, deserialization, generation, lighting updates, and third-party code may use different paths.

Before marking a component as captured, its adapter must provide:

1. **Capture:** an owner-thread snapshot or monotonic revision source with a documented data model.
2. **Write coverage:** an inventory of every supported mutation path that can change that component.
3. **Invalidation:** every relevant write must advance/invalidate the component revision, including bulk and lifecycle paths.
4. **Revalidation:** a deterministic owner-thread check against the submitted revision.
5. **Tests:** fixtures for each mutation path, including no-op writes, bulk updates, unload/reload, and interactions with other components.
6. **Compatibility scope:** explicit Minecraft, loader, API, and mod-compatibility limits. Unknown MOD-owned writes remain unsupported.

A component is not promoted merely because a public event exists or because a small set of tests passes.

## Block-state mutation-path audit (Minecraft 26.4)

The 26.4 mappings expose LevelChunk#setBlockState(BlockPos, BlockState, int) as the normal loaded-chunk mutation entry point. Instrumenting this method would observe the ordinary world/chunk API path, but it is not by itself a complete block-state write barrier.

The section storage is separately mutable: LevelChunk owns an array of section objects, and section-level palette mutation is a lower-level operation. Chunk construction, generation, packet replacement, deserialization, section replacement, and MOD code that retains or directly mutates section storage must be considered independently. A callback attached only to LevelChunk#setBlockState cannot prove that those paths all pass through it. A section-level callback also lacks an intrinsic, trustworthy owning ServerLevel/chunk identity unless Topology adds and validates an explicit ownership association; section objects can be replaced during chunk lifecycle operations.

**Decision:** no block-state epoch is currently accepted as a replacement for exact snapshot comparison. The current region validator retains its final owner-thread exact comparison. A future epoch optimization must first establish a complete, version-pinned mutation inventory for the supported Fabric/Minecraft surface, including normal writes, bulk writes, section replacement, packet/load/generation paths, and direct section mutation. It must then prove that every changed section is associated with the correct currently loaded chunk and that lifecycle replacement cannot reuse an old epoch. Until those conditions and regression tests exist, an observed mutation counter is only an invalidation hint and cannot authorize skipping the exact comparison.

This decision intentionally favors correctness over reducing the final validation cost. The current /topology analyze-region command is manual and read-only; it is not an automatic tick-path workload.

## Observed block-state mutation hint (Minecraft 26.4)

Topology now instruments the pinned `LevelChunk#setBlockState(BlockPos, BlockState, int)` method and advances a per-loaded-chunk observed mutation epoch after each return. The hook is registered through an explicit `LevelChunk` Mixin target and supports both named and intermediary descriptors. It is a conservative invalidation hint: it may advance on a no-op call, and it does not observe direct `LevelChunkSection` palette writes, section-array replacement, deserialization, generation paths that bypass this method, or arbitrary MOD-owned mutation paths.

Region capture records the observed epoch before and after copying each chunk. A changed epoch during capture rejects that capture. Deferred owner-thread preflight compares the captured epoch and can reject known-mutated chunks before the final region scan. **An unchanged epoch never authorizes skipping exact block-state comparison.** The final all-contributor exact comparison remains mandatory and is still the authoritative `BLOCK_STATES` validation. This optimization therefore improves early stale-result rejection, not the cost of validating an unchanged result.

The epoch tracker is maintained independently of native-runtime initialization, follows chunk and dimension load/unload lifetimes, and performs only synchronized scalar bookkeeping from the injected hook. It does not read Minecraft state and does not promote revision coverage.

## Workload eligibility

A workload descriptor must declare its complete dependency set. The current `ChunkRevisionCoverage.BLOCK_STATES_ONLY` token satisfies only `BLOCK_STATES`. A request that includes any other component returns `INSUFFICIENT_REVISION` before snapshot recapture or publication.

For example, a future fluid simulation that reads block states and fluid state must require both `BLOCK_STATES` and `FLUIDS`; it must not infer fluid validity from block-state equality. A workload that reads block entities must require `BLOCK_ENTITIES` even if most block entities happen to remain unchanged in ordinary test fixtures.

## Commit boundary

Validation and the short application action execute synchronously on the designated Minecraft owner thread. The protocol rejects recursive entry into the same commit gate, including re-entry from revision callbacks or the publication action. This prevents nested gate windows, but it cannot prevent arbitrary direct world mutation or callbacks into unrelated APIs; callers must still keep validation callbacks and the action short, synchronous, non-yielding, and non-mutating until publication is complete. Native workers receive detached immutable data only.

The current Fabric command is read-only. The coverage model does not authorize any world mutation, and it does not claim complete MOD compatibility or universal mutation interception.


## Persistence and update-path audit (Minecraft 26.4)

The 26.4 persistence API uses `ValueOutput` / `ValueInput` rather than exposing a raw mutable NBT object to `saveAdditional` / `loadAdditional`. The public `saveWithoutMetadata(HolderLookup.Provider)` API returns a `CompoundTag`, but that does not make it a passive field read: it serializes the live instance through the BlockEntity save hooks and component serialization path. In particular, `saveAdditional(ValueOutput)` is overridable by every MOD BlockEntity implementation. Calling it from a revision capture would execute third-party code at an observation boundary, where arbitrary side effects, expensive work, exceptions, registry-dependent encoding, or omitted transient fields cannot be ruled out. A successful serialization also describes only the data that implementation chooses to persist; it is not proof of complete runtime-state coverage.

Update synchronization is a separate contract. Implementations may customize `getUpdateTag` / update-packet behavior, and those payloads are not guaranteed to be a canonical or complete representation of all state read by a workload. The `setChanged()` hook marks persistence dirty state but is not a universal write barrier: direct field writes, external mutable objects, and MOD paths that omit the call remain possible.

**Decision:** Topology will not invoke generic BlockEntity save/update serialization as part of revision capture. The Fabric adapter uses live object identity plus explicit dirty-mark/lifecycle invalidation, and copies only already-persisted pending NBT. No `PERSISTED_BLOCK_ENTITY_DATA` or `BLOCK_ENTITIES` coverage is introduced by this audit. A future workload may define a dedicated serializer only after its concrete BlockEntity types, registry context, side-effect behavior, persisted-field completeness, and update/mutation paths have been audited and tested. That scoped serializer must not be generalized to arbitrary MOD BlockEntities.


## Composite provider gate regression tests

`OwnerThreadCommitProtocolTest` covers the composite path's eligibility and failure boundaries: unsupported required components are rejected before generation/snapshot reads or supplemental callbacks; the first false supplemental guard short-circuits later guards; and a thrown guard exception releases the non-reentrant gate so a later independent commit can proceed. These tests protect the distinction between revision composition and actual component coverage. The commit-protocol suite also verifies that supplemental guards run before the final block-state snapshot, that an accidental block-state mutation by a guard is detected, and that a failed guard avoids the snapshot read entirely.

## Cross-component invalidation regression tests

`BlockEntityRevisionInvalidationTest` exercises the lifecycle epoch tracker together with membership revisions. It verifies that an observed `setChanged()` notification invalidates a previously captured membership token even when the live object identity is unchanged; replacement and unload/reload also invalidate the old token. A separate negative test mutates a field on the same live object without issuing a dirty mark and confirms that identity-only membership comparison still accepts the old token. Fabric GameTests additionally exercise a real chest dirty mark and verify that the additional owner-thread commit predicate rejects publication. This is an intentional regression test for the known blind spot, not evidence that arbitrary internal state is safe to read concurrently.

These are JVM-level contract tests. They do not instantiate Minecraft's vanilla BlockEntity implementations or execute third-party MOD persistence hooks; those runtime fixtures remain outstanding.
