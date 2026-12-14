package dev.chunkover.topology.loader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame

class WorkloadCostModelTest {
    @Test
    fun firstSampleInitializesEstimateAndSubsequentSamplesUseBoundedWindow() {
        val model = WorkloadCostModel(windowSize = 3)
        model.record("topology.pathing", 10L)
        assertEquals(WorkloadCostEstimate(10L, 1), model.estimate("topology.pathing"))

        model.record("topology.pathing", 20L)
        assertEquals(WorkloadCostEstimate(15L, 2), model.estimate("topology.pathing"))

        model.record("topology.pathing", 100L)
        assertEquals(WorkloadCostEstimate(43L, 3), model.estimate("topology.pathing"))

        model.record("topology.pathing", 0L)
        assertEquals(WorkloadCostEstimate(29L, 3), model.estimate("topology.pathing"))
    }

    @Test
    fun tracksCaptureComputeAndOwnerThreadCompletionCostsIndependently() {
        val model = WorkloadCostModel(windowSize = 3)
        model.record(
            "topology.multiphase",
            WorkloadTaskMetrics(
                state = WorkloadTaskState.PUBLISHED,
                captureDurationNanos = 100L,
                queueWaitNanos = 20L,
                computeDurationNanos = 300L,
                completionQueueWaitNanos = 40L,
                completionHandlingNanos = 50L,
            ),
        )
        model.record(
            "topology.multiphase",
            WorkloadTaskMetrics(
                state = WorkloadTaskState.PUBLISHED,
                captureDurationNanos = 200L,
                queueWaitNanos = 30L,
                computeDurationNanos = 500L,
                completionQueueWaitNanos = 50L,
                completionHandlingNanos = 70L,
            ),
        )

        val estimate = model.estimate("topology.multiphase")!!
        assertEquals(150L, estimate.estimatedCaptureCostNanos)
        assertEquals(2, estimate.captureSampleCount)
        assertEquals(400L, estimate.estimatedComputeCostNanos)
        assertEquals(2, estimate.sampleCount)
        assertEquals(60L, estimate.estimatedCompletionHandlingCostNanos)
        assertEquals(2, estimate.completionHandlingSampleCount)
        assertEquals(210L, estimate.estimatedOwnerThreadCostNanos)
    }

    @Test
    fun missingCompletionMeasurementDoesNotChangeItsSampleCount() {
        val model = WorkloadCostModel()
        model.record(
            "topology.cancelled",
            WorkloadTaskMetrics(
                state = WorkloadTaskState.CANCELLED,
                captureDurationNanos = 40L,
                queueWaitNanos = 10L,
                computeDurationNanos = 80L,
                completionQueueWaitNanos = null,
                completionHandlingNanos = null,
            ),
        )
        val estimate = model.estimate("topology.cancelled")!!
        assertEquals(1, estimate.captureSampleCount)
        assertEquals(1, estimate.sampleCount)
        assertEquals(null, estimate.estimatedCompletionHandlingCostNanos)
        assertEquals(0, estimate.completionHandlingSampleCount)
    }

    @Test
    fun independentWorkloadsKeepIndependentEstimates() {
        val model = WorkloadCostModel()
        model.record("topology.alpha", 12L)
        model.record("topology.beta", 34L)

        assertEquals(12L, model.estimate("topology.alpha")?.estimatedComputeCostNanos)
        assertEquals(34L, model.estimate("topology.beta")?.estimatedComputeCostNanos)
    }

    @Test
    fun snapshotIsImmutableAndSortedByWorkloadId() {
        val model = WorkloadCostModel()
        model.record("topology.zeta", 2L)
        model.record("topology.alpha", 1L)

        val snapshot = model.snapshot()
        assertEquals(listOf("topology.alpha", "topology.zeta"), snapshot.keys.toList())
        assertNotSame(model.snapshot(), snapshot)
        assertFailsWith<UnsupportedOperationException> {
            (snapshot as MutableMap<String, WorkloadCostEstimate>)["topology.other"] =
                WorkloadCostEstimate(3L, 1)
        }
    }

    @Test
    fun rejectsInvalidWindowAndSamples() {
        assertFailsWith<IllegalArgumentException> { WorkloadCostModel(windowSize = 0) }
        val model = WorkloadCostModel()
        assertFailsWith<IllegalArgumentException> { model.record("topology.valid", -1L) }
        assertFailsWith<IllegalArgumentException> { model.record("Invalid ID", 1L) }
    }

    @Test
    fun handlesExtremeDurationsWithoutOverflow() {
        val model = WorkloadCostModel(windowSize = 2)
        model.record("topology.extreme", Long.MAX_VALUE)
        model.record("topology.extreme", 0L)
        assertEquals(Long.MAX_VALUE / 2L + 1L, model.estimate("topology.extreme")?.estimatedComputeCostNanos)
    }
    @Test
    fun computeBaselineUsesLowerMedianWithoutCreatingWorkloadSamples() {
        val model = WorkloadCostModel()
        model.record("topology.alpha", 100L)
        model.record("topology.beta", 900L)
        model.record("topology.gamma", 300L)

        assertEquals(300L, model.computeBaselineNanos())
        assertEquals(null, model.estimate("topology.unseen"))
    }

}
