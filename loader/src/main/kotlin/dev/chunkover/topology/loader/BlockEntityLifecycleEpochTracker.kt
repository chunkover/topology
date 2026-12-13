package dev.chunkover.topology.loader

/**
 * Tracks block-entity insertion/removal notifications for currently loaded chunks.
 *
 * This is an invalidation signal only. It does not snapshot or observe mutations
 * to a block entity's internal data and must not be treated as BLOCK_ENTITIES
 * revision coverage.
 */
public class BlockEntityLifecycleEpochTracker {
    private data class ChunkKey(val dimension: String, val x: Int, val z: Int)

    private val epochs = HashMap<ChunkKey, Long>()
    private var sequence: Long = 0

    @Synchronized
    public fun chunkLoaded(dimension: String, x: Int, z: Int): Long {
        val epoch = nextEpoch()
        epochs[ChunkKey(dimension, x, z)] = epoch
        return epoch
    }

    /**
     * Invalidates snapshots after a Fabric block-entity load/unload event.
     * Returns null when the chunk is not currently tracked.
     */
    @Synchronized
    public fun membershipChanged(dimension: String, x: Int, z: Int): Long? {
        val key = ChunkKey(dimension, x, z)
        if (key !in epochs) return null
        return nextEpoch().also { epochs[key] = it }
    }

    @Synchronized
    public fun chunkUnloaded(dimension: String, x: Int, z: Int) {
        epochs.remove(ChunkKey(dimension, x, z))
    }

    @Synchronized
    public fun currentEpoch(dimension: String, x: Int, z: Int): Long? =
        epochs[ChunkKey(dimension, x, z)]

    @Synchronized
    public fun clear() {
        epochs.clear()
    }

    private fun nextEpoch(): Long {
        sequence = Math.incrementExact(sequence)
        return sequence
    }
}
