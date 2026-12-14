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
        assertEquals(Long.MAX_VALUE / 2L, model.estimate("topology.extreme")?.estimatedComputeCostNanos)
    }
}
