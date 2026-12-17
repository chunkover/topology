package dev.chunkover.topology.fabric

import dev.chunkover.topology.loader.NativeArtifactResolver
import net.fabricmc.loader.api.FabricLoader
import java.nio.file.Path

/**
 * Fabric host adapter for the shared, platform-neutral native artifact resolver.
 */
internal object NativeLibraryLocator {
    fun resolve(overrideProperty: String): Path =
        NativeArtifactResolver.resolve(
            cacheRoot = FabricLoader.getInstance().gameDir.resolve("topology").resolve("native"),
            expectedAbiVersion = TopologyFabricEntrypoint.EXPECTED_ABI_VERSION,
            overrideProperty = overrideProperty,
        )

    internal fun parseManifest(text: String, platform: String): NativeArtifactResolver.NativeArtifact =
        NativeArtifactResolver.parseManifest(text, platform)

    internal fun assetForPlatform(osName: String, archName: String): Pair<String, String> =
        NativeArtifactResolver.assetForPlatform(osName, archName)
}
