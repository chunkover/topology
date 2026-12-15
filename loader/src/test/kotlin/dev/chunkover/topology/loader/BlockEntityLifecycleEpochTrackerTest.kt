package dev.chunkover.topology.loader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class BlockEntityLifecycleEpochTrackerTest {
    @Test
    fun membershipEventsAdvanceOnlyTheLoadedChunkEpoch() {
        val tracker = BlockEntityLifecycleEpochTracker()
        val initial = tracker.chunkLoaded("minecraft:overworld", 2, -3)

        assertNotEquals(null, tracker.membershipChanged("minecraft:overworld", 2, -3))
        val afterInsert = tracker.currentEpoch("minecraft:overworld", 2, -3)
        assertNotEquals(initial, afterInsert)

        val afterRemove = tracker.membershipChanged("minecraft:overworld", 2, -3)
        assertNotEquals(afterInsert, afterRemove)
        assertNull(tracker.membershipChanged("minecraft:overworld", 99, 99))
    }

    @Test
    fun observedDirtyMarkInvalidatesTrackedChunkButDoesNotCreateEntries() {
        val tracker = BlockEntityLifecycleEpochTracker()
        val initial = tracker.chunkLoaded("minecraft:overworld", 5, -7)

        val updated = tracker.dataMarkedChanged("minecraft:overworld", 5, -7)

        assertNotEquals(initial, updated)
        assertEquals(updated, tracker.currentEpoch("minecraft:overworld", 5, -7))
        assertNull(tracker.dataMarkedChanged("minecraft:overworld", 50, 70))
    }

    @Test
    fun unloadDropsCurrentEpochAndReloadUsesANewEpoch() {
        val tracker = BlockEntityLifecycleEpochTracker()
        val first = tracker.chunkLoaded("minecraft:overworld", -1, 4)

        tracker.chunkUnloaded("minecraft:overworld", -1, 4)
        assertNull(tracker.currentEpoch("minecraft:overworld", -1, 4))
        assertNull(tracker.membershipChanged("minecraft:overworld", -1, 4))

        val reloaded = tracker.chunkLoaded("minecraft:overworld", -1, 4)
        assertNotEquals(first, reloaded)
    }

    @Test
    fun dimensionUnloadDropsOnlyThatDimensionsEntries() {
        val tracker = BlockEntityLifecycleEpochTracker()
        tracker.chunkLoaded("minecraft:overworld", 0, 0)
        tracker.chunkLoaded("minecraft:the_nether", 0, 0)

        tracker.dimensionUnloaded("minecraft:overworld")

        assertNull(tracker.currentEpoch("minecraft:overworld", 0, 0))
        assertNotEquals(null, tracker.currentEpoch("minecraft:the_nether", 0, 0))
    }

    @Test
    fun clearReleasesAllLoadedChunkEntries() {
        val tracker = BlockEntityLifecycleEpochTracker()
        tracker.chunkLoaded("minecraft:overworld", 0, 0)
        tracker.chunkLoaded("minecraft:the_nether", 0, 0)

        tracker.clear()

        assertNull(tracker.currentEpoch("minecraft:overworld", 0, 0))
        assertNull(tracker.currentEpoch("minecraft:the_nether", 0, 0))
    }

    @Test
    fun duplicateChunkLoadReplacesEpoch() {
        val tracker = BlockEntityLifecycleEpochTracker()
        val first = tracker.chunkLoaded("minecraft:overworld", 0, 0)
        val second = tracker.chunkLoaded("minecraft:overworld", 0, 0)

        assertNotEquals(first, second)
        assertEquals(second, tracker.currentEpoch("minecraft:overworld", 0, 0))
    }
    @Test
    fun concurrentDirtyMarksAdvanceEpochWithoutLostUpdates() {
        val tracker = BlockEntityLifecycleEpochTracker()
        val initial = tracker.chunkLoaded("minecraft:overworld", 1, 1)
        val workers = 8
        val marksPerWorker = 250
        val threads = List(workers) {
            Thread {
                repeat(marksPerWorker) {
                    tracker.dataMarkedChanged("minecraft:overworld", 1, 1)
                }
            }.apply { start() }
        }

        threads.forEach(Thread::join)

        assertEquals(initial + workers * marksPerWorker, tracker.currentEpoch("minecraft:overworld", 1, 1))
    }

}
