package dev.chunkover.topology.loader

/**
 * Tracks observed LevelChunk block-state mutation entry-point calls.
 *
 * This is an early invalidation hint, not a complete BLOCK_STATES revision
 * provider: direct section/palette writes and chunk replacement paths may
 * bypass LevelChunk#setBlockState. Exact snapshot comparison remains required
 * before publication.
 *
 * All methods are synchronized because mod callbacks may arrive from an
 * unexpected thread. Only scalar bookkeeping is performed here.
 */
public class BlockStateMutationEpochTracker {
    private data class ChunkKey(val dimension: String, val x: Int, val z: Int)

    private val epochs = HashMap<ChunkKey, Long>()
    private var sequence: Long = 0

    @Synchronized
    public fun chunkLoaded(dimension: String, x: Int, z: Int): Long {
        val epoch = nextEpoch()
        epochs[ChunkKey(dimension, x, z)] = epoch
        return epoch
    }

    /** Advances an observed mutation epoch for a currently tracked chunk. */
    @Synchronized
    public fun mutationObserved(dimension: String, x: Int, z: Int): Long? {
        val key = ChunkKey(dimension, x, z)
        if (key !in epochs) return null
        return nextEpoch().also { epochs[key] = it }
    }

    @Synchronized
    public fun chunkUnloaded(dimension: String, x: Int, z: Int) {
        epochs.remove(ChunkKey(dimension, x, z))
    }

    @Synchronized
    public fun dimensionUnloaded(dimension: String) {
        epochs.keys.removeIf { it.dimension == dimension }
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
