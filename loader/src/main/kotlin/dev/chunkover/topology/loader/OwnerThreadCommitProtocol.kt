package dev.chunkover.topology.loader

/** Result of attempting to publish a computation against an owner-thread snapshot. */
public enum class OwnerThreadCommitResult {
    COMMITTED,
    STALE,
    INSUFFICIENT_REVISION,
}

/**
 * Serializes revision validation and publication on one designated owner thread.
 *
 * Generation is read lazily on the owner thread, both before and after the
 * snapshot read. Validation callbacks and publication are synchronous and
 * must not yield or mutate protected state. Recursive entry is rejected.
 *
 * This is a validation gate, not a Minecraft mutation tracker: callers must
 * provide a revision covering every input read by their workload.
 */
public class OwnerThreadCommitProtocol(
    private val ownerThread: Thread,
) {
    private var commitInProgress: Boolean = false

    /** Validates a composed revision using its sealed, trusted providers. */
    public fun <T> commitIfCurrent(
        revision: CompositeChunkRevision,
        currentGeneration: () -> Long?,
        currentBlockStateIds: () -> IntArray,
        requiredComponents: Set<ChunkRevisionComponent> = setOf(ChunkRevisionComponent.BLOCK_STATES),
        additionalRevisionIsCurrent: () -> Boolean = { true },
        operation: () -> T,
    ): OwnerThreadCommitResult = commitIfCurrentInternal(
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

    /** Backwards-compatible entry point for the block-state-only token. */
    public fun <T> commitIfCurrent(
        revision: ChunkSnapshotRevision,
        currentGeneration: () -> Long?,
        currentBlockStateIds: () -> IntArray,
        requiredComponents: Set<ChunkRevisionComponent> = setOf(ChunkRevisionComponent.BLOCK_STATES),
        additionalRevisionIsCurrent: () -> Boolean = { true },
        operation: () -> T,
    ): OwnerThreadCommitResult = commitIfCurrentInternal(
        revision = revision,
        currentGeneration = currentGeneration,
        currentBlockStateIds = currentBlockStateIds,
        requiredComponents = requiredComponents,
        additionalRevisionIsCurrent = additionalRevisionIsCurrent,
        baseRevisionIsCurrent = revision::matches,
        operation = operation,
    )

    private fun <T> commitIfCurrentInternal(
        revision: ChunkSnapshotRevision,
        currentGeneration: () -> Long?,
        currentBlockStateIds: () -> IntArray,
        requiredComponents: Set<ChunkRevisionComponent>,
        additionalRevisionIsCurrent: () -> Boolean,
        baseRevisionIsCurrent: (Long?, IntArray) -> Boolean,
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

            // Run supplemental callbacks before the final block-state read.
            // A callback is required to be read-only, but validating the snapshot
            // afterwards also rejects accidental block-state mutation by a guard.
            // Supplemental checks cannot increase declared coverage.
            if (!additionalRevisionIsCurrent()) {
                return OwnerThreadCommitResult.STALE
            }

            val currentSnapshot = currentBlockStateIds()
            val generationAfterRead = currentGeneration()
            if (generationAfterRead != generationBeforeRead ||
                !baseRevisionIsCurrent(generationAfterRead, currentSnapshot)
            ) {
                return OwnerThreadCommitResult.STALE
            }

            operation().let { Unit }
            return OwnerThreadCommitResult.COMMITTED
        } finally {
            commitInProgress = false
        }
    }
}
