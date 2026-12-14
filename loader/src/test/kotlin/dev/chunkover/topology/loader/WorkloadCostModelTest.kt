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
    fun repeatedLargePredictionErrorsShrinkComputeWindowAndSustainedAccuracyRestoresIt() {
        val model = WorkloadCostModel(windowSize = 8)
        model.record("topology.adaptive", 100L)

        fun observe(predicted: Long, actual: Long) {
            model.record(
                "topology.adaptive",
                WorkloadTaskMetrics(
                    state = WorkloadTaskState.PUBLISHED,
                    captureDurationNanos = 1L,
                    queueWaitNanos = 500L,
                    computeDurationNanos = actual,
                    completionQueueWaitNanos = 700L,
                    completionHandlingNanos = 2L,
                ),
                predicted,
            )
        }

        observe(predicted = 100L, actual = 1_000L)
        assertEquals(8, model.adaptation("topology.adaptive")?.effectiveWindowSize)
        observe(predicted = 100L, actual = 1_000L)
        assertEquals(4, model.adaptation("topology.adaptive")?.effectiveWindowSize)
        observe(predicted = 100L, actual = 1_000L)
        observe(predicted = 100L, actual = 1_000L)
        assertEquals(2, model.adaptation("topology.adaptive")?.effectiveWindowSize)

        repeat(3) {
            val current = model.estimate("topology.adaptive")!!.estimatedComputeCostNanos
            observe(predicted = current, actual = current)
        }
        val recovered = model.adaptation("topology.adaptive")!!
        assertEquals(8, recovered.effectiveWindowSize)
        assertEquals("RECOVERED_TO_BASE_WINDOW", recovered.state)
        assertEquals(8, recovered.configuredWindowSize)
    }

    @Test
    fun coldStartAndZeroPredictionDoNotTriggerAdaptiveWindowChanges() {
        val model = WorkloadCostModel(windowSize = 6)
        model.record(
            "topology.cold",
            WorkloadTaskMetrics(
                state = WorkloadTaskState.PUBLISHED,
                captureDurationNanos = 1L,
                queueWaitNanos = 0L,
                computeDurationNanos = 1_000L,
                completionQueueWaitNanos = 0L,
                completionHandlingNanos = 1L,
            ),
            predictedComputeCostNanos = 10L,
        )
        assertEquals(6, model.adaptation("topology.cold")?.effectiveWindowSize)
        model.record(
            "topology.cold",
            WorkloadTaskMetrics(
                state = WorkloadTaskState.PUBLISHED,
                captureDurationNanos = 1L,
                queueWaitNanos = 10_000L,
                computeDurationNanos = 2_000L,
                completionQueueWaitNanos = 20_000L,
                completionHandlingNanos = 1L,
            ),
            predictedComputeCostNanos = 0L,
        )
        assertEquals(6, model.adaptation("topology.cold")?.effectiveWindowSize)
    }

    @Test
    fun adaptiveDiagnosticsAreImmutableAndSorted() {
        val model = WorkloadCostModel()
        model.record("topology.zeta", 10L)
        model.record("topology.alpha", 20L)
        val snapshot = model.adaptationSnapshot()
        assertEquals(listOf("topology.alpha", "topology.zeta"), snapshot.keys.toList())
        assertFailsWith<UnsupportedOperationException> {
            (snapshot as MutableMap<String, WorkloadCostAdaptationSnapshot>).clear()
        }
    }


    @Test
    fun predictionAccuracyIsSharedWithCostModelAcrossSessions() {
        val sharedModel = WorkloadCostModel()
        fun recordSessionObservation(predicted: Long, actual: Long) {
            sharedModel.record(
                "topology.shared",
                WorkloadTaskMetrics(
                    state = WorkloadTaskState.PUBLISHED,
                    captureDurationNanos = 1L,
                    queueWaitNanos = 50_000L,
                    computeDurationNanos = actual,
                    completionQueueWaitNanos = 60_000L,
                    completionHandlingNanos = 2L,
                ),
                predicted,
            )
        }

        recordSessionObservation(predicted = 1_000L, actual = 1_500L)
        val firstSessionView = sharedModel.predictionAccuracy("topology.shared")!!
        assertEquals(1L, firstSessionView.sampleCount)
        recordSessionObservation(predicted = 1_500L, actual = 2_000L)
        val nextSessionView = sharedModel.predictionAccuracy("topology.shared")!!
        assertEquals(2L, nextSessionView.sampleCount)
        assertEquals(500L, nextSessionView.meanAbsoluteErrorNanos)
        assertEquals(
            250L,
            WorkloadCostRiskPolicy().evaluate(
                sharedModel.estimate("topology.shared")!!.estimatedComputeCostNanos,
                nextSessionView,
            ).uncertaintyPremiumNanos,
        )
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
