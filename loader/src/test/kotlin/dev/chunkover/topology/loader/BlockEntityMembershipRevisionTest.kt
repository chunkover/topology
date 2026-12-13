package dev.chunkover.topology.loader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BlockEntityMembershipRevisionTest {
    private data class ContentValue(val payload: String) : BlockEntityMembershipValue {
        override fun sameAs(other: BlockEntityMembershipValue): Boolean =
            other is ContentValue && payload == other.payload
    }

    @Test
    fun acceptsSameGenerationAndSameObjectAtEveryPosition() {
        val furnace = Any()
        val chest = Any()
        val members = mapOf(
            BlockEntityPosition(1, 64, 2) to IdentityBlockEntityMembershipValue(furnace),
            BlockEntityPosition(3, 64, 4) to IdentityBlockEntityMembershipValue(chest),
        )
        val revision = BlockEntityMembershipRevision(9, members)

        assertEquals(2, revision.size)
        assertTrue(revision.matches(9, members))
        assertTrue(revision.matches(9, linkedMapOf(
            BlockEntityPosition(3, 64, 4) to IdentityBlockEntityMembershipValue(chest),
            BlockEntityPosition(1, 64, 2) to IdentityBlockEntityMembershipValue(furnace),
        )))
    }

    @Test
    fun rejectsGenerationPositionAndIdentityChanges() {
        val original = Any()
        val position = BlockEntityPosition(-1, 70, 16)
        val revision = BlockEntityMembershipRevision(
            3,
            mapOf(position to IdentityBlockEntityMembershipValue(original)),
        )

        assertFalse(revision.matches(4, mapOf(position to IdentityBlockEntityMembershipValue(original))))
        assertFalse(revision.matches(null, mapOf(position to IdentityBlockEntityMembershipValue(original))))
        assertFalse(revision.matches(3, emptyMap()))
        assertFalse(revision.matches(3, mapOf(
            BlockEntityPosition(0, 70, 16) to IdentityBlockEntityMembershipValue(original),
        )))
        assertFalse(revision.matches(3, mapOf(
            position to IdentityBlockEntityMembershipValue(Any()),
        )))
    }

    @Test
    fun supportsAdapterDefinedImmutableContentSnapshots() {
        val position = BlockEntityPosition(5, 80, -2)
        val original = ContentValue("pending-nbt")
        val revision = BlockEntityMembershipRevision(6, mapOf(position to original))

        assertTrue(revision.matches(6, mapOf(position to ContentValue("pending-nbt"))))
        assertFalse(revision.matches(6, mapOf(position to ContentValue("changed-nbt"))))
    }

    @Test
    fun copiesMembershipMapStructureAtConstruction() {
        val entity = Any()
        val position = BlockEntityPosition(0, 0, 0)
        val value = IdentityBlockEntityMembershipValue(entity)
        val mutable = linkedMapOf(position to value)
        val revision = BlockEntityMembershipRevision(1, mutable)

        mutable.clear()

        assertTrue(revision.matches(1, mapOf(position to IdentityBlockEntityMembershipValue(entity))))
        assertFalse(revision.matches(1, emptyMap()))
    }

    @Test
    fun rejectsInvalidGeneration() {
        assertFailsWith<IllegalArgumentException> {
            BlockEntityMembershipRevision(0, emptyMap())
        }
    }
}
