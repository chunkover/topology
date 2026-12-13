package dev.chunkover.topology.loader

/**
 * A composition of one authoritative block-state revision and supplemental
 * invalidation checks.
 *
 * Supplemental checks deliberately contribute no [coverage]. They can reject
 * a stale result, but cannot make an otherwise unsupported workload eligible.
 * Each check must be synchronous, owner-thread safe, side-effect free, and
 * limited to state whose mutation contract has been audited.
 */
public class CompositeChunkRevision private constructor(
    public val base: ChunkSnapshotRevision,
    private val supplementalChecks: List<() -> Boolean>,
) {
    /** Coverage is exactly the base token's coverage; guards never add claims. */
    public val coverage: ChunkRevisionCoverage
        get() = base.coverage

    /** Returns a new composition with one additional invalidation check. */
    public fun withSupplementalCheck(check: () -> Boolean): CompositeChunkRevision =
        CompositeChunkRevision(base, supplementalChecks + check)

    internal fun supplementalChecksAreCurrent(): Boolean =
        supplementalChecks.all { it() }

    public companion object {
        public fun of(base: ChunkSnapshotRevision): CompositeChunkRevision =
            CompositeChunkRevision(base, emptyList())
    }
}
