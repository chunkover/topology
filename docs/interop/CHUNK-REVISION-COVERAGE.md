# Chunk revision coverage contract

**Status:** The revision model is present, but the only implemented capture and validation provider is the exact block-state ID snapshot used by the read-only `/topology analyze-chunk` command. No mutating workload is eligible.

## Why coverage is explicit

A computation result is valid only while every piece of source state it read remains valid. A chunk load generation alone detects unload/reload; it does not detect edits within the same loaded chunk. A block-state snapshot detects changes to block-state IDs, but cannot be treated as a proxy for every other game-data domain.

A workload must declare all revision components it depends on. The commit gate rejects it unless its revision token explicitly covers every requested component. Component names are requirements, not claims that a capture hook already exists.

## Coverage matrix

| Component | Current capture | Current revalidation | Eligible today |
|---|---|---|---|
| `BLOCK_STATES` | Full chunk block-state ID array on server thread | Exact full-array comparison on server thread | Read-only block-state summary only |
| `BLOCK_ENTITIES` | None | None | No |
| `FLUIDS` | None | None | No |
| `BIOMES` | None | None | No |
| `LIGHTING` | None | None | No |
| `SCHEDULED_TICKS` | None | None | No |
| `ENTITIES` | None | None | No |
| `MOD_OWNED_STATE` | None | None | No |

The current block-state capture uses the Minecraft chunk's block-state access path and copies primitive raw IDs. It does not retain a live chunk reference in native code.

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

## Workload eligibility

A workload descriptor must declare its complete dependency set. The current `ChunkRevisionCoverage.BLOCK_STATES_ONLY` token satisfies only `BLOCK_STATES`. A request that includes any other component returns `INSUFFICIENT_REVISION` before snapshot recapture or publication.

For example, a future fluid simulation that reads block states and fluid state must require both `BLOCK_STATES` and `FLUIDS`; it must not infer fluid validity from block-state equality. A workload that reads block entities must require `BLOCK_ENTITIES` even if most block entities happen to remain unchanged in ordinary test fixtures.

## Commit boundary

Validation and the short application action execute synchronously on the designated Minecraft owner thread. The action must not yield, schedule a later mutation, or permit reentrant changes between validation and application. Native workers receive detached immutable data only.

The current Fabric command is read-only. The coverage model does not authorize any world mutation, and it does not claim complete MOD compatibility or universal mutation interception.
