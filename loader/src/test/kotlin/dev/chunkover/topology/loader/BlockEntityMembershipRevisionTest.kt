package dev.chunkover.topology.loader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BlockEntityMembershipRevisionTest {
    @Test
    fun acceptsSameGenerationAndSameObjectAtEveryPosition() {
        val furnace = Any()
        val chest = Any()
        val members = mapOf(
            BlockEntityPosition(1, 64, 2) to furnace,
            BlockEntityPosition(3, 64, 4) to chest,
        )
        val revision = BlockEntityMembershipRevision(9, members)

        assertEquals(2, revision.size)
        assertTrue(revision.matches(9, members))
        assertTrue(revision.matches(9, linkedMapOf(
            BlockEntityPosition(3, 64, 4) to chest,
            BlockEntityPosition(1, 64, 2) to furnace,
        )))
    }

    @Test
    fun rejectsGenerationPositionAndIdentityChanges() {
        val original = Any()
        val position = BlockEntityPosition(-1, 70, 16)
        val revision = BlockEntityMembershipRevision(3, mapOf(position to original))

        assertFalse(revision.matches(4, mapOf(position to original)))
        assertFalse(revision.matches(null, mapOf(position to original)))
        assertFalse(revision.matches(3, emptyMap()))
        assertFalse(revision.matches(3, mapOf(BlockEntityPosition(0, 70, 16) to original)))
        assertFalse(revision.matches(3, mapOf(position to Any())))
    }

    @Test
    fun copiesMembershipMapStructureAtConstruction() {
        val entity = Any()
        val position = BlockEntityPosition(0, 0, 0)
        val mutable = linkedMapOf(position to entity)
        val revision = BlockEntityMembershipRevision(1, mutable)

        mutable.clear()

        assertTrue(revision.matches(1, mapOf(position to entity)))
        assertFalse(revision.matches(1, emptyMap()))
    }

    @Test
    fun rejectsInvalidGeneration() {
        assertFailsWith<IllegalArgumentException> {
            BlockEntityMembershipRevision(0, emptyMap())
        }
    }
}
