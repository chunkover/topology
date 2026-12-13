# Compatibility strategy

## Compatibility is a staged objective

Topology is intended to become a mod loader, but compatibility is not automatic. A mod loading successfully does not mean it is safe to execute its callbacks concurrently.

## First-party API

The first-party API should expose lifecycle, registries/hooks as supported by the selected Minecraft integration, configuration, diagnostics, and explicit task submission contracts. API design should distinguish:
- main-thread-affine callbacks;
- read-only background work;
- result application on a designated thread;
- owned-partition tasks with validated access.

Mods must not be encouraged to mark arbitrary existing callbacks as parallel-safe.

## Existing ecosystems

Potential compatibility targets, in a staged order, are:
1. Fabric Loader / selected Fabric API surfaces.
2. Quilt APIs where they provide meaningful distinct coverage.
3. NeoForge.
4. Forge.

This is a proposed investigation order, not a promise or a finalized commitment. The first concrete target should be selected after evaluating technical feasibility, ecosystem value, licensing, and maintenance burden. Compatibility may be implemented through adapters, remapping, or loader integration; it must not rely on pretending that different loader APIs are identical.

## Compatibility levels

Each adapter should publish an explicit level:
- **Not supported:** no loading guarantee.
- **Loads:** metadata and entrypoint loading works for a defined subset.
- **API compatible:** documented API surfaces pass conformance tests.
- **Behavior compatible:** tested mod behavior is preserved for a stated matrix.
- **Parallel-safe integration:** only specific callbacks or APIs have validated concurrent contracts.

These levels must not be conflated.

## Version policy

Minecraft versions, Java baselines, mappings, loader versions, and API versions form a compatibility matrix. Do not claim broad compatibility based on one successful launch. Pin and test each supported combination. Internal Minecraft changes should be isolated behind version-specific adapters.

## Licensing and upstream work

Respect upstream licenses, attribution, trademarks, and compatibility project policies. Prefer documented extension points and upstream collaboration over copying implementation code. Maintain a clear inventory of third-party dependencies and notices.
