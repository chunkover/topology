# Fabric 26.4 integration

## Target matrix

| Component | Version |
|---|---|
| Minecraft: Java Edition | 26.4 |
| Java | 25 or newer |
| Fabric Loader | 0.20.1 |
| Fabric API | 0.169.3+26.4 |
| Fabric Loom | 1.19.7 |
| Gradle | 9.8.1 (CI) |
| Minecraft names | Official unobfuscated names; no mappings dependency |

Minecraft 26.x is unobfuscated. The module therefore uses Loom's non-remapping plugin ID, `net.fabricmc.fabric-loom`, and ordinary `implementation` dependencies rather than the older remapping configuration.

## Events currently connected

`TopologyFabricEntrypoint` registers:

- `ServerLevelEvents.LOAD`: creates the server's Topology lifecycle scope and registers the level as a Dimension.
- `ServerChunkEvents.CHUNK_LOAD`: registers signed chunk coordinates in that Dimension.
- `ServerChunkEvents.CHUNK_UNLOAD`: unregisters the chunk coordinates.
- `ServerLevelEvents.UNLOAD`: drains tracked chunk coordinates, then unloads the Dimension.
- `ServerLifecycleEvents.SERVER_STOPPED`: closes the remaining lifecycle coordinator and native runtime.

A single `MinecraftServer` maps to one Topology Runtime and one synthetic World ID (`minecraft-server`). The level's resource-key identifier is used as the Dimension ID. Chunk identity is the signed pair `(x, z)`.

## Native runtime distribution

The Modrinth-facing Fabric JAR is platform-neutral: it does not contain every OS/CPU binary. On first native initialization, Topology detects the host platform and downloads only its matching ABI asset from the pinned `native-v0.1.0` GitHub Release in the official `chunkover/topology` repository.

The download path:

1. Fetches the small `SHA256SUMS` manifest over HTTPS.
2. Caches that manifest under the instance game directory.
3. Downloads only the matching native library, with bounded size and connection/read timeouts.
4. Verifies the library's SHA-256 before making it available to FFM.
5. Atomically moves the verified file into the native cache and reuses it on later launches.

The download is logged on first use and is disclosed in the mod metadata. Users do not need Rust or Cargo. For local development, `-Dtopology.native.library=/absolute/path/to/library` overrides the download.

The initial release matrix is limited to Linux x86_64, Windows x86_64, and macOS ARM64. Linux ARM64, Windows ARM64, macOS x86_64, and musl-specific Linux builds are not yet supported. Do not advertise these as supported until CI builds and runtime tests cover them.

The `Native ABI Release` workflow builds platform assets and publishes them with `SHA256SUMS`. The pinned `native-v0.1.0` release still needs to be created before the automatic download path can work for end users.

## Native access and FFM

On Java 25, the current classpath-based FFM setup requires:

```text
--enable-native-access=ALL-UNNAMED
```

The optional worker count can be set with:

```text
-Dtopology.worker-count=4
```

If the native ABI cannot be downloaded, verified, or loaded, Topology logs the reason and disables native integration for that process. Minecraft itself is not intentionally prevented from starting.

## What this does not do

This is lifecycle and derived-data integration, not general Minecraft parallelization:

- It does not schedule chunk ticking, entity ticking, block updates, redstone, fluids, or world generation on Rust workers.
- It does not change Minecraft's thread-affinity rules.
- It does not make existing Fabric mod callbacks parallel-safe.
- It does not provide general Fabric Loader or Fabric API compatibility for third-party mods.
- It does not yet add client-only lifecycle or rendering hooks.
- It does not yet include a live dedicated-server or integrated-server launch test.

## Validation

CI runs Rust formatting, tests and Clippy; builds the Linux native ABI for FFM integration tests; and runs Kotlin tests, Fabric compilation, GameTest source compilation, and JAR assembly. The Linux FFM integration path is validated in CI. Windows/macOS FFM load/call validation and an actual launched Minecraft server remain pending.
