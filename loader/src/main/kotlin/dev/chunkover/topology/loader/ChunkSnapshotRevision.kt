package dev.chunkover.topology.loader

/**
 * Exact revision token for a captured block-state snapshot.
 *
 * The caller transfers ownership of [blockStateIds] to this token and must not
 * mutate the array after construction. The array is retained for an exact
 * content comparison when a result returns to the Minecraft owner thread.
 *
 * This validates block-state identity plus the chunk load generation. It does
 * not represent block entities, entities, biomes, lighting, or other chunk data.
 */
public class ChunkSnapshotRevision(
    public val generation: Long,
    private val blockStateIds: IntArray,
) {
    /** State domains represented by this exact snapshot. */
    public val coverage: ChunkRevisionCoverage = ChunkRevisionCoverage.BLOCK_STATES_ONLY

    init {
        require(generation > 0) { "chunk generation must be positive" }
    }

    /**
     * Returns true only if the chunk is still in the same load generation and
     * every block-state ID is byte-for-byte equivalent to the captured snapshot.
     */
    public fun matches(currentGeneration: Long?, currentBlockStateIds: IntArray): Boolean =
        currentGeneration == generation && blockStateIds.contentEquals(currentBlockStateIds)
}
