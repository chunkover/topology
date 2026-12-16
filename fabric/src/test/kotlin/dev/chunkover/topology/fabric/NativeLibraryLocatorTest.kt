package dev.chunkover.topology.fabric

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class NativeLibraryLocatorTest {
    @Test
    fun parsesTheSelectedAssetHashFromTheReleaseManifest() {
        val hash = "a".repeat(64)
        val manifest = """
            $hash  topology_abi-windows-x86_64.dll
            ${"b".repeat(64)}  libtopology_abi-linux-x86_64.so
        """.trimIndent()

        assertEquals(
            hash,
            NativeLibraryLocator.parseSha256Manifest(manifest, "topology_abi-windows-x86_64.dll"),
        )
    }

    @Test
    fun rejectsMissingOrAmbiguousManifestEntries() {
        val hash = "a".repeat(64)
        assertFailsWith<IllegalArgumentException> {
            NativeLibraryLocator.parseSha256Manifest("", "missing.dll")
        }
        assertFailsWith<IllegalArgumentException> {
            NativeLibraryLocator.parseSha256Manifest(
                "$hash  lib.dll\n$hash  lib.dll",
                "lib.dll",
            )
        }
    }

    @Test
    fun honorsAnExplicitNativeLibraryOverride() {
        val override = Files.createTempFile("topology-native-test-", ".bin")
        val property = "topology.test.native.library.override"
        try {
            System.setProperty(property, override.toString())
            assertEquals(override.toAbsolutePath().normalize(), NativeLibraryLocator.resolve(property))
        } finally {
            System.clearProperty(property)
            Files.deleteIfExists(override)
        }
    }
}
