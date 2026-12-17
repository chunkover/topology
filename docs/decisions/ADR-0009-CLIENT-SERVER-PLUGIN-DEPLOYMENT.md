# ADR-0009 — Client, server, and plugin deployment model

- **Status:** Accepted; Fabric client/server lifecycle and the first Paper 26.4 plugin adapter are implemented at source level. CI compilation and live-launch validation are tracked separately.
- **Date:** 2026-12-17

## Context

Topology must be useful when installed on a client without a Topology server installation, on a dedicated server without a Topology client installation, and when both ends have Topology. The same project should also support the Minecraft mod ecosystem and the server-plugin ecosystem without pretending their lifecycle and compatibility APIs are interchangeable.

The implementation is Fabric-first, with a separate Paper adapter now being introduced. The existing workloads are read-only chunk/region summaries; neither adapter should claim broad vanilla simulation acceleration.

## Decision

### Deployment modes are independent requirements

| Installation | Required behavior | Authority |
|---|---|---|
| Client-only | Initialize client services and execute only client-local eligible workloads. Do not claim to accelerate a remote server's authoritative simulation. | Local client |
| Server-only | Initialize server services and execute eligible authoritative workloads without requiring a client mod. | Logical server |
| Client + server | Both sides may execute their own eligible workloads. A client must never duplicate or override authoritative server work. | Server remains authoritative for world/game state |

These are product requirements, not current support claims. Each mode must have a dedicated integration test and a live launch validation before it is advertised as supported.

### Logical-side isolation

1. Every workload declares an execution domain: `CLIENT_LOCAL` or `SERVER_AUTHORITATIVE`.
2. Client-local workloads may read and publish only client-owned state through the client owner thread.
3. Server-authoritative workloads may read and publish only server-owned state through the server owner thread.
4. Integrated single-player has both logical sides in one physical JVM. They remain separate execution domains and registries; sharing a process does not merge authority or make state thread-safe.
5. The native library and scheduler may be process-scoped, but workload admission, lifecycle, ownership tokens, and publication remain side-scoped. Initialization/shutdown must be reference-counted or otherwise coordinated so one logical side cannot tear down resources still used by the other.
6. Remote client/server coordination is optional. Correctness and basic operation must not require the opposite side to have Topology installed.

### Mod and plugin adapters

- **Fabric Mod:** client and server lifecycle adapters are separate and use the platform-neutral loader contracts.
- **Paper Plugin:** a dedicated `:paper` module uses Paper's plugin lifecycle and world/chunk events. It must not load Fabric classes.
- **Other mod loaders:** future adapters (for example, NeoForge) are separate compatibility projects, not implicit support.
- A Fabric client plus Paper server is a valid future mixed deployment. The client adapter and Paper plugin must not both claim authority over the same server workload.

A common artifact or adapter is not assumed where the host ecosystems have different packaging, classloading, event ordering, or APIs.

### Current implementation boundary

The shared `:loader` module contains platform-neutral workload contracts, native FFM bindings, lifecycle coordination, and owner-thread execution primitives. Fabric client and server use independent native runtime handles through a process-scoped `SharedNativeRuntimePool`; their registries, world IDs, queues, owner-thread gates, and authority remain separate. This shares the native library binding lifetime, not a single Rayon scheduler or workload session.

The Fabric client has a bounded JVM workload runtime and an opt-in built-in native chunk-column summary path. That summary captures detached block-state IDs, executes through the native scheduler, validates the captured state again, and publishes on the client owner thread. It does not parallelize rendering, input, networking, or arbitrary vanilla client ticks.

The initial Paper adapter registers a Paper plugin entrypoint, tracks already-loaded and subsequent worlds/chunks, and maps their lifecycle into the shared native ABI. It currently requires an explicitly configured native library path through `-Dtopology.native.library` or `plugins/Topology/config.yml`. The Fabric release-manifest downloader is not yet shared with Paper, so the Paper adapter is a development integration, not an end-user-ready distribution. Paper's declared compile target is 26.4; the exact supported Paper build range and live launch matrix remain to be validated.

No remote protocol or end-to-end mixed client/server support exists. Live client-only, dedicated Fabric server, integrated-singleplayer, and Paper launch validation remain outstanding. Current chunk summaries are diagnostic/derived-data workloads, not evidence of broad gameplay acceleration.

## Consequences

- New workload APIs must declare their logical owner instead of inferring it from the physical process.
- Client-only and server-only support can be developed and tested independently.
- Fabric and Paper adapters remain separate and must not introduce host API dependencies into `:loader`.
- Paper packaging must bundle the platform-neutral loader classes and Kotlin runtime while keeping Paper API as a provided dependency.
- Native distribution must use verified artifacts and integrity checks; a runtime must not infer CDN URLs or query Modrinth APIs.

## Acceptance criteria before advertising support

- Client-only Fabric instance starts, initializes client services, and runs a client-local workload without a server runtime.
- Dedicated Fabric server starts and runs a server-authoritative workload without client classes or a client installation.
- Integrated single-player starts both logical domains without duplicate native initialization, cross-domain registry leakage, or premature shutdown.
- Fabric client + dedicated Fabric server installation demonstrates independent execution and server authority.
- Paper plugin starts and shuts down cleanly on its declared Paper matrix, without loading Fabric classes and without requiring users to install Cargo.
- Paper native artifact resolution is manifest-pinned and checksum-verified.
- Mixed Fabric client + Paper server is tested if advertised.
- Unsupported or unsafe workloads fail closed and retain their original game-thread behavior.
