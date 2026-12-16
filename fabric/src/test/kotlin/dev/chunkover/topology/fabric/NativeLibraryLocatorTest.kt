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
    fun selectsTheCorrectNativeAssetForSupportedPlatforms() {
        assertEquals(
            "topology_abi-windows-x86_64.dll" to ".dll",
            NativeLibraryLocator.assetForPlatform("Windows 11", "amd64"),
        )
        assertEquals(
            "libtopology_abi-linux-x86_64.so" to ".so",
            NativeLibraryLocator.assetForPlatform("Linux", "x86_64"),
        )
        assertEquals(
            "libtopology_abi-linux-aarch64.so" to ".so",
            NativeLibraryLocator.assetForPlatform("Linux", "aarch64"),
        )
        assertEquals(
            "libtopology_abi-macos-aarch64.dylib" to ".dylib",
            NativeLibraryLocator.assetForPlatform("Mac OS X", "arm64"),
        )
        assertEquals(
            "libtopology_abi-macos-x86_64.dylib" to ".dylib",
            NativeLibraryLocator.assetForPlatform("Mac OS X", "x86_64"),
        )
    }

    @Test
    fun rejectsUnsupportedOperatingSystemAndArchitecture() {
        assertFailsWith<IllegalStateException> {
            NativeLibraryLocator.assetForPlatform("Windows 11", "aarch64")
        }
        assertFailsWith<IllegalStateException> {
            NativeLibraryLocator.assetForPlatform("Linux", "riscv64")
        }
    }

    @Test
    fun buildsStandardMavenClassifierArtifactPaths() {
        assertEquals(
            "https://repo.example/maven/dev/chunkover/topology/topology-native/0.1.0/topology-native-0.1.0-linux-x86_64.jar",
            NativeLibraryLocator.artifactPath(
                "https://repo.example/maven/",
                "dev/chunkover/topology",
                "topology-native",
                "0.1.0",
                "linux-x86_64",
            ),
        )
    }

    @Test
    fun parsesSha256SidecarResponsesAndRejectsInvalidValues() {
        assertEquals("a".repeat(64), NativeLibraryLocator.parseSha256("${"a".repeat(64)}  artifact.jar"))
        assertFailsWith<IllegalArgumentException> {
            NativeLibraryLocator.parseSha256("not-a-checksum")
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
