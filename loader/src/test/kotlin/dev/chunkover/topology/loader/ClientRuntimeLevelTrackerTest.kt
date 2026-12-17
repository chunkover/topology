package dev.chunkover.topology.loader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ClientRuntimeLevelTrackerTest {
    private class RecordingBridge : RuntimeBridge {
        val events = mutableListOf<String>()
        override fun worldLoaded(worldId: String) { events += "world+:$worldId" }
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
        override fun worldUnloaded(worldId: String) { events += "world-:$worldId" }
        override fun close() { events += "close" }
    }

    @Test
    fun tracksChunkLifecycleAndIgnoresDuplicateNotifications() {
        val bridge = RecordingBridge()
        val lifecycle = RuntimeLifecycle(bridge)
        val tracker = ClientRuntimeLevelTracker(lifecycle)

        tracker.levelChanged("minecraft:overworld")
        tracker.chunkLoaded("minecraft:overworld", -2, 7)
        tracker.chunkLoaded("minecraft:overworld", -2, 7)
        tracker.chunkUnloaded("minecraft:overworld", -2, 7)
        tracker.chunkUnloaded("minecraft:overworld", -2, 7)
        assertEquals(0, tracker.loadedChunkCount())
        tracker.close()
        lifecycle.close()

        assertEquals(
            listOf(
                "world+:minecraft-client-1",
                "dimension+:minecraft-client-1/minecraft:overworld",
                "chunk+:minecraft-client-1/minecraft:overworld/-2,7",
                "chunk-:minecraft-client-1/minecraft:overworld/-2,7",
                "dimension-:minecraft-client-1/minecraft:overworld",
                "world-:minecraft-client-1",
                "close",
            ),
            bridge.events,
        )
    }

    @Test
    fun changingLevelsDrainsOldChunksBeforeCreatingNewGeneration() {
        val bridge = RecordingBridge()
        val lifecycle = RuntimeLifecycle(bridge)
        val tracker = ClientRuntimeLevelTracker(lifecycle)

        tracker.levelChanged("minecraft:overworld")
        tracker.chunkLoaded("minecraft:overworld", 1, 2)
        tracker.levelChanged("minecraft:the_nether")
        tracker.chunkLoaded("minecraft:the_nether", 3, 4)
        tracker.levelChanged(null)
        tracker.close()
        lifecycle.close()

        assertEquals(
            listOf(
                "world+:minecraft-client-1",
                "dimension+:minecraft-client-1/minecraft:overworld",
                "chunk+:minecraft-client-1/minecraft:overworld/1,2",
                "chunk-:minecraft-client-1/minecraft:overworld/1,2",
                "dimension-:minecraft-client-1/minecraft:overworld",
                "world-:minecraft-client-1",
                "world+:minecraft-client-2",
                "dimension+:minecraft-client-2/minecraft:the_nether",
                "chunk+:minecraft-client-2/minecraft:the_nether/3,4",
                "chunk-:minecraft-client-2/minecraft:the_nether/3,4",
                "dimension-:minecraft-client-2/minecraft:the_nether",
                "world-:minecraft-client-2",
                "close",
            ),
            bridge.events,
        )
    }

    @Test
    fun ignoresLateChunkEventsFromPreviousDimension() {
        val bridge = RecordingBridge()
        val lifecycle = RuntimeLifecycle(bridge)
        val tracker = ClientRuntimeLevelTracker(lifecycle)

        tracker.levelChanged("minecraft:overworld")
        tracker.levelChanged("minecraft:the_nether")
        tracker.chunkLoaded("minecraft:overworld", 0, 0)
        tracker.chunkUnloaded("minecraft:overworld", 0, 0)
        assertEquals(0, tracker.loadedChunkCount())
        tracker.close()
        lifecycle.close()

        assertEquals(
            listOf(
                "world+:minecraft-client-1",
                "dimension+:minecraft-client-1/minecraft:overworld",
                "dimension-:minecraft-client-1/minecraft:overworld",
                "world-:minecraft-client-1",
                "world+:minecraft-client-2",
                "dimension+:minecraft-client-2/minecraft:the_nether",
                "dimension-:minecraft-client-2/minecraft:the_nether",
                "world-:minecraft-client-2",
                "close",
            ),
            bridge.events,
        )
    }

    @Test
    fun enforcesOwnerThread() {
        val tracker = ClientRuntimeLevelTracker(RuntimeLifecycle(RecordingBridge()))
        val failure = kotlin.concurrent.thread {
            assertFailsWith<IllegalStateException> {
                tracker.levelChanged("minecraft:overworld")
            }
        }
        failure.join()
        tracker.close()
    }
}
