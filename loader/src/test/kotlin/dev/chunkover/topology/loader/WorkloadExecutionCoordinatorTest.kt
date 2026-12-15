package dev.chunkover.topology.loader

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class WorkloadExecutionCoordinatorTest {
    private fun definition(
        computer: WorkloadComputer<Int, Int> = WorkloadComputer { it * 2 },
    ) = WorkloadDefinition(
        descriptor = WorkloadDescriptor(
            id = "topology.test-workload",
            requiredRevisionComponents = setOf(ChunkRevisionComponent.BLOCK_STATES),
            determinism = WorkloadDeterminism.BITWISE,
        ),
        snapshotProvider = WorkloadSnapshotProvider<Int, Int> { context ->
            WorkloadCapture(
                context,
                CompositeChunkRevision.of(
                    ChunkSnapshotRevision(1, intArrayOf(context)),
                ),
            )
        },
        computer = computer,
    )

    @Test
    fun computesOffThreadAndPublishesOnlyWhenOwnerDrains() {
        val owner = Thread.currentThread()
        val computed = CountDownLatch(1)
        val published = mutableListOf<Int>()
        val coordinator = WorkloadExecutionCoordinator(owner, workerCount = 1, queueCapacity = 2)
        try {
            val result = coordinator.submit(
                definition(WorkloadComputer {
                    computed.countDown()
                    it * 3
                }),
                context = 7,
                isCurrent = { true },
                publish = published::add,
            )
            val accepted = assertIs<WorkloadSubmission.Accepted<Int>>(result)
            assertTrue(computed.await(5, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (accepted.task.state != WorkloadTaskState.COMPLETED && System.nanoTime() < deadline) {
                Thread.yield()
            }
            assertEquals(WorkloadTaskState.COMPLETED, accepted.task.state)
            assertEquals(emptyList(), published)
            var drained = 0
            while (drained == 0 && System.nanoTime() < deadline) {
                drained = coordinator.drainCompletions()
                Thread.yield()
            }
            assertEquals(1, drained)
            assertEquals(listOf(21), published)
            assertEquals(WorkloadTaskState.PUBLISHED, accepted.task.state)
            val metrics = accepted.task.metrics()
            assertTrue(metrics.captureDurationNanos >= 0)
            assertTrue(metrics.queueWaitNanos != null && metrics.queueWaitNanos >= 0)
            assertTrue(metrics.computeDurationNanos != null && metrics.computeDurationNanos >= 0)
            assertTrue(metrics.completionQueueWaitNanos != null && metrics.completionQueueWaitNanos >= 0)
            assertTrue(metrics.completionHandlingNanos != null && metrics.completionHandlingNanos >= 0)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun staleResultsAreDiscardedOnOwnerThread() {
        val computed = CountDownLatch(1)
        val published = mutableListOf<Int>()
        val coordinator = WorkloadExecutionCoordinator(Thread.currentThread(), 1, 1)
        try {
            val result = coordinator.submit(
                definition(WorkloadComputer {
                    computed.countDown()
                    it + 1
                }),
                9,
                isCurrent = { false },
                publish = published::add,
            )
            val task = assertIs<WorkloadSubmission.Accepted<Int>>(result).task
            assertTrue(computed.await(5, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var drained = 0
            while (drained == 0 && System.nanoTime() < deadline) {
                drained = coordinator.drainCompletions()
                Thread.yield()
            }
            assertEquals(1, drained)
            assertEquals(WorkloadTaskState.STALE, task.state)
            assertEquals(emptyList(), published)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun deferredValidationResumesOnlyOnTheNextOwnerDrain() {
        val computed = CountDownLatch(1)
        val published = mutableListOf<Int>()
        var validationPasses = 0
        val coordinator = WorkloadExecutionCoordinator(Thread.currentThread(), 1, 1)
        try {
            val result = coordinator.submitWithDeferredValidation(
                definition(WorkloadComputer {
                    computed.countDown()
                    it + 10
                }),
                context = 5,
                validate = {
                    validationPasses++
                    if (validationPasses == 1) WorkloadValidationResult.DEFERRED
                    else WorkloadValidationResult.CURRENT
                },
                publish = published::add,
            )
            val task = assertIs<WorkloadSubmission.Accepted<Int>>(result).task
            assertTrue(computed.await(5, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (task.state != WorkloadTaskState.COMPLETED && System.nanoTime() < deadline) {
                Thread.yield()
            }

            assertEquals(1, coordinator.drainCompletions(maximum = 8))
            assertEquals(1, validationPasses)
            assertEquals(WorkloadTaskState.COMPLETED, task.state)
            assertEquals(emptyList(), published)
            assertEquals(1, coordinator.loadSnapshot().pendingCompletions)

            assertEquals(1, coordinator.drainCompletions(maximum = 8))
            assertEquals(2, validationPasses)
            assertEquals(listOf(15), published)
            assertEquals(WorkloadTaskState.PUBLISHED, task.state)
            assertEquals(0, coordinator.loadSnapshot().inFlight)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun computationFailuresAreDeliveredOnOwnerThread() {
        val owner = Thread.currentThread()
        val computed = CountDownLatch(1)
        val failureDelivered = CountDownLatch(1)
        val callbackThread = AtomicReference<Thread?>()
        val coordinator = WorkloadExecutionCoordinator(owner, 1, 1)
        try {
            val result = coordinator.submit(
                definition(WorkloadComputer<Int, Int> {
                    computed.countDown()
                    error("deliberate workload failure")
                }),
                context = 4,
                isCurrent = { true },
                publish = {},
                onFailure = {
                    callbackThread.set(Thread.currentThread())
                    failureDelivered.countDown()
                },
            )
            val task = assertIs<WorkloadSubmission.Accepted<Int>>(result).task
            assertTrue(computed.await(5, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (task.state != WorkloadTaskState.FAILED && System.nanoTime() < deadline) {
                Thread.yield()
            }
            assertEquals(WorkloadTaskState.FAILED, task.state)
            var drained = 0
            while (drained == 0 && System.nanoTime() < deadline) {
                drained = coordinator.drainCompletions()
                Thread.yield()
            }
            assertEquals(1, drained)
            assertTrue(failureDelivered.await(5, TimeUnit.SECONDS))
            assertEquals(WorkloadTaskState.FAILED, task.state)
            assertEquals(owner, callbackThread.get())
            assertEquals("deliberate workload failure", task.failure?.message)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun rejectsSubmissionWhenOutstandingCapacityIsExhausted() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val coordinator = WorkloadExecutionCoordinator(Thread.currentThread(), 1, 1)
        try {
            val blocking = definition(WorkloadComputer {
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                it
            })
            val first = coordinator.submit(blocking, 1, { true }, {})
            assertIs<WorkloadSubmission.Accepted<Int>>(first)
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertEquals(
                WorkloadSubmission.SATURATED,
                coordinator.submit(definition(), 2, { true }, {}),
            )
        } finally {
            release.countDown()
            coordinator.close()
        }
    }

    @Test
    fun rejectsCaptureFromNonOwnerThread() {
        val coordinator = WorkloadExecutionCoordinator(Thread.currentThread(), 1, 1)
        try {
            val failure = AtomicReference<Throwable?>()
            val thread = Thread {
                try {
                    coordinator.submit(definition(), 1, { true }, {})
                } catch (error: Throwable) {
                    failure.set(error)
                }
            }
            thread.start()
            thread.join()
            assertIs<IllegalStateException>(failure.get())
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun cancellationBeforeExecutionSkipsComputation() {
        val blockerStarted = CountDownLatch(1)
        val releaseBlocker = CountDownLatch(1)
        val secondComputerCalled = CountDownLatch(1)
        val coordinator = WorkloadExecutionCoordinator(Thread.currentThread(), 1, 2)
        try {
            val first = coordinator.submit(
                definition(WorkloadComputer {
                    blockerStarted.countDown()
                    releaseBlocker.await(5, TimeUnit.SECONDS)
                    it
                }),
                1,
                { true },
                {},
            )
            assertIs<WorkloadSubmission.Accepted<Int>>(first)
            assertTrue(blockerStarted.await(5, TimeUnit.SECONDS))

            val second = coordinator.submit(
                definition(WorkloadComputer {
                    secondComputerCalled.countDown()
                    it
                }),
                2,
                { true },
                {},
            )
            val task = assertIs<WorkloadSubmission.Accepted<Int>>(second).task
            assertTrue(task.requestCancellation())
            releaseBlocker.countDown()

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (task.state != WorkloadTaskState.CANCELLED && System.nanoTime() < deadline) {
                Thread.yield()
            }
            assertEquals(WorkloadTaskState.CANCELLED, task.state)
            assertEquals(1L, secondComputerCalled.count)
        } finally {
            releaseBlocker.countDown()
            coordinator.close()
        }
    }
    @Test
    fun completionDrainStopsAfterCallbackExceedsCooperativeTimeBudget() {
        val computationsFinished = CountDownLatch(2)
        val published = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val coordinator = WorkloadExecutionCoordinator(Thread.currentThread(), 2, 2)
        try {
            val tasks = (1..2).map { value ->
                val result = coordinator.submit(
                    definition(WorkloadComputer<Int, Int> {
                        computationsFinished.countDown()
                        value
                    }),
                    context = value,
                    isCurrent = { true },
                    publish = {
                        Thread.sleep(20)
                        published += it
                    },
                )
                assertIs<WorkloadSubmission.Accepted<Int>>(result).task
            }
            assertTrue(computationsFinished.await(5, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (tasks.any { it.state != WorkloadTaskState.COMPLETED } && System.nanoTime() < deadline) {
                Thread.yield()
            }
            assertTrue(tasks.all { it.state == WorkloadTaskState.COMPLETED })

            var drained = 0
            while (drained == 0 && System.nanoTime() < deadline) {
                drained = coordinator.drainCompletions(2, 1_000_000L)
                Thread.yield()
            }
            assertEquals(1, drained)
            assertEquals(1, published.size)
            assertEquals(1, coordinator.drainCompletions())
            assertEquals(2, published.size)
        } finally {
            coordinator.close()
        }
    }

}
