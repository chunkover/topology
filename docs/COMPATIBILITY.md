# Compatibility strategy

## Compatibility is a staged objective

Topology is intended to become a mod loader, but compatibility is not automatic. A mod loading successfully does not mean it is safe to execute its callbacks concurrently. Compatibility is a product requirement alongside safety, determinism, observability, and reliability; see [Product principles](PRODUCT-PRINCIPLES.md).

## First-party API

The first-party API should expose lifecycle, registries/hooks as supported by the selected Minecraft integration, configuration, diagnostics, and explicit task submission contracts. API design should distinguish:
- main-thread-affine callbacks;
- read-only background work;
- result application on a designated thread;
- owned-partition tasks with validated access.

Mods must not be encouraged to mark arbitrary existing callbacks as parallel-safe. APIs should make thread affinity, ownership, cancellation, and result-application rules explicit, with safe defaults and actionable diagnostics.

## Existing ecosystems

Potential compatibility targets, in a staged order, are:
1. Fabric Loader / selected Fabric API surfaces.
2. Quilt APIs where they provide meaningful distinct coverage.
3. NeoForge.
4. Forge.

The first concrete development target is Minecraft 26.4 with Fabric Loader 0.20.1 and Fabric API 0.169.3+26.4, using Mojang's unobfuscated names. The initial Fabric adapter is server-side lifecycle-only (the same server event surface is used by dedicated and integrated servers): it forwards server-level and chunk load/unload notifications into Topology's lifecycle registry. It does not yet load arbitrary Fabric mods, provide Fabric API compatibility, hook client events, or make legacy callbacks parallel-safe. Quilt, NeoForge, and Forge remain future investigations. Compatibility may be implemented through adapters, remapping, or loader integration; it must not rely on pretending that different loader APIs are identical.

## Current development matrix

| Component | Initial target | Current integration level |
|---|---|---|
| Minecraft | 26.4 | Version-specific compilation target |
| Java | 25+ | Build/runtime baseline |
| Fabric Loader | 0.20.1 | Mod entrypoint dependency |
| Fabric API | 0.169.3+26.4 | Server lifecycle and chunk events |
| Environment | Server-side event surface (dedicated/integrated server); live launch not yet tested | Lifecycle forwarding only; no parallel game-state access |

This matrix is a development target, not a stable compatibility promise. Client-only hooks have not been implemented. Integrated-server execution is expected to use the same server event surface, but has not yet been launch-tested.

## Compatibility levels

Every adapter and published compatibility entry should state the highest level actually verified:

- **Not supported:** no loading guarantee.
- **Loads:** metadata and entrypoint loading works for a defined subset.
- **API compatible:** documented API surfaces pass versioned conformance tests.
- **Behavior compatible:** tested mod behavior is preserved for a stated Minecraft/loader/mod matrix and workload.
- **Parallel-safe integration:** only named callbacks or APIs have validated ownership, dependency, thread-affinity, cancellation, and commit contracts.

These levels are cumulative only where explicitly tested; they must not be conflated. In particular, successful loading does not imply behavior compatibility, and behavior compatibility does not imply parallel safety. Publish known limitations and tested combinations rather than a single vague compatibility percentage.

## Conformance and diagnostics

Build automated fixtures for each supported loader/API surface. A compatibility report should identify the exact Minecraft, Java, loader, API, and mod versions; the tested compatibility level; passed/failed capabilities; and known limitations. Diagnostics should identify unsupported hooks or unsafe execution requests before runtime where possible. Do not silently promote a mod to a higher compatibility level based on runtime profiling.

## Version policy

Minecraft versions, Java baselines, mappings, loader versions, and API versions form a compatibility matrix. Do not claim broad compatibility based on one successful launch. Pin and test each supported combination. Internal Minecraft changes should be isolated behind version-specific adapters.

## Licensing and upstream work

Respect upstream licenses, attribution, trademarks, and compatibility project policies. Prefer documented extension points and upstream collaboration over copying implementation code. Maintain a clear inventory of third-party dependencies and notices.
