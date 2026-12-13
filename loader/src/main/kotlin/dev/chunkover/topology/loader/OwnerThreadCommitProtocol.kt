package dev.chunkover.topology.loader

/**
 * Result of attempting to publish a computation against an owner-thread snapshot.
 */
public enum class OwnerThreadCommitResult {
    COMMITTED,
    STALE,
    INSUFFICIENT_REVISION,
}

/**
 * Serializes revision validation and publication on one designated owner thread.
 *
 * Generation is read lazily on the owner thread, both before and after the
 * snapshot read. This prevents a caller from accidentally passing a generation
 * captured earlier on another path and makes the validation boundary explicit.
 * The snapshot reader and operation are synchronous and must not yield or
 * schedule work that can re-enter the protected state.
 *
 * This is still a generic validation gate, not a Minecraft mutation tracker:
 * callers are responsible for supplying a revision that covers every input
 * read by their workload.
 */
public class OwnerThreadCommitProtocol(
    private val ownerThread: Thread,
) {
    // All entry points are restricted to one thread. This guard prevents a
    // validation callback or publication action from recursively entering the
    // same protocol and interleaving a second validation/commit window.
    private var commitInProgress: Boolean = false
    /**
     * Validates a composite revision. Supplemental checks can only reject a
     * result; their presence never increases the captured component coverage.
     */
    public fun <T> commitIfCurrent(
        revision: CompositeChunkRevision,
        currentGeneration: () -> Long?,
        currentBlockStateIds: () -> IntArray,
        requiredComponents: Set<ChunkRevisionComponent> = setOf(ChunkRevisionComponent.BLOCK_STATES),
        additionalRevisionIsCurrent: () -> Boolean = { true },
        operation: () -> T,
    ): OwnerThreadCommitResult = commitIfCurrent(
        revision = revision.base,
        currentGeneration = currentGeneration,
        currentBlockStateIds = currentBlockStateIds,
        requiredComponents = requiredComponents,
        additionalRevisionIsCurrent = {
            revision.supplementalChecksAreCurrent() && additionalRevisionIsCurrent()
        },
        baseRevisionIsCurrent = revision::matchesBase,
        operation = operation,
    )

    public fun <T> commitIfCurrent(
        revision: ChunkSnapshotRevision,
        currentGeneration: () -> Long?,
        currentBlockStateIds: () -> IntArray,
        requiredComponents: Set<ChunkRevisionComponent> = setOf(ChunkRevisionComponent.BLOCK_STATES),
        additionalRevisionIsCurrent: () -> Boolean = { true },
        baseRevisionIsCurrent: ((Long?, IntArray) -> Boolean)? = null,
        operation: () -> T,
    ): OwnerThreadCommitResult {
        check(Thread.currentThread() === ownerThread) {
            "owner-thread commit attempted from a non-owner thread"
        }
        check(!commitInProgress) {
            "reentrant owner-thread commit attempted"
        }

        commitInProgress = true
        try {
            if (!revision.coverage.supports(requiredComponents)) {
                return OwnerThreadCommitResult.INSUFFICIENT_REVISION
            }

            val generationBeforeRead = currentGeneration()
            if (generationBeforeRead != revision.generation) {
                return OwnerThreadCommitResult.STALE
            }

            val currentSnapshot = currentBlockStateIds()
            // Workload-specific immutable revisions (for example, a separately
            // captured Block Entity membership token) are checked inside the same
            // owner-thread validation window. This callback must not mutate or yield.
            if (!additionalRevisionIsCurrent()) {
                return OwnerThreadCommitResult.STALE
            }

            val generationAfterRead = currentGeneration()
            val baseRevisionMatches = baseRevisionIsCurrent?.invoke(
                generationAfterRead,
                currentSnapshot,
            ) ?: revision.matches(generationAfterRead, currentSnapshot)
            if (generationAfterRead != generationBeforeRead || !baseRevisionMatches) {
                return OwnerThreadCommitResult.STALE
            }

            operation()
            return OwnerThreadCommitResult.COMMITTED
        } finally {
            commitInProgress = false
        }
    }
}
