package dev.chunkover.topology.loader

import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Deterministic owner-thread publication tests for results that finish after
 * their chunk lifecycle has changed. These exercise the JVM publication gate;
 * native scheduler cancellation is covered separately by ABI integration tests.
 */
class ChunkComputePublicationRaceTest {
    @Test
    fun discardsResultWhenChunkUnloadsWhileComputeIsInFlight() {
        val owner = Thread.currentThread()
        val protocol = OwnerThreadCommitProtocol(owner)
        val generation = AtomicReference<Long?>(41L)
        val future = CompletableFuture<List<Int>>()
        val snapshotReads = AtomicInteger()
        val publications = AtomicInteger()

        future.whenComplete { _, failure ->
            check(failure == null)
            val result = protocol.commitIfCurrent(
                revision = ChunkSnapshotRevision(41L, intArrayOf(1, 2, 3)),
                currentGeneration = { generation.get() },
                currentBlockStateIds = {
                    snapshotReads.incrementAndGet()
                    intArrayOf(1, 2, 3)
                },
                operation = { publications.incrementAndGet() },
            )
            assertEquals(OwnerThreadCommitResult.STALE, result)
        }

        // The computation is outstanding; unload invalidates its generation.
        generation.set(null)
        future.complete(listOf(7, 8, 9))

        assertEquals(0, snapshotReads.get(), "stale generation must be rejected before recapturing")
        assertEquals(0, publications.get(), "unloaded chunk result must never be published")
    }

    @Test
    fun discardsQueuedResultAfterSameCoordinatesAreReloaded() {
        val protocol = OwnerThreadCommitProtocol(Thread.currentThread())
        val generation = AtomicReference<Long?>(41L)
        val future = CompletableFuture<List<Int>>()
        val snapshotReads = AtomicInteger()
        val publications = AtomicInteger()

        future.whenComplete { _, failure ->
            check(failure == null)
            val result = protocol.commitIfCurrent(
                revision = ChunkSnapshotRevision(41L, intArrayOf(1, 2, 3)),
                currentGeneration = { generation.get() },
                currentBlockStateIds = {
                    snapshotReads.incrementAndGet()
                    intArrayOf(1, 2, 3)
                },
                operation = { publications.incrementAndGet() },
            )
            assertEquals(OwnerThreadCommitResult.STALE, result)
        }

        // Simulate unload followed by a new chunk instance at identical coordinates.
        generation.set(null)
        generation.set(42L)
        future.complete(listOf(7, 8, 9))

        assertEquals(0, snapshotReads.get(), "old generation must not inspect the replacement chunk")
        assertEquals(0, publications.get(), "old result must not publish into the replacement chunk")
    }
}
