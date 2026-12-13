package dev.chunkover.topology.loader

/**
 * Result of attempting to publish a computation against an owner-thread snapshot.
 */
public enum class OwnerThreadCommitResult {
    COMMITTED,
    STALE,
}

/**
 * Serializes validation and publication on one designated owner thread.
 *
 * The current implementation is a generic commit gate: callers supply the
 * current generation and a lazy snapshot reader, then perform a short action
 * only after exact revision validation. It does not itself mutate Minecraft
 * state, track arbitrary mutation paths, or make off-thread access safe.
 *
 * Construct this on the thread that owns the protected state. The snapshot
 * reader and commit action are both invoked synchronously on that same thread.
 */
public class OwnerThreadCommitProtocol(
    private val ownerThread: Thread,
) {
    public fun <T> commitIfCurrent(
        revision: ChunkSnapshotRevision,
        currentGeneration: Long?,
        currentBlockStateIds: () -> IntArray,
        operation: () -> T,
    ): OwnerThreadCommitResult {
        check(Thread.currentThread() === ownerThread) {
            "owner-thread commit attempted from a non-owner thread"
        }

        if (currentGeneration != revision.generation) {
            return OwnerThreadCommitResult.STALE
        }
        if (!revision.matches(currentGeneration, currentBlockStateIds())) {
            return OwnerThreadCommitResult.STALE
        }

        operation()
        return OwnerThreadCommitResult.COMMITTED
    }
}
