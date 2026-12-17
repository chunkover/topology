package dev.chunkover.topology.fabric

import dev.chunkover.topology.loader.NativeArtifactResolver
import net.fabricmc.loader.api.FabricLoader
import java.nio.file.Path

/**
 * Fabric host adapter for the shared, platform-neutral native artifact resolver.
 */
internal object NativeLibraryLocator {
    fun resolve(overrideProperty: String): Path {
        // Keep the explicit local override independent of FabricLoader
        // initialization; this also makes the override directly unit-testable.
        System.getProperty(overrideProperty)?.takeIf { it.isNotBlank() }?.let { configured ->
            val path = Path.of(configured).toAbsolutePath().normalize()
            require(java.nio.file.Files.isRegularFile(path)) {
                "Topology native library override does not exist or is not a file: $path"
            }
            return path
        }
        return NativeArtifactResolver.resolve(
            cacheRoot = FabricLoader.getInstance().gameDir.resolve("topology").resolve("native"),
            expectedAbiVersion = TopologyFabricEntrypoint.EXPECTED_ABI_VERSION,
            overrideProperty = overrideProperty,
        )
    }

    internal fun parseManifest(text: String, platform: String): NativeArtifactResolver.NativeArtifact =
        NativeArtifactResolver.parseManifest(text, platform)

    internal fun assetForPlatform(osName: String, archName: String): Pair<String, String> =
        NativeArtifactResolver.assetForPlatform(osName, archName)
}
