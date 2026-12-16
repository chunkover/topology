package dev.chunkover.topology.fabric

import java.nio.file.Files
import java.nio.file.Path

/**
 * Resolves the native ABI without requiring users to configure a JVM property.
 * Normal mod distributions embed the host-platform library under META-INF.
 */
internal object NativeLibraryLocator {
    fun resolve(overrideProperty: String): Path {
        val override = System.getProperty(overrideProperty)?.takeIf { it.isNotBlank() }
        if (override != null) {
            val path = Path.of(override).toAbsolutePath().normalize()
            require(Files.isRegularFile(path)) {
                "Topology native library override does not exist or is not a file: $path"
            }
            return path
        }

        val (fileName, suffix) = platformLibrary()
        val resource = "/META-INF/topology/native/$fileName"
        val input = NativeLibraryLocator::class.java.getResourceAsStream(resource)
            ?: throw IllegalStateException(
                "Topology native ABI is not bundled for this platform. " +
                    "Rebuild the mod on this platform or set -D$overrideProperty=<absolute library path>."
            )

        val extracted = Files.createTempFile("topology-native-", suffix)
        try {
            input.use { source ->
                Files.newOutputStream(extracted).use { target -> source.copyTo(target) }
            }
            extracted.toFile().deleteOnExit()
            return extracted
        } catch (failure: Throwable) {
            Files.deleteIfExists(extracted)
            throw failure
        }
    }

    private fun platformLibrary(): Pair<String, String> {
        val os = System.getProperty("os.name").lowercase()
        val arch = System.getProperty("os.arch").lowercase()
        return when {
            os.contains("win") && arch in setOf("amd64", "x86_64") -> "topology_abi.dll" to ".dll"
            os.contains("linux") && arch in setOf("amd64", "x86_64") -> "libtopology_abi.so" to ".so"
            os.contains("mac") && arch in setOf("aarch64", "arm64") -> "libtopology_abi.dylib" to ".dylib"
            else -> throw IllegalStateException(
                "Topology native ABI does not support this platform yet: " +
                    os + "/" + arch
            )
        }
    }
}
