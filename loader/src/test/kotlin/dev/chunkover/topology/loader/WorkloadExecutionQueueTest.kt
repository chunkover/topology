package dev.chunkover.topology.loader

import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WorkloadExecutionQueueTest {
    private fun binding(id: String, published: MutableList<String>): WorkloadExecutionBinding {
        val descriptor = WorkloadDescriptor(
            id = id,
            requiredRevisionComponents = setOf(ChunkRevisionComponent.BLOCK_STATES),
            determinism = WorkloadDeterminism.BITWISE,
        )
        val definition = WorkloadDefinition(
            descriptor,
            WorkloadSnapshotProvider<Unit, Int> {
                WorkloadCapture(
                    7,
                    CompositeChunkRevision.of(ChunkSnapshotRevision(1L, intArrayOf(7))),
                )
            },
            WorkloadComputer<Int, Int> { it + 1 },
        )
        return WorkloadExecutionBinding.create(
            definition = definition,
            context = Unit,
            isCurrent = { true },
            publish = { published += id },
        )
    }

    @Test
    fun queuedBatchesExecuteInFifoOrderUnderOneCoordinator() {
        val coordinator = WorkloadExecutionCoordinator(Thread.currentThread(), workerCount = 2, queueCapacity = 4)
        val queue = WorkloadExecutionQueue(coordinator, maximumPendingBatches = 2)
        val published = mutableListOf<String>()
        try {
            assertEquals(WorkloadExecutionQueue.Submission.ACCEPTED, queue.submit(listOf(binding("batch.one", published))))
            assertEquals(WorkloadExecutionQueue.Submission.ACCEPTED, queue.submit(listOf(binding("batch.two", published))))
            assertEquals(2, queue.pendingBatches())
            assertEquals(WorkloadExecutionQueue.Submission.SATURATED, queue.submit(listOf(binding("batch.three", published))))

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!queue.isEmpty() && System.nanoTime() < deadline) {
                queue.pump(WorkloadTickBudget(5_000_000L, 8, 8))
                Thread.yield()
            }

            assertTrue(queue.isEmpty())
            assertEquals(listOf("batch.one", "batch.two"), published)
            assertEquals(0, queue.pendingBatches())
        } finally {
            queue.close()
            coordinator.close()
        }
    }

    @Test
    fun emptyAndClosedSubmissionsAreReportedWithoutCreatingSessions() {
        val coordinator = WorkloadExecutionCoordinator(Thread.currentThread(), workerCount = 1, queueCapacity = 1)
        val queue = WorkloadExecutionQueue(coordinator)
        try {
            assertEquals(WorkloadExecutionQueue.Submission.EMPTY, queue.submit(emptyList()))
            queue.close()
            assertEquals(WorkloadExecutionQueue.Submission.CLOSED, queue.submit(emptyList()))
            assertTrue(queue.isEmpty())
        } finally {
            queue.close()
            coordinator.close()
        }
    }

    @Test
    fun invalidDependencyGraphsAreRejectedBeforeQueueing() {
        val coordinator = WorkloadExecutionCoordinator(Thread.currentThread(), workerCount = 1, queueCapacity = 1)
        val queue = WorkloadExecutionQueue(coordinator)
        val descriptor = WorkloadDescriptor(
            id = "batch.dependent",
            requiredRevisionComponents = setOf(ChunkRevisionComponent.BLOCK_STATES),
            determinism = WorkloadDeterminism.BITWISE,
            dependencies = setOf("batch.missing"),
        )
        val definition = WorkloadDefinition(
            descriptor,
            WorkloadSnapshotProvider<Unit, Int> {
                WorkloadCapture(1, CompositeChunkRevision.of(ChunkSnapshotRevision(1L, intArrayOf(1))))
            },
            WorkloadComputer<Int, Int> { it },
        )
        val invalid = WorkloadExecutionBinding.create(
            definition = definition,
            context = Unit,
            isCurrent = { true },
            publish = {},
        )
        try {
            assertEquals(WorkloadExecutionQueue.Submission.INVALID, queue.submit(listOf(invalid)))
            assertEquals(0, queue.pendingBatches())
        } finally {
            queue.close()
            coordinator.close()
        }
    }

}
