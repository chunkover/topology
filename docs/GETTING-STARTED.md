# Getting started (experimental prototype)

This guide builds and runs the current Fabric integration. It is a developer prototype, not a ready-made performance mod: the exposed in-game workloads currently produce read-only chunk summaries. It does not yet parallelize normal Minecraft ticks or promise a general speedup.

## Supported development target

| Component | Version |
|---|---|
| Minecraft: Java Edition | 26.4 |
| Java | 25 (JDK) |
| Fabric Loader | 0.20.1 or newer |
| Fabric API | 0.169.3+26.4 or newer |
| Fabric Language Kotlin | 1.14.4+kotlin.2.5.0 or newer |
| Gradle | 9.8.1 |
| Rust | Stable toolchain (native development only) |

## 1. Build the Fabric mod

Install a Java 25 JDK and Gradle 9.8.1. Rust/Cargo is not required to install or run a published mod build. It is needed only when changing the native runtime.

Run:

```sh
gradle test :fabric:compileKotlin :fabric:processResources :fabric:compileGametestJava :fabric:processGametestResources :fabric:jar
```

The mod JAR is produced under `fabric/build/libs/`. Use the ordinary mod JAR (not a sources JAR) and place it in the `mods` directory of a dedicated test instance.

## 2. Configure the Fabric instance

Use a separate test instance with:

- Minecraft 26.4
- Fabric Loader 0.20.1 or newer
- Fabric API 0.169.3+26.4 or newer
- Fabric Language Kotlin 1.14.4+kotlin.2.5.0 or newer
- The Topology mod JAR

Topology's mod metadata declares these dependencies. Install the matching Fabric API and Fabric Language Kotlin JARs in the same instance.

## 3. Configure JVM arguments and native runtime

Add this to the instance's JVM arguments:

```text
--enable-native-access=ALL-UNNAMED
```

On first server-world initialization, Topology detects the OS/CPU and resolves only the matching platform-classified Maven artifact. It verifies the downloaded artifact against its `.sha256` sidecar and extracts the native library into the instance cache. Subsequent launches reuse the verified library. Internet access is required for the first download; users do not need Cargo or a manual native-library path.

The repository can be selected with `-Dtopology.native.repository=https://your-maven-repository/`. The default is Maven Central; the `dev.chunkover.topology:topology-native` artifact must be published there (or the configured repository) before automatic downloads are available. The initial platform matrix covers Linux x86_64 and ARM64 (glibc), Windows x86_64, and macOS x86_64 and ARM64. Windows ARM64 and musl-based Linux are not supported yet.

For local native development, `-Dtopology.native.library=/absolute/path/to/library` remains available as an override.

An optional worker-count override is available:

```text
-Dtopology.worker-count=4
```

It must be a positive integer. If omitted, Topology chooses a default based on the number of available logical processors. Avoid assigning every logical processor to Topology when testing alongside the Minecraft server and other applications.

If native initialization fails, Topology logs the reason and disables native integration for that process. Minecraft may still start, but native workloads will be unavailable until the process is restarted.

## 4. Check the runtime and run the current prototype

Start the Fabric instance and enter a world or connect to a local test server. Topology initializes its native runtime when the server loads its first level and keeps it alive until server shutdown. Check it with:

```mcfunction
/topology status
```

The status command reports whether the runtime is active, the native scheduler worker count, tracked dimensions/chunks, and bridge queue activity. This confirms that the runtime is resident; it does not mean Minecraft workloads are generally being parallelized.

Stand in a loaded chunk and run:

```mcfunction
/topology analyze-chunk
```

The command captures the current chunk's block-state IDs on the Minecraft server thread, sends an owned primitive snapshot through the Java 25 FFM bridge, and submits the summary computation to the persistent Rust Scheduler/Rayon pool. Before displaying the result, the server thread rechecks the chunk load generation and exact block-state snapshot. If the chunk unloads, reloads, or its block states change, the result is discarded as stale.

## Current limitations

- This is a diagnostic/derived-data workload, not general automatic tick parallelization.
- It does not parallelize entity ticking, block updates, redstone, fluids, lighting, world generation, or other vanilla workloads.
- It does not mutate the world from native workers.
- It does not make arbitrary third-party MOD callbacks thread-safe.
- First native initialization requires network access to the pinned official native release unless a local override is configured.
- CI compilation and unit tests do not substitute for a live Minecraft server launch and in-game validation.
- Do not use this prototype as the only copy of an important world. Test with disposable worlds and backups.

For architecture and compatibility boundaries, see [Fabric 26.4 integration](FABRIC-26.4.md), [Architecture](ARCHITECTURE.md), and [Implementation status](STATUS.md).
