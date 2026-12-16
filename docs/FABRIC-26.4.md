# Fabric 26.4 integration

## Target matrix

The first concrete Minecraft integration target is:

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

`TopologyFabricEntrypoint` registers the following Fabric API events:

- `ServerLevelEvents.LOAD`: creates the server's Topology lifecycle scope if necessary, then registers the level as a Dimension.
- `ServerChunkEvents.CHUNK_LOAD`: registers the signed chunk coordinates in that Dimension. Fabric 26.4 supplies an additional boolean event argument; Topology currently does not distinguish newly generated chunks from other chunk loads.
- `ServerChunkEvents.CHUNK_UNLOAD`: unregisters the chunk coordinates.
- `ServerLevelEvents.UNLOAD`: drains any remaining tracked chunk coordinates, then unloads the Dimension.
- `ServerLifecycleEvents.SERVER_STOPPED`: closes the remaining lifecycle coordinator and native runtime.

A single `MinecraftServer` instance maps to one Topology Runtime and one synthetic World ID (`minecraft-server`). The level's `ResourceKey.identifier()` string is used as the Dimension ID. Chunk identity is the signed pair `(x, z)`.

The adapter keeps only identifiers and coordinate sets. It does not retain `MinecraftServer`, `ServerLevel`, or `LevelChunk` references after event callbacks. No Minecraft object crosses the FFM boundary.

## Enabling the native runtime

The native library is not yet bundled into the mod. Set the absolute path to a locally built ABI library when launching Minecraft. The filename depends on the operating system:

| OS | Library filename |
|---|---|
| Linux | `libtopology_abi.so` |
| Windows | `topology_abi.dll` |
| macOS | `libtopology_abi.dylib` |

For example, on Linux:

```text
-Dtopology.native.library=/absolute/path/to/libtopology_abi.so
```

On Java 25, the current classpath-based FFM setup also requires:

```text
--enable-native-access=ALL-UNNAMED
```

The optional worker count can be set with:

```text
-Dtopology.worker-count=4
```

If `topology.native.library` is absent or native initialization fails, the adapter disables native integration for that process and logs the reason. It does not prevent Minecraft from starting. The default worker count reserves one logical processor where possible.

## Native build and release artifacts

The `Native ABI Release` workflow builds platform-specific assets and publishes them together with a `SHA256SUMS` manifest to a pinned GitHub Release. The mod downloads only the current host's asset; the platform binaries are not embedded in the Modrinth JAR. The initial release matrix covers Linux x86_64, Windows x86_64, and macOS ARM64. Additional architectures and libc variants must be added explicitly before being advertised as supported. FFM load/call integration tests currently run on Linux only; Windows/macOS runtime validation remains pending.

## What this does not do

This is lifecycle integration, not Minecraft parallelization:

- It does not schedule chunk ticking, entity ticking, block updates, redstone, fluids, or world generation on Rust workers.
- It does not change Minecraft's thread-affinity rules.
- It does not make existing Fabric mod callbacks parallel-safe.
- It does not provide general Fabric Loader or Fabric API compatibility for third-party mods.
- It does not yet add client-only lifecycle or rendering hooks.
- It does not yet include a live dedicated-server or integrated-server launch test.

The event adapter is compiled in CI. Rust tests and JVM-to-Rust FFM integration tests run in CI, but the full Minecraft event sequence still needs to be observed in a launched game/server before it can be called runtime-validated.

## Validation

CI currently runs:

```text
cargo fmt --all -- --check
cargo test --workspace --all-targets
cargo clippy --workspace --all-targets -- -D warnings
cargo build --release -p topology-abi
gradle test :fabric:compileKotlin :fabric:processResources :fabric:jar
```

The native-artifact matrix additionally builds and uploads the platform-specific ABI library on Ubuntu, Windows, and macOS. The Fabric compile verifies the selected 26.4 API signatures and the production mod artifact assembly path. Neither substitutes for a game launch or world-save integrity test.
