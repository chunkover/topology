package dev.chunkover.topology.loader

import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WorkloadExecutionSessionTest {
    private fun binding(
        id: String,
        dependencies: Set<String> = emptySet(),
        computer: WorkloadComputer<Int, Int> = WorkloadComputer { it + 1 },
        published: MutableList<String>,
    ): WorkloadExecutionBinding {
        val definition = WorkloadDefinition(
            descriptor = WorkloadDescriptor(
                id = id,
                requiredRevisionComponents = setOf(ChunkRevisionComponent.BLOCK_STATES),
                determinism = WorkloadDeterminism.BITWISE,
                dependencies = dependencies,
            ),
            snapshotProvider = WorkloadSnapshotProvider<Int, Int> { context ->
                WorkloadCapture(
                    context,
                    CompositeChunkRevision.of(ChunkSnapshotRevision(1, intArrayOf(context))),
                )
            },
            computer = computer,
        )
        return WorkloadExecutionBinding.create(
            definition = definition,
            context = 10,
            isCurrent = { true },
            publish = { published += id },
        )
    }

    @Test
    fun submitsDependentsOnlyAfterOwnerThreadPublicationSucceeds() {
        val owner = Thread.currentThread()
        val published = mutableListOf<String>()
        val coordinator = WorkloadExecutionCoordinator(owner, workerCount = 2, queueCapacity = 4)
        val costModel = WorkloadCostModel()
        val session = WorkloadExecutionSession(
            coordinator,
            listOf(
                binding("topology.child", setOf("topology.root"), published = published),
                binding("topology.root", published = published),
            ),
            costModel = costModel,
        )
        try {
            session.pump()
            assertEquals(WorkloadExecutionGraph.State.RUNNING, session.snapshot()["topology.root"])
            assertEquals(WorkloadExecutionGraph.State.BLOCKED, session.snapshot()["topology.child"])

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!session.isComplete() && System.nanoTime() < deadline) {
                session.pump()
                Thread.yield()
            }
            assertTrue(session.isComplete())
            assertEquals(listOf("topology.root", "topology.child"), published)
            assertEquals(
                setOf(WorkloadExecutionGraph.State.SUCCEEDED),
                session.snapshot().values.toSet(),
            )
            assertEquals(setOf("topology.root", "topology.child"), session.metrics().keys)
            assertTrue(session.metrics().values.all { it.state == WorkloadTaskState.PUBLISHED })
            assertTrue(session.metrics().values.all { it.computeDurationNanos != null })
            val telemetry = session.telemetry()
            assertEquals(2L, telemetry.accepted)
            assertEquals(2L, telemetry.succeeded)
            assertEquals(0L, telemetry.active)
            assertTrue(telemetry.peakActive >= 1L)
            assertEquals(2L, telemetry.capture.count)
            assertEquals(2L, telemetry.compute.count)
            assertEquals(1L, session.telemetryByWorkload().getValue("topology.root").succeeded)
            assertEquals(1L, session.telemetryByWorkload().getValue("topology.child").succeeded)
            assertEquals(1, costModel.estimate("topology.root")?.sampleCount)
            assertEquals(1, costModel.estimate("topology.child")?.sampleCount)
            assertTrue(costModel.estimate("topology.root")!!.estimatedComputeCostNanos >= 0L)
            assertTrue(costModel.estimate("topology.root")!!.estimatedCaptureCostNanos != null)
            assertTrue(costModel.estimate("topology.root")!!.estimatedCompletionHandlingCostNanos != null)
        } finally {
            session.close()
            coordinator.close()
        }
    }

    @Test
    fun failedPrerequisitePreventsDependentSubmission() {
        val owner = Thread.currentThread()
        val published = mutableListOf<String>()
        val coordinator = WorkloadExecutionCoordinator(owner, workerCount = 1, queueCapacity = 4)
        val session = WorkloadExecutionSession(
            coordinator,
            listOf(
                binding(
                    "topology.root",
                    computer = WorkloadComputer<Int, Int> { error("expected failure") },
                    published = published,
                ),
                binding("topology.child", setOf("topology.root"), published = published),
            ),
        )
        try {
            session.pump()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!session.isComplete() && System.nanoTime() < deadline) {
                session.pump()
                Thread.yield()
            }
            assertTrue(session.isComplete())
            assertEquals(WorkloadExecutionGraph.State.FAILED, session.snapshot()["topology.root"])
            assertEquals(WorkloadExecutionGraph.State.CANCELLED, session.snapshot()["topology.child"])
            assertTrue(session.diagnostics()["topology.root"]?.contains("EXECUTION_FAILED") == true)
            assertTrue(session.diagnostics()["topology.root"]?.contains("expected failure") == true)
            val telemetry = session.telemetry()
            assertEquals(1L, telemetry.accepted)
            assertEquals(1L, telemetry.failed)
            assertEquals(0L, telemetry.succeeded)
            assertEquals(0L, telemetry.active)
            assertEquals(1L, session.telemetryByWorkload().getValue("topology.root").failed)
            assertEquals(0L, session.telemetryByWorkload().getValue("topology.child").accepted)
            assertEquals(emptyList(), published)
        } finally {
            session.close()
            coordinator.close()
        }
    }
    @Test
    fun aggregateTelemetryOutlivesBoundedTaskMetricRetention() {
        val published = mutableListOf<String>()
        val coordinator = WorkloadExecutionCoordinator(Thread.currentThread(), workerCount = 2, queueCapacity = 4)
        val session = WorkloadExecutionSession(
            coordinator,
            listOf(
                binding("topology.one", published = published),
                binding("topology.two", published = published),
                binding("topology.three", published = published),
            ),
            maximumRetainedTaskMetrics = 2,
        )
        try {
            session.pump(maximumSubmissions = 3)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!session.isComplete() && System.nanoTime() < deadline) {
                session.pump()
                Thread.yield()
            }
            assertTrue(session.isComplete())
            val telemetry = session.telemetry()
            assertEquals(3L, telemetry.accepted)
            assertEquals(3L, telemetry.succeeded)
            assertEquals(0L, telemetry.active)
            assertEquals(3L, telemetry.capture.count)
            assertEquals(3L, telemetry.compute.count)
            assertEquals(2, session.metrics().size)
        } finally {
            session.close()
            coordinator.close()
        }
    }

    @Test
    fun saturatedAdmissionsAreCountedWithoutFailingReadyWorkloads() {
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val published = mutableListOf<String>()
        val coordinator = WorkloadExecutionCoordinator(Thread.currentThread(), workerCount = 1, queueCapacity = 1)
        val slow = WorkloadComputer<Int, Int> {
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            it + 1
        }
        val session = WorkloadExecutionSession(
            coordinator,
            listOf(
                binding("topology.slow", computer = slow, published = published),
                binding("topology.waiting", published = published),
            ),
        )
        try {
            session.pump(maximumSubmissions = 2)
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertEquals(1L, session.telemetry().accepted)
            assertTrue(session.telemetry().saturated >= 1L)
            session.pump(maximumSubmissions = 2)
            assertEquals("DEFERRED_CAPACITY_EXHAUSTED", session.schedulingDecisions().first().admission)
            assertEquals(WorkloadExecutionGraph.State.READY, session.snapshot()["topology.waiting"])
            release.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!session.isComplete() && System.nanoTime() < deadline) {
                session.pump(maximumSubmissions = 2)
                Thread.yield()
            }
            assertTrue(session.isComplete())
            assertEquals(2L, session.telemetry().succeeded)
            assertEquals(0L, session.telemetry().active)
        } finally {
            release.countDown()
            session.close()
            coordinator.close()
        }
    }

    @Test
    fun elevatedCoordinatorPressureThrottlesAdmissionsBeforeSaturation() {
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val published = mutableListOf<String>()
        val coordinator = WorkloadExecutionCoordinator(Thread.currentThread(), workerCount = 1, queueCapacity = 4)
        val slow = WorkloadComputer<Int, Int> {
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            it + 1
        }
        val session = WorkloadExecutionSession(
            coordinator,
            listOf(
                binding("topology.one", computer = slow, published = published),
                binding("topology.two", computer = slow, published = published),
                binding("topology.three", computer = slow, published = published),
                binding("topology.four", computer = slow, published = published),
                binding("topology.five", computer = slow, published = published),
            ),
        )
        try {
            session.pump(maximumSubmissions = 3)
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertEquals(3, coordinator.loadSnapshot().inFlight)
            session.pump(maximumSubmissions = 3)
            assertEquals(4L, session.telemetry().accepted)
            assertEquals("THROTTLED_ELEVATED_UTILIZATION", session.schedulingDecisions().first().admission)
            session.pump(maximumSubmissions = 3)
            assertEquals(4L, session.telemetry().accepted)
            assertEquals("DEFERRED_CAPACITY_EXHAUSTED", session.schedulingDecisions().first().admission)
            assertEquals(WorkloadExecutionGraph.State.READY, session.snapshot()["topology.two"])
        } finally {
            release.countDown()
            session.close()
            coordinator.close()
        }
    }

    @Test
    fun cancellationIsCountedWhenWorkerActuallySettles() {
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val published = mutableListOf<String>()
        val coordinator = WorkloadExecutionCoordinator(Thread.currentThread(), workerCount = 1, queueCapacity = 1)
        val session = WorkloadExecutionSession(
            coordinator,
            listOf(
                binding(
                    "topology.cancellable",
                    computer = WorkloadComputer {
                        started.countDown()
                        release.await(5, TimeUnit.SECONDS)
                        it
                    },
                    published = published,
                ),
            ),
        )
        try {
            session.pump()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertTrue(session.cancel("topology.cancellable"))
            assertEquals(1L, session.telemetry().active)
            assertEquals(0L, session.telemetry().cancelled)
            release.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (session.telemetry().active != 0L && System.nanoTime() < deadline) {
                session.pump()
                Thread.yield()
            }
            assertEquals(1L, session.telemetry().cancelled)
            assertEquals(0L, session.telemetry().active)
            assertEquals(emptyList(), published)
        } finally {
            release.countDown()
            session.close()
            coordinator.close()
        }
    }

    @Test
    fun readyWorkloadsAreOrderedByPriorityThenCostThenId() {
        val published = mutableListOf<String>()
        val coordinator = WorkloadExecutionCoordinator(Thread.currentThread(), workerCount = 1, queueCapacity = 4)
        val bindings = listOf(
            binding("topology.medium", published = published).withScheduling(priority = 1, cost = 20L),
            binding("topology.high", published = published).withScheduling(priority = 2, cost = 100L),
            binding("topology.cheap", published = published).withScheduling(priority = 1, cost = 10L),
            binding("topology.alpha", published = published).withScheduling(priority = 1, cost = 10L),
        )
        val session = WorkloadExecutionSession(coordinator, bindings)
        try {
            session.pump(maximumSubmissions = 1)
            assertEquals("topology.high", session.schedulingDecisions().first().workloadId)
            assertEquals(
                listOf("topology.high", "topology.alpha", "topology.cheap", "topology.medium"),
                session.schedulingDecisions().map { it.workloadId },
            )
            assertEquals("declared_cost_hint", session.schedulingDecisions().last().reason)
        } finally {
            session.close()
            coordinator.close()
        }
    }

    private fun WorkloadExecutionBinding.withScheduling(priority: Int, cost: Long): WorkloadExecutionBinding {
        val original = this
        val descriptor = WorkloadDescriptor(
            id = original.descriptor.id,
            requiredRevisionComponents = original.descriptor.requiredRevisionComponents,
            determinism = original.descriptor.determinism,
            executionMode = original.descriptor.executionMode,
            dependencies = original.descriptor.dependencies,
            priority = priority,
            estimatedComputeCostNanos = cost,
        )
        return WorkloadExecutionBinding(descriptor, original.submit)
    }
    @Test
    fun sharedMeasuredCostOverridesHintsAcrossSessions() {
        val published = mutableListOf<String>()
        val model = WorkloadCostModel()
        model.record("topology.expensive", 900L)
        model.record("topology.cheap", 100L)
        val coordinator = WorkloadExecutionCoordinator(Thread.currentThread(), workerCount = 1, queueCapacity = 2)
        val session = WorkloadExecutionSession(
            coordinator,
            listOf(
                binding("topology.expensive", published = published).withScheduling(priority = 0, cost = 1L),
                binding("topology.cheap", published = published).withScheduling(priority = 0, cost = 10_000L),
            ),
            costModel = model,
        )
        try {
            session.pump(maximumSubmissions = 0)
            assertEquals(
                listOf("topology.cheap", "topology.expensive"),
                session.schedulingDecisions().map { it.workloadId },
            )
            assertEquals("measured_cost_model", session.schedulingDecisions().first().reason)
            assertEquals(100L, session.schedulingDecisions().first().selectedCostNanos)
        } finally {
            session.close()
            coordinator.close()
        }
    }
    @Test
    fun measuredOwnerThreadCostPrecedesDetachedComputeCost() {
        val published = mutableListOf<String>()
        val model = WorkloadCostModel()
        model.record(
            "topology.capture-heavy",
            WorkloadTaskMetrics(
                state = WorkloadTaskState.PUBLISHED,
                captureDurationNanos = 900L,
                queueWaitNanos = 0L,
                computeDurationNanos = 10L,
                completionQueueWaitNanos = 0L,
                completionHandlingNanos = 100L,
            ),
        )
        model.record(
            "topology.compute-heavy",
            WorkloadTaskMetrics(
                state = WorkloadTaskState.PUBLISHED,
                captureDurationNanos = 20L,
                queueWaitNanos = 0L,
                computeDurationNanos = 800L,
                completionQueueWaitNanos = 0L,
                completionHandlingNanos = 10L,
            ),
        )
        val coordinator = WorkloadExecutionCoordinator(Thread.currentThread(), workerCount = 1, queueCapacity = 2)
        val session = WorkloadExecutionSession(
            coordinator,
            listOf(
                binding("topology.capture-heavy", published = published),
                binding("topology.compute-heavy", published = published),
            ),
            costModel = model,
        )
        try {
            session.pump(maximumSubmissions = 0)
            assertEquals(
                listOf("topology.compute-heavy", "topology.capture-heavy"),
                session.schedulingDecisions().map { it.workloadId },
            )
            assertEquals(30L, session.schedulingDecisions().first().estimatedOwnerThreadCostNanos)
            assertEquals(1_000L, session.schedulingDecisions().last().estimatedOwnerThreadCostNanos)
            assertEquals(800L, session.schedulingDecisions().first().selectedCostNanos)
        } finally {
            session.close()
            coordinator.close()
        }
    }

    @Test
    fun zeroDurationBudgetDoesNotDrainOrSubmitWork() {
        val published = mutableListOf<String>()
        val coordinator = WorkloadExecutionCoordinator(Thread.currentThread(), workerCount = 1, queueCapacity = 2)
        val session = WorkloadExecutionSession(
            coordinator,
            listOf(
                binding("topology.first", published = published),
                binding("topology.second", published = published),
            ),
        )
        try {
            assertEquals(0, session.pump(WorkloadTickBudget(0L, 2, 2)))
            assertEquals(0L, session.telemetry().accepted)
            assertEquals(
                setOf(WorkloadExecutionGraph.State.READY),
                session.snapshot().values.toSet(),
            )
        } finally {
            session.close()
            coordinator.close()
        }
    }

    @Test
    fun tickBudgetEnforcesSubmissionCountLimit() {
        val published = mutableListOf<String>()
        val coordinator = WorkloadExecutionCoordinator(Thread.currentThread(), workerCount = 1, queueCapacity = 2)
        val session = WorkloadExecutionSession(
            coordinator,
            listOf(
                binding("topology.first", published = published),
                binding("topology.second", published = published),
            ),
        )
        try {
            assertEquals(1, session.pump(WorkloadTickBudget(100_000_000L, 0, 1)))
            assertEquals(1L, session.telemetry().accepted)
            assertEquals(
                1,
                session.snapshot().values.count { it == WorkloadExecutionGraph.State.RUNNING },
            )
            assertEquals(
                1,
                session.snapshot().values.count { it == WorkloadExecutionGraph.State.READY },
            )
        } finally {
            session.close()
            coordinator.close()
        }
    }

    @Test
    fun waitingReadyWorkloadGainsPriorityOverNewlyReadyHighPriorityWork() {
        val published = mutableListOf<String>()
        val coordinator = WorkloadExecutionCoordinator(Thread.currentThread(), workerCount = 1, queueCapacity = 4)
        val low = binding("topology.low", published = published).withScheduling(priority = 0, cost = 1L)
        val root = binding("topology.root", published = published).withScheduling(priority = 100, cost = 1L)
        val lateHigh = binding("topology.late-high", dependencies = setOf("topology.root"), published = published)
            .withScheduling(priority = 1, cost = 1L)
        val session = WorkloadExecutionSession(coordinator, listOf(low, root, lateHigh))
        try {
            repeat(3) { session.pump(maximumSubmissions = 0) }
            // Decisions report the age at the start of each pump.
            assertEquals(2L, session.schedulingDecisions().first { it.workloadId == "topology.low" }.waitAgePumps)
            session.pump(maximumSubmissions = 1)
            assertEquals(3L, session.schedulingDecisions().first { it.workloadId == "topology.low" }.waitAgePumps)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (session.snapshot()["topology.root"] != WorkloadExecutionGraph.State.SUCCEEDED &&
                System.nanoTime() < deadline
            ) {
                session.pump(maximumSubmissions = 0)
                Thread.yield()
            }
            assertEquals(WorkloadExecutionGraph.State.READY, session.snapshot()["topology.late-high"])
            session.pump(maximumSubmissions = 0)
            val decisions = session.schedulingDecisions()
            assertEquals("topology.low", decisions.first().workloadId)
            assertTrue(decisions.first().effectivePriority > decisions.first { it.workloadId == "topology.late-high" }.effectivePriority)
        } finally {
            session.close()
            coordinator.close()
        }
    }

    @Test
    fun highTickPressureAppliesMeasuredComputeTailRiskToSchedulingOrder() {
        val owner = Thread.currentThread()
        val published = mutableListOf<String>()
        val coordinator = WorkloadExecutionCoordinator(owner, workerCount = 1, queueCapacity = 2)
        val model = WorkloadCostModel(windowSize = 8, tailWindowSize = 8)
        repeat(4) { index -> model.record("topology.tail-sensitive", (index + 1L) * 1_000L) }
        val session = WorkloadExecutionSession(
            coordinator,
            listOf(binding("topology.tail-sensitive", published = published)),
            costModel = model,
        )
        try {
            session.pump(
                WorkloadTickBudget(
                    maxDurationNanos = 500_000L,
                    maximumCompletions = 1,
                    maximumSubmissions = 0,
                ),
                AdaptiveWorkloadTickBudgetController.Pressure.HIGH,
            )
            val decision = session.schedulingDecisions().single()
            assertEquals(625L, decision.tailRiskPremiumNanos)
            assertEquals(3_125L, decision.selectedCostNanos)
            assertEquals(2_500L, decision.baseEstimatedComputeCostNanos)
            assertTrue(published.isEmpty())
        } finally {
            session.close()
            coordinator.close()
        }
    }

}
