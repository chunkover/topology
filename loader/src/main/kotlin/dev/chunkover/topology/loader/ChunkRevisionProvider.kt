package dev.chunkover.topology.loader

/**
 * A trusted source of revision coverage.
 *
 * This sealed contract is module-internal: callers cannot claim coverage by
 * implementing an arbitrary provider. A provider must pair a concrete token
 * with the corresponding owner-thread revalidation operation.
 */
internal sealed interface ChunkRevisionProvider {
    val component: ChunkRevisionComponent

    fun matches(
        currentGeneration: Long?,
        currentBlockStateIds: IntArray,
    ): Boolean
}

/** The only currently supported provider: exact block-state IDs + load generation. */
internal class BlockStateRevisionProvider(
    private val revision: ChunkSnapshotRevision,
) : ChunkRevisionProvider {
    override val component: ChunkRevisionComponent =
        ChunkRevisionComponent.BLOCK_STATES

    override fun matches(
        currentGeneration: Long?,
        currentBlockStateIds: IntArray,
    ): Boolean = revision.matches(currentGeneration, currentBlockStateIds)
}
