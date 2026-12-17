package dev.chunkover.topology.loader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class NativeArtifactResolverTest {
    @Test
    fun selectsSupportedHostPlatforms() {
        assertEquals("topology_abi-windows-x86_64.dll" to ".dll",
            NativeArtifactResolver.assetForPlatform("Windows 11", "amd64"))
        assertEquals("libtopology_abi-linux-x86_64.so" to ".so",
            NativeArtifactResolver.assetForPlatform("Linux", "x86_64"))
        assertEquals("libtopology_abi-linux-aarch64.so" to ".so",
            NativeArtifactResolver.assetForPlatform("Linux", "aarch64"))
        assertEquals("libtopology_abi-macos-aarch64.dylib" to ".dylib",
            NativeArtifactResolver.assetForPlatform("Mac OS X", "arm64"))
        assertEquals("libtopology_abi-macos-x86_64.dylib" to ".dylib",
            NativeArtifactResolver.assetForPlatform("Mac OS X", "x86_64"))
    }

    @Test
    fun rejectsUnsupportedHostPlatforms() {
        assertFailsWith<IllegalStateException> {
            NativeArtifactResolver.assetForPlatform("Windows 11", "aarch64")
        }
        assertFailsWith<IllegalStateException> {
            NativeArtifactResolver.assetForPlatform("Linux", "riscv64")
        }
    }

    @Test
    fun parsesOnlyVerifiedHttpsArtifactsWithSafeEntries() {
        val hash = "a".repeat(128)
        val manifest = """
            formatVersion=1
            runtimeVersion=0.2.1
            abiVersion=5
            platform.linux-x86_64.fileName=topology-native-0.2.1-linux-x86_64.jar
            platform.linux-x86_64.url=https://cdn.example.invalid/native.jar
            platform.linux-x86_64.sha512=$hash
            platform.linux-x86_64.libraryEntry=native/linux-x86_64/libtopology_abi-linux-x86_64.so
        """.trimIndent()
        val artifact = NativeArtifactResolver.parseManifest(manifest, "linux-x86_64")
        assertEquals("0.2.1", artifact.runtimeVersion)
        assertEquals(5, artifact.abiVersion)
        assertEquals(hash, artifact.sha512)
        assertEquals("native/linux-x86_64/libtopology_abi-linux-x86_64.so", artifact.libraryEntry)

        assertFailsWith<IllegalArgumentException> {
            NativeArtifactResolver.parseManifest(
                manifest.replace("https://cdn.example.invalid/native.jar", "http://cdn.example.invalid/native.jar"),
                "linux-x86_64",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            NativeArtifactResolver.parseManifest(
                manifest.replace("native/linux-x86_64/libtopology_abi-linux-x86_64.so", "native/../evil.so"),
                "linux-x86_64",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            NativeArtifactResolver.parseManifest(manifest.replace("formatVersion=1", "formatVersion=2"), "linux-x86_64")
        }
    }
}
