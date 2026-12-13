package dev.chunkover.topology.fabric

import dev.chunkover.topology.loader.BlockEntityLifecycleEpochTracker
import dev.chunkover.topology.loader.BlockEntityMembershipRevision
import dev.chunkover.topology.loader.BlockEntityMembershipValue
import dev.chunkover.topology.loader.BlockEntityPosition
import net.minecraft.nbt.CompoundTag
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.chunk.LevelChunk

/**
 * Captures the complete block-entity membership index exposed by ChunkAccess:
 * instantiated BlockEntity objects plus pending packed NBT entries.
 *
 * This deliberately does not call LevelChunk.getBlockEntity(), because that
 * promotes pending data into a live object and changes the state being observed.
 * Both live and pending entries are represented by owned CompoundTag snapshots:
 * live instances are serialized with full metadata on the server thread, while
 * pending entries are copied directly. This detects persisted NBT changes, but
 * does not cover transient in-memory fields omitted by BlockEntity serialization.
 */
internal object FabricBlockEntityMembershipAdapter {
    /**
     * Captures membership only while the chunk's lifecycle epoch remains stable.
     * A null result means the chunk is not tracked or changed during capture.
     */
    fun captureTracked(
        level: ServerLevel,
        chunk: LevelChunk,
        dimension: String,
        epochs: BlockEntityLifecycleEpochTracker,
    ): BlockEntityMembershipRevision? {
        check(level.server.isSameThread) {
            "Block-entity membership revisions must be captured on the server thread"
        }
        val before = epochs.currentEpoch(dimension, chunk.pos.x, chunk.pos.z) ?: return null
        val revision = capture(level, chunk, before)
        val after = epochs.currentEpoch(dimension, chunk.pos.x, chunk.pos.z)
        return revision.takeIf { after == before }
    }

    /**
     * Revalidates membership and its lifecycle epoch on the server thread.
     * This is an invalidation check, not complete BLOCK_ENTITIES coverage.
     */
    fun matchesTracked(
        level: ServerLevel,
        chunk: LevelChunk,
        dimension: String,
        epochs: BlockEntityLifecycleEpochTracker,
        revision: BlockEntityMembershipRevision,
    ): Boolean {
        check(level.server.isSameThread) {
            "Block-entity membership revisions must be revalidated on the server thread"
        }
        val before = epochs.currentEpoch(dimension, chunk.pos.x, chunk.pos.z) ?: return false
        if (!matches(level, chunk, revision, before)) return false
        return epochs.currentEpoch(dimension, chunk.pos.x, chunk.pos.z) == before
    }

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
                PersistedBlockEntityNbtValue(live.saveWithFullMetadata(level.registryAccess()))
            } else {
                val pending = chunk.getBlockEntityNbt(position)
                    ?: error("Block entity position $position has neither a live instance nor pending NBT")
                PersistedBlockEntityNbtValue(pending.copy())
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

    private class PersistedBlockEntityNbtValue(
        private val snapshot: CompoundTag,
    ) : BlockEntityMembershipValue {
        init {
            // Keep an owned copy even when the serializer returns a mutable tag.
            // This prevents subsequent mutations from rewriting the revision.
        }

        override fun sameAs(other: BlockEntityMembershipValue): Boolean =
            other is PersistedBlockEntityNbtValue && snapshot == other.snapshot
    }
}
