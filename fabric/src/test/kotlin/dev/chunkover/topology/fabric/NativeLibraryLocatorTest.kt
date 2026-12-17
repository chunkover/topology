package dev.chunkover.topology.fabric

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class NativeLibraryLocatorTest {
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
    fun parsesReleaseManifestForSelectedPlatform() {
        val hash = "a".repeat(128)
        val manifest = """
            formatVersion=1
            runtimeVersion=0.2.1
            abiVersion=5
            platform.linux-x86_64.fileName=topology-native-0.2.1-linux-x86_64.jar
            platform.linux-x86_64.url=https://cdn.modrinth.com/data/project/versions/version/topology-native-0.2.1-linux-x86_64.jar
            platform.linux-x86_64.sha512=$hash
            platform.linux-x86_64.libraryEntry=native/linux-x86_64/libtopology_abi-linux-x86_64.so
            platform.windows-x86_64.fileName=topology-native-0.2.1-windows-x86_64.jar
            platform.windows-x86_64.url=https://cdn.modrinth.com/data/project/versions/version/topology-native-0.2.1-windows-x86_64.jar
            platform.windows-x86_64.sha512=$hash
            platform.windows-x86_64.libraryEntry=native/windows-x86_64/topology_abi-windows-x86_64.dll
        """.trimIndent()

        val artifact = NativeLibraryLocator.parseManifest(manifest, "linux-x86_64")
        assertEquals("0.2.1", artifact.runtimeVersion)
        assertEquals(5, artifact.abiVersion)
        assertEquals("linux-x86_64", artifact.platform)
        assertEquals("topology-native-0.2.1-linux-x86_64.jar", artifact.fileName)
        assertEquals(
            "https://cdn.modrinth.com/data/project/versions/version/topology-native-0.2.1-linux-x86_64.jar",
            artifact.url,
        )
        assertEquals(hash, artifact.sha512)
        assertEquals("native/linux-x86_64/libtopology_abi-linux-x86_64.so", artifact.libraryEntry)
    }

    @Test
    fun rejectsManifestWithInvalidHashOrNonHttpsUrl() {
        val base = """
            formatVersion=1
            runtimeVersion=0.2.1
            abiVersion=5
            platform.linux-x86_64.fileName=topology-native.jar
            platform.linux-x86_64.url=https://cdn.modrinth.com/native.jar
            platform.linux-x86_64.sha512=invalid
            platform.linux-x86_64.libraryEntry=native/linux-x86_64/libtopology_abi-linux-x86_64.so
        """.trimIndent()
        assertFailsWith<IllegalArgumentException> {
            NativeLibraryLocator.parseManifest(base, "linux-x86_64")
        }
        assertFailsWith<IllegalArgumentException> {
            NativeLibraryLocator.parseManifest(
                base.replace("https://cdn.modrinth.com/native.jar", "http://example.com/native.jar")
                    .replace("sha512=invalid", "sha512=${"b".repeat(128)}"),
                "linux-x86_64",
            )
        }
    }

    @Test
    fun rejectsManifestForUnsupportedFormatAndMissingPlatform() {
        assertFailsWith<IllegalArgumentException> {
            NativeLibraryLocator.parseManifest("formatVersion=2", "linux-x86_64")
        }
        val manifest = """
            formatVersion=1
            runtimeVersion=0.2.1
            abiVersion=5
        """.trimIndent()
        assertFailsWith<IllegalArgumentException> {
            NativeLibraryLocator.parseManifest(manifest, "linux-x86_64")
        }
    }

    @Test
    fun rejectsNativeJarEntriesOutsideTheSelectedPlatformDirectory() {
        val manifest = """
            formatVersion=1
            runtimeVersion=0.2.1
            abiVersion=5
            platform.linux-x86_64.fileName=topology-native-0.2.1-linux-x86_64.jar
            platform.linux-x86_64.url=https://example.invalid/native.jar
            platform.linux-x86_64.sha512=${"c".repeat(128)}
            platform.linux-x86_64.libraryEntry=native/../libtopology_abi-linux-x86_64.so
        """.trimIndent()
        assertFailsWith<IllegalArgumentException> {
            NativeLibraryLocator.parseManifest(manifest, "linux-x86_64")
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
