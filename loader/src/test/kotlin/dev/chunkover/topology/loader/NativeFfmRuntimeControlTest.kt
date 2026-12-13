package dev.chunkover.topology.loader

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

class NativeFfmRuntimeControlTest {
    @Test
    fun loadsRustLibraryAndControlsIndependentRuntimeHandles() {
        val configuredPath = System.getProperty("topology.native.library") ?: return
        val libraryPath = Path.of(configuredPath)
        assertTrue(Files.isRegularFile(libraryPath), "native ABI library does not exist: $libraryPath")

        NativeFfmRuntimeControl(libraryPath).use { native ->
            assertEquals(2, native.abiVersion)

            val first = native.createRuntime(workerCount = 1)
            val second = native.createRuntime(workerCount = 2)
            assertNotEquals(first, second)

            native.worldLoaded(first, "world-a")
            native.dimensionLoaded(first, "world-a", "minecraft:overworld")
            native.chunkLoaded(first, "world-a", "minecraft:overworld", -12, 34)
            native.chunkUnloaded(first, "world-a", "minecraft:overworld", -12, 34)
            native.dimensionUnloaded(first, "world-a", "minecraft:overworld")
            native.worldUnloaded(first, "world-a")

            native.cancel(first)
            native.destroyRuntime(first)
            assertFailsWith<IllegalArgumentException> {
                native.destroyRuntime(first)
            }

            // The second runtime remains independent after the first is destroyed.
            native.cancel(second)
            native.destroyRuntime(second)
        }
    }

    @Test
    fun rejectsInvalidWorkerCountBeforeCallingNativeCode() {
        val configuredPath = System.getProperty("topology.native.library") ?: return
        NativeFfmRuntimeControl(Path.of(configuredPath)).use { native ->
            assertFailsWith<IllegalArgumentException> {
                native.createRuntime(workerCount = 0)
            }
        }
    }
}
