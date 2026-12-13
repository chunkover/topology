package dev.chunkover.topology.loader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RuntimeLifecycleTest {
    private class RecordingBridge : RuntimeBridge {
        val events = mutableListOf<String>()

        override fun worldLoaded(worldId: String) {
            events += "world+:$worldId"
        }

        override fun dimensionLoaded(worldId: String, dimensionId: String) {
            events += "dimension+:$worldId/$dimensionId"
        }

        override fun chunkLoaded(worldId: String, dimensionId: String, chunkX: Int, chunkZ: Int) {
            events += "chunk+:$worldId/$dimensionId/$chunkX,$chunkZ"
        }

        override fun chunkUnloaded(worldId: String, dimensionId: String, chunkX: Int, chunkZ: Int) {
            events += "chunk-:$worldId/$dimensionId/$chunkX,$chunkZ"
        }

        override fun dimensionUnloaded(worldId: String, dimensionId: String) {
            events += "dimension-:$worldId/$dimensionId"
        }

        override fun worldUnloaded(worldId: String) {
            events += "world-:$worldId"
        }

        override fun close() {
            events += "close"
        }
    }

    @Test
    fun forwardsLifecycleInValidParentChildOrder() {
        val bridge = RecordingBridge()
        val lifecycle = RuntimeLifecycle(bridge)

        lifecycle.worldLoaded("world-1")
        lifecycle.dimensionLoaded("world-1", "minecraft:overworld")
        lifecycle.chunkLoaded("world-1", "minecraft:overworld", -1, 4)
        lifecycle.chunkUnloaded("world-1", "minecraft:overworld", -1, 4)
        lifecycle.dimensionUnloaded("world-1", "minecraft:overworld")
        lifecycle.worldUnloaded("world-1")
        lifecycle.close()

        assertEquals(
            listOf(
                "world+:world-1",
                "dimension+:world-1/minecraft:overworld",
                "chunk+:world-1/minecraft:overworld/-1,4",
                "chunk-:world-1/minecraft:overworld/-1,4",
                "dimension-:world-1/minecraft:overworld",
                "world-:world-1",
                "close",
            ),
            bridge.events,
        )
    }

    @Test
    fun rejectsUnloadingParentsWithLoadedChildren() {
        val lifecycle = RuntimeLifecycle(RecordingBridge())
        lifecycle.worldLoaded("world-1")
        lifecycle.dimensionLoaded("world-1", "minecraft:overworld")
        lifecycle.chunkLoaded("world-1", "minecraft:overworld", 0, 0)

        assertFailsWith<IllegalArgumentException> {
            lifecycle.dimensionUnloaded("world-1", "minecraft:overworld")
        }
        assertFailsWith<IllegalArgumentException> {
            lifecycle.worldUnloaded("world-1")
        }
        lifecycle.close()
    }

    @Test
    fun closeUnloadsChildrenBeforeParentsAndIsIdempotent() {
        val bridge = RecordingBridge()
        val lifecycle = RuntimeLifecycle(bridge)
        lifecycle.worldLoaded("world-1")
        lifecycle.dimensionLoaded("world-1", "minecraft:overworld")
        lifecycle.chunkLoaded("world-1", "minecraft:overworld", 2, -3)

        lifecycle.close()
        lifecycle.close()

        assertEquals(
            listOf(
                "world+:world-1",
                "dimension+:world-1/minecraft:overworld",
                "chunk+:world-1/minecraft:overworld/2,-3",
                "chunk-:world-1/minecraft:overworld/2,-3",
                "dimension-:world-1/minecraft:overworld",
                "world-:world-1",
                "close",
            ),
            bridge.events,
        )
    }

    @Test
    fun rejectsDuplicateChunkAndUnknownLifecycleEvents() {
        val lifecycle = RuntimeLifecycle(RecordingBridge())
        assertFailsWith<IllegalStateException> { lifecycle.worldUnloaded("missing") }
        lifecycle.worldLoaded("world-1")
        lifecycle.dimensionLoaded("world-1", "minecraft:overworld")
        lifecycle.chunkLoaded("world-1", "minecraft:overworld", 0, 0)

        assertFailsWith<IllegalArgumentException> {
            lifecycle.chunkLoaded("world-1", "minecraft:overworld", 0, 0)
        }
        lifecycle.close()
    }
}
