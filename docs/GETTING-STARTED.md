# Getting started (experimental prototype)

This guide builds the current Fabric integration for local experimentation. It is a developer prototype, not a ready-made performance mod: the only exposed in-game workload is a read-only chunk summary command. It does not parallelize normal Minecraft ticks or automatically speed up a world.

## Supported development target

| Component | Version |
|---|---|
| Minecraft: Java Edition | 26.4 |
| Java | 25 (JDK) |
| Fabric Loader | 0.20.1 or newer |
| Fabric API | 0.169.3+26.4 or newer |
| Fabric Language Kotlin | 1.14.4+kotlin.2.5.0 or newer |
| Gradle | 9.8.1 |
| Rust | Stable toolchain |

Use a Fabric instance matching the target matrix. This prototype is not compatible with arbitrary Minecraft versions or loaders.

## 1. Build the native runtime

From the repository root:

```sh
cargo build --release -p topology-abi
```

The library is written to `target/release`:

| OS | Native library |
|---|---|
| Linux | `target/release/libtopology_abi.so` |
| Windows | `target/release/topology_abi.dll` |
| macOS | `target/release/libtopology_abi.dylib` |

Use the absolute path to this file in the JVM property in step 4. The native library is not bundled in the mod JAR and is not automatically downloaded or extracted.

## 2. Build the Fabric mod

Install a Java 25 JDK and Gradle 9.8.1. Rust/Cargo is only needed when developing or changing the native runtime; it is not required to install or run the published mod. Then run:

```sh
gradle test :fabric:compileKotlin :fabric:processResources :fabric:compileGametestJava :fabric:processGametestResources :fabric:jar
```

The mod JAR is produced under `fabric/build/libs/`. Use the ordinary mod JAR (not a sources JAR) and place it in the `mods` directory of a dedicated test instance.

The build compiles the Fabric adapter and GameTest sources. It does not launch Minecraft or execute the GameTests in a live game. The GameTest server is deliberately not configured to auto-accept the Minecraft EULA.

## 2. Configure the Fabric instance

Use a separate test instance with:

- Minecraft 26.4
- Fabric Loader 0.20.1 or newer
- Fabric API 0.169.3+26.4 or newer
- Fabric Language Kotlin 1.14.4+kotlin.2.5.0 or newer
- The Topology mod JAR from step 2

Topology's mod metadata declares these dependencies. Install the matching Fabric API and Fabric Language Kotlin JARs in the same instance.

## 3. Configure JVM arguments

Add this to the instance's JVM arguments:

```text
--enable-native-access=ALL-UNNAMED
```

On first server-world initialization, Topology downloads only the native ABI matching the current OS/CPU from its pinned official GitHub Release, verifies it against the release SHA-256 manifest, and caches it under the instance game directory. Subsequent launches reuse the verified cached file. Internet access is needed only for the first download. No Cargo or manual native-library setup is required.

For local native development, `-Dtopology.native.library=/absolute/path/to/library` remains available as an override.

An optional worker-count override is available:

```text
-Dtopology.worker-count=4
```

It must be a positive integer. If omitted, Topology chooses a default based on the number of available logical processors. Avoid assigning every logical processor to Topology when testing alongside the Minecraft server and other applications.

If the native library path is missing or initialization fails, Topology logs the reason and disables native integration for that process. Minecraft may still start, but the native command will not be available.

## 4. Check the runtime and run the current prototype

Start the Fabric instance and enter a world or connect to a local test server. Topology initializes its native runtime when the server loads its first level and keeps it alive until server shutdown. Check it with:

```mcfunction
/topology status
```

The status command reports whether the runtime is active, the native scheduler worker count, tracked dimensions/chunks, and bridge queue activity. This confirms that the runtime is resident; it does not mean Minecraft workloads are automatically being parallelized.

Stand in a loaded chunk and run the manual diagnostic workload:

```mcfunction
/topology analyze-chunk
```

The command runs once per invocation; it is not a persistent toggle. The native runtime itself remains initialized between invocations and is shut down with the server.

The command:

1. Captures the current chunk's block-state IDs on the Minecraft server thread.
2. Copies primitive snapshot data through the Java 25 FFM bridge.
3. Submits the summary computation to the persistent Rust Scheduler/Rayon pool.
4. Returns to the server thread when the result is ready.
5. Rechecks the chunk load generation and exact block-state snapshot before displaying the result.

The result reports the number of non-air blocks and the highest non-air Y coordinate. If the chunk unloads, reloads, or its block states change before publication, the result is discarded as stale.

## Current limitations

- This is an explicit diagnostic workload, not automatic tick parallelization.
- It does not parallelize entity ticking, block updates, redstone, fluids, lighting, world generation, or other vanilla workloads.
- It does not mutate the world from native workers.
- It does not make arbitrary third-party MOD callbacks thread-safe.
- The first native initialization requires network access to the pinned official native release unless a local override is configured.
- CI compiles and packages the Fabric integration, but a live Minecraft server launch and in-game command run have not yet been established as passing validation.
- Do not use this prototype as the only copy of an important world. Test with disposable worlds and backups.

For the architecture, validation boundaries, and compatibility limitations, see [Fabric 26.4 integration](FABRIC-26.4.md), [Architecture](ARCHITECTURE.md), and [Implementation status](STATUS.md).
