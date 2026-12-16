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

The Modrinth-facing Fabric JAR is platform-neutral: it does not contain every OS/CPU binary. On first native initialization, Topology detects the host platform and resolves one Maven-classified artifact:

`dev.chunkover.topology:topology-native:0.1.0:<platform>`

The supported classifiers are `linux-x86_64`, `linux-aarch64`, `windows-x86_64`, `macos-aarch64`, and `macos-x86_64`. The default repository is Maven Central; a compatible HTTPS repository can be selected with `-Dtopology.native.repository=<repository-url>`.

The resolver constructs the standard Maven artifact path, downloads only the matching platform JAR, verifies its SHA-256 sidecar, extracts the expected native library entry, and caches the result under the instance game directory. Downloads have bounded size and connection/read timeouts. Users do not need Rust or Cargo. For local development, `-Dtopology.native.library=/absolute/path/to/library` overrides repository resolution.

The `:native-distribution` Gradle module packages a built native library as a platform-classified Maven artifact. Publish with `gradle :native-distribution:publish` and the properties `topologyNativeVersion`, `nativeClassifier`, `nativeLibraryFile`, and `topologyNativeRepositoryUrl`; optional repository credentials use `topologyNativeRepositoryUsername` and `topologyNativeRepositoryPassword`.

The `Native ABI Maven Distribution` workflow builds the five supported platform artifacts when a `native-v*` tag is pushed. If the repository variable `TOPOLOGY_MAVEN_REPOSITORY_URL` is configured, it also publishes the artifacts; credentials are read from `TOPOLOGY_MAVEN_REPOSITORY_USERNAME` and `TOPOLOGY_MAVEN_REPOSITORY_PASSWORD` secrets. Without a configured repository URL, it only uploads the built binaries as temporary workflow artifacts.

The native Maven artifact must be published to the configured repository before automatic runtime resolution can work for end users. The current resolver pins native ABI artifact version `0.1.0`; changing the native ABI release version requires updating that resolver constant and publishing the matching classifier artifacts.
 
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
