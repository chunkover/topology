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

The primary Modrinth Fabric JAR is platform-neutral. Rust `cdylib` binaries are packaged separately by OS/CPU and downloaded only for the current host. Cargo is required only for development and CI; end users do not install Rust.

The runtime resolver consumes a release-generated properties manifest. Each platform entry pins a direct HTTPS artifact URL, SHA-512, archive filename, and exact library entry; the manifest also pins the native runtime version and ABI version. The resolver never queries the Modrinth API. It verifies the archive, extracts the expected library, and caches it under the instance game directory. A manifest URL can be supplied with `-Dtopology.native.manifest=<HTTPS URL>`; a release build is expected to embed the generated manifest. Local native development can continue to use `-Dtopology.native.library=/absolute/path/to/library`.

**Distribution policy constraint:** Modrinth's Additional Files guidance limits additional files to designated cases such as source/Javadoc JARs and configuration templates. Arbitrary native runtime archives are not explicitly permitted, so this repository does not mislabel them or automate supplementary-file publication. The CDN/provider decision remains gated on a policy-compliant Modrinth distribution arrangement. The resolver itself is provider-neutral and accepts direct HTTPS URLs.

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
