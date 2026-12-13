package dev.chunkover.topology.loader

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BlockEntityRevisionInvalidationTest {
    private class MutableBlockEntityState(var payload: String) {
        fun membershipValue(): BlockEntityMembershipValue =
            IdentityBlockEntityMembershipValue(this)
    }

    @Test
    fun observedDirtyMarkInvalidatesAnOtherwiseUnchangedMembershipRevision() {
        val epochs = BlockEntityLifecycleEpochTracker()
        val initialEpoch = epochs.chunkLoaded("minecraft:overworld", 4, -2)
        val entity = MutableBlockEntityState("before")
        val members = mapOf(BlockEntityPosition(1, 64, 2) to entity.membershipValue())
        val revision = BlockEntityMembershipRevision(initialEpoch, members)

        assertTrue(revision.matches(epochs.currentEpoch("minecraft:overworld", 4, -2), members))

        val changedEpoch = epochs.dataMarkedChanged("minecraft:overworld", 4, -2)

        assertFalse(revision.matches(changedEpoch, members))
        assertTrue(changedEpoch != initialEpoch)
    }

    @Test
    fun directInternalMutationWithoutDirtyMarkIsNotDetectedByIdentityMembership() {
        val epochs = BlockEntityLifecycleEpochTracker()
        val epoch = epochs.chunkLoaded("minecraft:overworld", 4, -2)
        val entity = MutableBlockEntityState("before")
        val position = BlockEntityPosition(1, 64, 2)
        val revision = BlockEntityMembershipRevision(
            epoch,
            mapOf(position to entity.membershipValue()),
        )

        // This models a MOD changing a private field without calling setChanged().
        entity.payload = "after"
        val currentMembers = mapOf(position to entity.membershipValue())

        // The same live object and unchanged lifecycle epoch are insufficient
        // to observe internal state mutation. This is an intentional coverage gap.
        assertTrue(revision.matches(epochs.currentEpoch("minecraft:overworld", 4, -2), currentMembers))
    }

    @Test
    fun replacementAndUnloadReloadInvalidateOldMembershipRevision() {
        val epochs = BlockEntityLifecycleEpochTracker()
        val firstEpoch = epochs.chunkLoaded("minecraft:overworld", -3, 8)
        val position = BlockEntityPosition(-48, 70, 128)
        val firstEntity = Any()
        val revision = BlockEntityMembershipRevision(
            firstEpoch,
            mapOf(position to IdentityBlockEntityMembershipValue(firstEntity)),
        )

        val replacementEpoch = epochs.membershipChanged("minecraft:overworld", -3, 8)
        assertFalse(
            revision.matches(
                replacementEpoch,
                mapOf(position to IdentityBlockEntityMembershipValue(Any())),
            ),
        )

        epochs.chunkUnloaded("minecraft:overworld", -3, 8)
        assertFalse(revision.matches(epochs.currentEpoch("minecraft:overworld", -3, 8), emptyMap()))

        val reloadedEpoch = epochs.chunkLoaded("minecraft:overworld", -3, 8)
        assertFalse(
            revision.matches(
                reloadedEpoch,
                mapOf(position to IdentityBlockEntityMembershipValue(firstEntity)),
            ),
        )
    }
}
