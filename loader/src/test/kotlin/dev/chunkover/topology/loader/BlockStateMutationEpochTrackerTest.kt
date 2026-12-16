package dev.chunkover.topology.loader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class BlockStateMutationEpochTrackerTest {
    @Test
    fun `observed mutations advance only loaded chunk epochs`() {
        val tracker = BlockStateMutationEpochTracker()
        assertNull(tracker.mutationObserved("overworld", 2, -3))

        val loaded = tracker.chunkLoaded("overworld", 2, -3)
        val changed = tracker.mutationObserved("overworld", 2, -3)

        assertNotEquals(loaded, changed)
        assertEquals(changed, tracker.currentEpoch("overworld", 2, -3))
        assertNull(tracker.currentEpoch("overworld", 3, -3))
    }

    @Test
    fun `unload and reload create a distinct tracked lifetime`() {
        val tracker = BlockStateMutationEpochTracker()
        val first = tracker.chunkLoaded("overworld", -1, 4)
        tracker.chunkUnloaded("overworld", -1, 4)

        assertNull(tracker.currentEpoch("overworld", -1, 4))
        assertNull(tracker.mutationObserved("overworld", -1, 4))

        val second = tracker.chunkLoaded("overworld", -1, 4)
        assertNotEquals(first, second)
    }

    @Test
    fun `dimension unload clears only that dimensions chunks`() {
        val tracker = BlockStateMutationEpochTracker()
        tracker.chunkLoaded("overworld", 0, 0)
        tracker.chunkLoaded("the_nether", 0, 0)

        tracker.dimensionUnloaded("overworld")

        assertNull(tracker.currentEpoch("overworld", 0, 0))
        val beforeMutation = tracker.currentEpoch("the_nether", 0, 0)
        val afterMutation = tracker.mutationObserved("the_nether", 0, 0)
        assertNotEquals(beforeMutation, afterMutation)
        assertEquals(afterMutation, tracker.currentEpoch("the_nether", 0, 0))
    }
}
