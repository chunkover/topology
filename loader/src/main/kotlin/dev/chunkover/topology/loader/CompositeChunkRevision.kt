package dev.chunkover.topology.loader

/**
 * A composition of trusted revision providers and supplemental invalidation
 * checks. Supplemental checks deliberately contribute no coverage.
 *
 * The provider contract is sealed and module-internal. Until another concrete
 * provider has audited capture, mutation coverage, and revalidation, this
 * composition can only represent block-state coverage.
 */
public class CompositeChunkRevision private constructor(
    public val base: ChunkSnapshotRevision,
    private val providers: List<ChunkRevisionProvider>,
    private val supplementalChecks: List<() -> Boolean>,
) {
    /** Coverage is derived only from trusted providers, never supplemental checks. */
    public val coverage: ChunkRevisionCoverage
        get() = ChunkRevisionCoverage(providers.mapTo(linkedSetOf()) { it.component })

    /** Returns a new composition with one additional invalidation check. */
    public fun withSupplementalCheck(check: () -> Boolean): CompositeChunkRevision =
        CompositeChunkRevision(base, providers, supplementalChecks + check)

    internal fun matchesBase(
        currentGeneration: Long?,
        currentBlockStateIds: IntArray,
    ): Boolean = providers.all { it.matches(currentGeneration, currentBlockStateIds) }

    internal fun supplementalChecksAreCurrent(): Boolean =
        supplementalChecks.all { it() }

    public companion object {
        public fun of(base: ChunkSnapshotRevision): CompositeChunkRevision =
            CompositeChunkRevision(
                base = base,
                providers = listOf(BlockStateRevisionProvider(base)),
                supplementalChecks = emptyList(),
            )
    }
}
