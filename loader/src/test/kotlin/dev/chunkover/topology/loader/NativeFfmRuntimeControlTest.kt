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
            assertEquals(5, native.abiVersion)


            val summaries = native.summarizeChunk(
                intArrayOf(1, 0, 0, 2, 3, 0),
                width = 2,
                depth = 1,
                height = 3,
                minY = -4,
            )
            assertEquals(
                listOf(
                    NativeChunkColumnSummary(0, 0, -2, 2),
                    NativeChunkColumnSummary(1, 0, -3, 1),
                ),
                summaries,
            )
            assertFailsWith<IllegalArgumentException> {
                native.summarizeChunk(intArrayOf(1), width = 2, depth = 1, height = 1, minY = 0)
            }

            assertFailsWith<NativeRuntimeStatusException> {
                native.summarizeChunk(
                    intArrayOf(1, 2),
                    width = 1,
                    depth = 1,
                    height = 2,
                    minY = Int.MAX_VALUE,
                )
            }

            val first = native.createRuntime(workerCount = 1)
            val second = native.createRuntime(workerCount = 2)
            assertNotEquals(first, second)

            native.worldLoaded(first, "world-a")
            native.dimensionLoaded(first, "world-a", "minecraft:overworld")
            native.chunkLoaded(first, "world-a", "minecraft:overworld", -12, 34)
            assertEquals(
                listOf(
                    NativeChunkColumnSummary(0, 0, -2, 2),
                    NativeChunkColumnSummary(1, 0, -3, 1),
                ),
                native.summarizeChunkScheduled(
                    "world-a",
                    "minecraft:overworld",
                    -12,
                    34,
                    intArrayOf(1, 0, 0, 2, 3, 0),
                    width = 2,
                    depth = 1,
                    height = 3,
                    minY = -4,
                ),
            )
            native.chunkLoaded(first, "world-a", "minecraft:overworld", 4, 5)
            native.chunkLoaded(first, "world-a", "minecraft:overworld", 5, 5)
            assertEquals(
                listOf(
                    NativeRegionColumnSummary(4, 5, 0, 0, -2, 2),
                    NativeRegionColumnSummary(4, 5, 1, 0, -3, 1),
                    NativeRegionColumnSummary(5, 5, 0, 0, -2, 1),
                    NativeRegionColumnSummary(5, 5, 1, 0, null, 0),
                ),
                native.summarizeRegionScheduled(
                    worldId = "world-a",
                    dimensionId = "minecraft:overworld",
                    regionX = 0,
                    regionZ = 0,
                    chunkCoordinates = intArrayOf(5, 5, 4, 5),
                    blockStateIds = intArrayOf(
                        0, 0, 0, 0, 4, 0,
                        1, 0, 0, 2, 3, 0,
                    ),
                    width = 2,
                    depth = 1,
                    height = 3,
                    minY = -4,
                ),
            )
            native.chunkUnloaded(first, "world-a", "minecraft:overworld", 5, 5)
            native.chunkUnloaded(first, "world-a", "minecraft:overworld", 4, 5)
            native.chunkUnloaded(first, "world-a", "minecraft:overworld", -12, 34)
            assertFailsWith<NativeRuntimeStatusException> {
                native.summarizeChunkScheduled(
                    "world-a",
                    "minecraft:overworld",
                    -12,
                    34,
                    intArrayOf(1, 0, 0, 2, 3, 0),
                    width = 2,
                    depth = 1,
                    height = 3,
                    minY = -4,
                )
            }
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
