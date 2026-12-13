package dev.chunkover.topology.loader

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChunkSnapshotRevisionTest {
    @Test
    fun acceptsOnlySameGenerationAndExactBlockStateSnapshot() {
        val revision = ChunkSnapshotRevision(7, intArrayOf(0, 1, 2, 3))

        assertTrue(revision.matches(7, intArrayOf(0, 1, 2, 3)))
        assertFalse(revision.matches(8, intArrayOf(0, 1, 2, 3)))
        assertFalse(revision.matches(null, intArrayOf(0, 1, 2, 3)))
        assertFalse(revision.matches(7, intArrayOf(0, 1, 2, 4)))
        assertFalse(revision.matches(7, intArrayOf(0, 1, 2)))
    }

    @Test
    fun rejectsInvalidGeneration() {
        kotlin.test.assertFailsWith<IllegalArgumentException> {
            ChunkSnapshotRevision(0, intArrayOf())
        }
    }
}
