package dev.chunkover.topology.fabric

import dev.chunkover.topology.loader.BlockEntityMembershipRevision
import dev.chunkover.topology.loader.BlockEntityMembershipValue
import dev.chunkover.topology.loader.BlockEntityPosition
import dev.chunkover.topology.loader.IdentityBlockEntityMembershipValue
import net.minecraft.nbt.CompoundTag
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.chunk.LevelChunk

/**
 * Captures the complete block-entity membership index exposed by ChunkAccess:
 * instantiated BlockEntity objects plus pending packed NBT entries.
 *
 * This deliberately does not call LevelChunk.getBlockEntity(), because that
 * promotes pending data into a live object and changes the state being observed.
 * Live instances are compared by identity; pending entries are compared by an
 * owned deep copy of their CompoundTag. Internal fields of live instances are
 * not serialized and remain outside this revision's coverage.
 */
internal object FabricBlockEntityMembershipAdapter {
    fun capture(
        level: ServerLevel,
        chunk: LevelChunk,
        lifecycleEpoch: Long,
    ): BlockEntityMembershipRevision =
        BlockEntityMembershipRevision(lifecycleEpoch, captureMembers(level, chunk))

    fun matches(
        level: ServerLevel,
        chunk: LevelChunk,
        revision: BlockEntityMembershipRevision,
        currentLifecycleEpoch: Long?,
    ): Boolean = revision.matches(currentLifecycleEpoch, captureMembers(level, chunk))

    private fun captureMembers(
        level: ServerLevel,
        chunk: LevelChunk,
    ): Map<BlockEntityPosition, BlockEntityMembershipValue> {
        check(level.server.isSameThread) {
            "Block-entity membership snapshots must be captured on the server thread"
        }

        val liveEntities = chunk.blockEntities
        val positions = chunk.blockEntitiesPos.toList()
        val members = LinkedHashMap<BlockEntityPosition, BlockEntityMembershipValue>(positions.size)

        // ChunkAccess.getBlockEntitiesPos() is the union of live and pending
        // positions. Iterating it avoids silently omitting not-yet-promoted NBT.
        for (position in positions) {
            val key = BlockEntityPosition(position.x, position.y, position.z)
            val live = liveEntities[position]
            val value = if (live != null) {
                IdentityBlockEntityMembershipValue(live)
            } else {
                val pending = chunk.getBlockEntityNbt(position)
                    ?: error("Block entity position $position has neither a live instance nor pending NBT")
                PendingBlockEntityNbtValue(pending.copy())
            }
            check(members.put(key, value) == null) {
                "Duplicate block entity position in chunk membership snapshot: $position"
            }
        }

        check(members.size == positions.size) {
            "Block entity membership changed while its snapshot was being captured"
        }

        return members
    }

    private class PendingBlockEntityNbtValue(
        private val snapshot: CompoundTag,
    ) : BlockEntityMembershipValue {
        override fun sameAs(other: BlockEntityMembershipValue): Boolean =
            other is PendingBlockEntityNbtValue && snapshot == other.snapshot
    }
}
