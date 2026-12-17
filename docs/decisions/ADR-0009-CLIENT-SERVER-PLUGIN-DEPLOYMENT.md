# ADR-0009 — Client, server, and plugin deployment model

- **Status:** Accepted; initial Fabric client/server lifecycle and shared native-binding lease implementation is in progress and not yet live-launch validated.
- **Date:** 2026-12-17

## Context

Topology must be useful when installed on a client without a Topology server installation, on a dedicated server without a Topology client installation, and when both ends have Topology. The same project should also support the Minecraft mod ecosystem and the server-plugin ecosystem without pretending their lifecycle and compatibility APIs are interchangeable.

The current implementation is a Fabric-first, server-side prototype. Its entrypoint registers server lifecycle hooks; the current workloads are read-only server chunk/region summaries. The Fabric metadata's `environment: "*"` only allows the mod to load in either environment. It does not prove that client-only execution is implemented.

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

- **Fabric Mod:** first supported mod adapter; it must eventually implement client and server lifecycle separately.
- **Paper Plugin:** a separate server adapter with its own plugin lifecycle and supported Paper/Minecraft matrix. It must reuse the platform-neutral workload/runtime contracts rather than depend on Fabric classes.
- **Other mod loaders:** future adapters (for example, NeoForge) are separate compatibility projects, not implicit support.
- A Fabric client plus Paper server is a valid future mixed deployment. The client adapter and Paper plugin must not both claim authority over the same server workload.

A common artifact or adapter is not assumed where the host ecosystems have different packaging, classloading, event ordering, or APIs.

### Current implementation boundary

The existing `WorkloadDescriptor` records a logical execution domain, defaulting to `SERVER_AUTHORITATIVE` for backward compatibility. `WorkloadRegistry.snapshot(domain)` and `definitionsSnapshot(domain)` provide side-scoped discovery. The Fabric client adapter now has its own bounded JVM workload runtime, callback registration API, client-tick pump, and owner-thread publication path for explicitly submitted MOD workloads. The Fabric client and server each acquire an independent native runtime handle through a process-scoped `SharedNativeRuntimePool`; the shared FFM library binding remains loaded until the final side lease is released. Registries, runtime handles, world IDs, workload queues, owner-thread gates, and authority remain separate. This currently shares the native library binding lifetime, not a single Rayon scheduler or workload session. The client runtime does not yet route its workloads through native scheduling or provide built-in vanilla client workloads. Live client-only, dedicated-server, and integrated-singleplayer launch validation remains outstanding. There is no Paper adapter, remote protocol, or end-to-end mixed client/server support.

## Consequences

- New workload APIs must declare their logical owner instead of inferring it from the physical process.
- Client-only and server-only support can be developed and tested independently.
- The Fabric server prototype remains honest about its current scope.
- Paper support requires a dedicated module and integration tests; a Fabric entrypoint cannot serve as a Paper plugin.
- Modrinth environment metadata must describe verified behavior, not merely the fact that the JAR can be loaded by Fabric in either environment.

## Acceptance criteria before advertising support

- Client-only Fabric instance starts, initializes client services, and runs a client-local workload without a server runtime.
- Dedicated Fabric server starts and runs a server-authoritative workload without client classes or a client installation.
- Integrated single-player starts both logical domains without duplicate native initialization, cross-domain registry leakage, or premature shutdown.
- Fabric client + dedicated Fabric server installation demonstrates independent execution and server authority.
- Paper server plugin starts and shuts down cleanly on its declared Paper matrix, without loading Fabric classes.
- Mixed Fabric client + Paper server is tested if advertised.
- Unsupported or unsafe workloads fail closed and retain their original game-thread behavior.

