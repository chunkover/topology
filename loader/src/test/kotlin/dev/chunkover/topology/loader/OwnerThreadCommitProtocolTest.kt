package dev.chunkover.topology.loader

import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class OwnerThreadCommitProtocolTest {
    @Test
    fun commitsOnlyAfterGenerationAndSnapshotValidation() {
        val protocol = OwnerThreadCommitProtocol(Thread.currentThread())
        val revision = ChunkSnapshotRevision(3, intArrayOf(1, 2, 3))
        var committed = 0

        val result = protocol.commitIfCurrent(
            revision = revision,
            currentGeneration = 3,
            currentBlockStateIds = { intArrayOf(1, 2, 3) },
            operation = { committed++ },
        )

        assertEquals(OwnerThreadCommitResult.COMMITTED, result)
        assertEquals(1, committed)
    }

    @Test
    fun skipsOperationWhenGenerationOrSnapshotIsStale() {
        val protocol = OwnerThreadCommitProtocol(Thread.currentThread())
        val revision = ChunkSnapshotRevision(3, intArrayOf(1, 2, 3))
        var snapshotReads = 0
        var commits = 0

        val unloaded = protocol.commitIfCurrent(
            revision, null,
            currentBlockStateIds = { snapshotReads++; intArrayOf(1, 2, 3) },
            operation = { commits++ },
        )
        val changed = protocol.commitIfCurrent(
            revision, 3,
            currentBlockStateIds = { snapshotReads++; intArrayOf(1, 2, 4) },
            operation = { commits++ },
        )

        assertEquals(OwnerThreadCommitResult.STALE, unloaded)
        assertEquals(OwnerThreadCommitResult.STALE, changed)
        assertEquals(1, snapshotReads, "generation mismatch must avoid an unnecessary snapshot read")
        assertEquals(0, commits)
    }

    @Test
    fun rejectsValidationAndCommitFromAnotherThread() {
        val owner = Thread.currentThread()
        val protocol = OwnerThreadCommitProtocol(owner)
        val revision = ChunkSnapshotRevision(1, intArrayOf(7))
        val failure = AtomicReference<Throwable?>()

        val other = thread {
            failure.set(
                runCatching {
                    protocol.commitIfCurrent(
                        revision, 1,
                        currentBlockStateIds = { intArrayOf(7) },
                        operation = {},
                    )
                }.exceptionOrNull(),
            )
        }
        other.join()

        assertEquals(
            "owner-thread commit attempted from a non-owner thread",
            failure.get()?.message,
        )
    }

    @Test
    fun propagatesCommitFailureWithoutReportingSuccess() {
        val protocol = OwnerThreadCommitProtocol(Thread.currentThread())
        val revision = ChunkSnapshotRevision(1, intArrayOf(7))

        assertFailsWith<IllegalStateException> {
            protocol.commitIfCurrent(
                revision, 1,
                currentBlockStateIds = { intArrayOf(7) },
                operation = { error("commit failed") },
            )
        }
    }
}
