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
        var generationReads = 0

        val result = protocol.commitIfCurrent(
            revision = revision,
            currentGeneration = { generationReads++; 3 },
            currentBlockStateIds = { intArrayOf(1, 2, 3) },
            operation = { committed++ },
        )

        assertEquals(OwnerThreadCommitResult.COMMITTED, result)
        assertEquals(1, committed)
        assertEquals(2, generationReads, "generation must bracket the snapshot read")
    }

    @Test
    fun skipsSnapshotReadWhenGenerationIsAlreadyStale() {
        val protocol = OwnerThreadCommitProtocol(Thread.currentThread())
        val revision = ChunkSnapshotRevision(3, intArrayOf(1, 2, 3))
        var snapshotReads = 0
        var commits = 0

        val result = protocol.commitIfCurrent(
            revision = revision,
            currentGeneration = { null },
            currentBlockStateIds = { snapshotReads++; intArrayOf(1, 2, 3) },
            operation = { commits++ },
        )

        assertEquals(OwnerThreadCommitResult.STALE, result)
        assertEquals(0, snapshotReads)
        assertEquals(0, commits)
    }

    @Test
    fun rejectsGenerationChangeAcrossSnapshotRead() {
        val protocol = OwnerThreadCommitProtocol(Thread.currentThread())
        val revision = ChunkSnapshotRevision(3, intArrayOf(1, 2, 3))
        var generationReads = 0
        var commits = 0

        val result = protocol.commitIfCurrent(
            revision = revision,
            currentGeneration = { if (generationReads++ == 0) 3 else 4 },
            currentBlockStateIds = { intArrayOf(1, 2, 3) },
            operation = { commits++ },
        )

        assertEquals(OwnerThreadCommitResult.STALE, result)
        assertEquals(2, generationReads)
        assertEquals(0, commits)
    }

    @Test
    fun rejectsChangedSnapshot() {
        val protocol = OwnerThreadCommitProtocol(Thread.currentThread())
        val revision = ChunkSnapshotRevision(3, intArrayOf(1, 2, 3))
        var commits = 0

        val result = protocol.commitIfCurrent(
            revision,
            currentGeneration = { 3 },
            currentBlockStateIds = { intArrayOf(1, 2, 4) },
            operation = { commits++ },
        )

        assertEquals(OwnerThreadCommitResult.STALE, result)
        assertEquals(0, commits)
    }

    @Test
    fun rejectsWhenAdditionalWorkloadRevisionIsStale() {
        val protocol = OwnerThreadCommitProtocol(Thread.currentThread())
        val revision = ChunkSnapshotRevision(3, intArrayOf(1, 2, 3))
        val calls = mutableListOf<String>()
        var commits = 0

        val result = protocol.commitIfCurrent(
            revision = revision,
            currentGeneration = { calls += "generation"; 3 },
            currentBlockStateIds = { calls += "block-states"; intArrayOf(1, 2, 3) },
            additionalRevisionIsCurrent = {
                calls += "additional-revision"
                false
            },
            operation = { commits++ },
        )

        assertEquals(OwnerThreadCommitResult.STALE, result)
        assertEquals(
            listOf("generation", "additional-revision", "block-states"),
            calls,
        )
        assertEquals(0, commits)
    }


    @Test
    fun finalBlockStateSnapshotIsReadAfterSupplementalGuards() {
        val protocol = OwnerThreadCommitProtocol(Thread.currentThread())
        val revision = ChunkSnapshotRevision(3, intArrayOf(1, 2, 3))
        var currentIds = intArrayOf(1, 2, 3)
        var commits = 0

        val result = protocol.commitIfCurrent(
            revision = revision,
            currentGeneration = { 3 },
            currentBlockStateIds = { currentIds.copyOf() },
            additionalRevisionIsCurrent = {
                // Even an incorrectly mutating guard cannot make an old snapshot
                // appear current because the final snapshot is captured afterwards.
                currentIds = intArrayOf(1, 2, 4)
                true
            },
            operation = { commits++ },
        )

        assertEquals(OwnerThreadCommitResult.STALE, result)
        assertEquals(0, commits)
    }

    @Test
    fun failedSupplementalGuardSkipsFinalBlockStateSnapshot() {
        val protocol = OwnerThreadCommitProtocol(Thread.currentThread())
        val revision = ChunkSnapshotRevision(3, intArrayOf(1, 2, 3))
        var snapshotReads = 0
        var commits = 0

        val result = protocol.commitIfCurrent(
            revision = revision,
            currentGeneration = { 3 },
            currentBlockStateIds = { snapshotReads++; intArrayOf(1, 2, 3) },
            additionalRevisionIsCurrent = { false },
            operation = { commits++ },
        )

        assertEquals(OwnerThreadCommitResult.STALE, result)
        assertEquals(0, snapshotReads)
        assertEquals(0, commits)
    }

    @Test
    fun validatesAdditionalWorkloadRevisionBeforeCommit() {
        val protocol = OwnerThreadCommitProtocol(Thread.currentThread())
        val revision = ChunkSnapshotRevision(3, intArrayOf(1, 2, 3))
        var additionalChecks = 0
        var commits = 0

        val result = protocol.commitIfCurrent(
            revision = revision,
            currentGeneration = { 3 },
            currentBlockStateIds = { intArrayOf(1, 2, 3) },
            additionalRevisionIsCurrent = {
                additionalChecks++
                true
            },
            operation = { commits++ },
        )

        assertEquals(OwnerThreadCommitResult.COMMITTED, result)
        assertEquals(1, additionalChecks)
        assertEquals(1, commits)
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
                        revision,
                        currentGeneration = { 1 },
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
    fun refusesWorkloadsWhoseRevisionRequiresUncapturedState() {
        val protocol = OwnerThreadCommitProtocol(Thread.currentThread())
        val revision = ChunkSnapshotRevision(1, intArrayOf(7))
        var generationReads = 0
        var snapshotReads = 0
        var commits = 0
        val result = protocol.commitIfCurrent(
            revision = revision,
            currentGeneration = { generationReads++; 1 },
            currentBlockStateIds = { snapshotReads++; intArrayOf(7) },
            requiredComponents = setOf(ChunkRevisionComponent.BLOCK_STATES, ChunkRevisionComponent.BLOCK_ENTITIES),
            additionalRevisionIsCurrent = { true },
            operation = { commits++ },
        )
        assertEquals(OwnerThreadCommitResult.INSUFFICIENT_REVISION, result)
        assertEquals(0, generationReads)
        assertEquals(0, snapshotReads)
        assertEquals(0, commits)
    }

    @Test
    fun supplementalRevisionGuardCannotPromoteMissingCoverage() {
        val protocol = OwnerThreadCommitProtocol(Thread.currentThread())
        val revision = ChunkSnapshotRevision(1, intArrayOf(7))
        var guardChecks = 0
        var commits = 0

        val result = protocol.commitIfCurrent(
            revision = revision,
            currentGeneration = { error("coverage must be checked before generation") },
            currentBlockStateIds = { error("coverage must be checked before snapshot") },
            requiredComponents = setOf(
                ChunkRevisionComponent.BLOCK_STATES,
                ChunkRevisionComponent.BLOCK_ENTITIES,
            ),
            additionalRevisionIsCurrent = {
                guardChecks++
                true
            },
            operation = { commits++ },
        )

        assertEquals(OwnerThreadCommitResult.INSUFFICIENT_REVISION, result)
        assertEquals(0, guardChecks)
        assertEquals(0, commits)
    }

    @Test
    fun compositeRevisionCombinesGuardsWithoutIncreasingCoverage() {
        val protocol = OwnerThreadCommitProtocol(Thread.currentThread())
        val base = ChunkSnapshotRevision(1, intArrayOf(7))
        var commits = 0
        var secondGuardCalls = 0
        val composite = CompositeChunkRevision.of(base)
            .withSupplementalCheck { true }
            .withSupplementalCheck { secondGuardCalls++; false }

        assertEquals(
            setOf(ChunkRevisionComponent.BLOCK_ENTITIES),
            composite.coverage.missingFor(setOf(
                ChunkRevisionComponent.BLOCK_STATES,
                ChunkRevisionComponent.BLOCK_ENTITIES,
            )),
        )

        val result = protocol.commitIfCurrent(
            composite,
            currentGeneration = { 1 },
            currentBlockStateIds = { intArrayOf(7) },
            operation = { commits++ },
        )

        assertEquals(OwnerThreadCommitResult.STALE, result)
        assertEquals(1, secondGuardCalls)
        assertEquals(0, commits)
    }

    @Test
    fun compositeProviderRevalidatesExactBlockStateSnapshot() {
        val protocol = OwnerThreadCommitProtocol(Thread.currentThread())
        val composite = CompositeChunkRevision.of(ChunkSnapshotRevision(5, intArrayOf(8, 9)))
        var commits = 0

        val result = protocol.commitIfCurrent(
            composite,
            currentGeneration = { 5 },
            currentBlockStateIds = { intArrayOf(8, 10) },
            operation = { commits++ },
        )

        assertEquals(OwnerThreadCommitResult.STALE, result)
        assertEquals(0, commits)
        assertEquals(
            emptySet(),
            composite.coverage.missingFor(setOf(ChunkRevisionComponent.BLOCK_STATES)),
        )
        assertEquals(
            setOf(ChunkRevisionComponent.BLOCK_ENTITIES),
            composite.coverage.missingFor(setOf(ChunkRevisionComponent.BLOCK_ENTITIES)),
        )
    }

    @Test
    fun compositeRevisionRejectsUnsupportedCoverageBeforeRunningGuards() {
        val protocol = OwnerThreadCommitProtocol(Thread.currentThread())
        val composite = CompositeChunkRevision.of(ChunkSnapshotRevision(2, intArrayOf(4)))
            .withSupplementalCheck { error("supplemental guard must not run") }
        var generationReads = 0
        var snapshotReads = 0
        var commits = 0

        val result = protocol.commitIfCurrent(
            composite,
            currentGeneration = { generationReads++; 2 },
            currentBlockStateIds = { snapshotReads++; intArrayOf(4) },
            requiredComponents = setOf(
                ChunkRevisionComponent.BLOCK_STATES,
                ChunkRevisionComponent.BLOCK_ENTITIES,
            ),
            operation = { commits++ },
        )

        assertEquals(OwnerThreadCommitResult.INSUFFICIENT_REVISION, result)
        assertEquals(0, generationReads)
        assertEquals(0, snapshotReads)
        assertEquals(0, commits)
    }

    @Test
    fun compositeRevisionStopsAtFirstFailedSupplementalGuard() {
        val protocol = OwnerThreadCommitProtocol(Thread.currentThread())
        var laterGuardCalls = 0
        var commits = 0
        val composite = CompositeChunkRevision.of(ChunkSnapshotRevision(3, intArrayOf(1)))
            .withSupplementalCheck { false }
            .withSupplementalCheck { laterGuardCalls++; true }

        val result = protocol.commitIfCurrent(
            composite,
            currentGeneration = { 3 },
            currentBlockStateIds = { intArrayOf(1) },
            operation = { commits++ },
        )

        assertEquals(OwnerThreadCommitResult.STALE, result)
        assertEquals(0, laterGuardCalls)
        assertEquals(0, commits)
    }

    @Test
    fun compositeRevisionGuardExceptionReleasesCommitGate() {
        val protocol = OwnerThreadCommitProtocol(Thread.currentThread())
        val revision = CompositeChunkRevision.of(ChunkSnapshotRevision(4, intArrayOf(2)))
            .withSupplementalCheck { error("guard failure") }

        assertFailsWith<IllegalStateException> {
            protocol.commitIfCurrent(
                revision,
                currentGeneration = { 4 },
                currentBlockStateIds = { intArrayOf(2) },
                operation = {},
            )
        }

        val recovered = protocol.commitIfCurrent(
            CompositeChunkRevision.of(ChunkSnapshotRevision(4, intArrayOf(2))),
            currentGeneration = { 4 },
            currentBlockStateIds = { intArrayOf(2) },
            operation = {},
        )
        assertEquals(OwnerThreadCommitResult.COMMITTED, recovered)
    }

    @Test
    fun compositeRevisionChecksAllSupplementalGuardsBeforeCommit() {
        val protocol = OwnerThreadCommitProtocol(Thread.currentThread())
        val composite = CompositeChunkRevision.of(ChunkSnapshotRevision(2, intArrayOf(4)))
            .withSupplementalCheck { true }
            .withSupplementalCheck { true }
        var commits = 0

        val result = protocol.commitIfCurrent(
            composite,
            currentGeneration = { 2 },
            currentBlockStateIds = { intArrayOf(4) },
            operation = { commits++ },
        )

        assertEquals(OwnerThreadCommitResult.COMMITTED, result)
        assertEquals(1, commits)
    }

    @Test
    fun propagatesAdditionalRevisionFailureWithoutRunningCommit() {
        val protocol = OwnerThreadCommitProtocol(Thread.currentThread())
        val revision = ChunkSnapshotRevision(1, intArrayOf(7))
        var commits = 0

        assertFailsWith<IllegalStateException> {
            protocol.commitIfCurrent(
                revision = revision,
                currentGeneration = { 1 },
                currentBlockStateIds = { intArrayOf(7) },
                additionalRevisionIsCurrent = { error("revision capture failed") },
                operation = { commits++ },
            )
        }
        assertEquals(0, commits)
    }

    @Test
    fun rejectsReentrantCommitFromAdditionalRevisionValidation() {
        val protocol = OwnerThreadCommitProtocol(Thread.currentThread())
        val revision = ChunkSnapshotRevision(1, intArrayOf(7))
        var commits = 0

        assertFailsWith<IllegalStateException> {
            protocol.commitIfCurrent(
                revision,
                currentGeneration = { 1 },
                currentBlockStateIds = { intArrayOf(7) },
                additionalRevisionIsCurrent = {
                    protocol.commitIfCurrent(
                        revision,
                        currentGeneration = { 1 },
                        currentBlockStateIds = { intArrayOf(7) },
                        operation = { commits++ },
                    )
                    true
                },
                operation = { commits++ },
            )
        }
        assertEquals(0, commits)

        // The guard is released after failure, so a later independent attempt works.
        val recovered = protocol.commitIfCurrent(
            revision,
            currentGeneration = { 1 },
            currentBlockStateIds = { intArrayOf(7) },
            operation = { commits++ },
        )
        assertEquals(OwnerThreadCommitResult.COMMITTED, recovered)
        assertEquals(1, commits)
    }

    @Test
    fun propagatesCommitFailureWithoutReportingSuccess() {
        val protocol = OwnerThreadCommitProtocol(Thread.currentThread())
        val revision = ChunkSnapshotRevision(1, intArrayOf(7))

        assertFailsWith<IllegalStateException> {
            protocol.commitIfCurrent(
                revision,
                currentGeneration = { 1 },
                currentBlockStateIds = { intArrayOf(7) },
                operation = { error("commit failed") },
            )
        }
    }
}
