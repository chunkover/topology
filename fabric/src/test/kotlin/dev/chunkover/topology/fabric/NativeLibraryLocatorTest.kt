package dev.chunkover.topology.fabric

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NativeLibraryLocatorTest {
    @Test
    fun extractsTheBundledNativeLibraryForTheCurrentPlatform() {
        val path = NativeLibraryLocator.resolve("topology.test.native.library")

        assertTrue(Files.isRegularFile(path))
        assertTrue(Files.size(path) > 0L)
        assertTrue(path.fileName.toString().endsWith(
            when {
                System.getProperty("os.name").lowercase().contains("win") -> ".dll"
                System.getProperty("os.name").lowercase().contains("mac") -> ".dylib"
                else -> ".so"
            }
        ))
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
