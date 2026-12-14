package dev.chunkover.topology.loader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class WorkloadCostRiskPolicyTest {
    @Test
    fun addsBoundedUncertaintyPremiumToSchedulingEstimate() {
        val policy = WorkloadCostRiskPolicy()
        val accuracy = WorkloadPredictionAccuracyEstimate(
            sampleCount = 1L,
            meanAbsoluteErrorNanos = 1_000L,
            maximumAbsoluteErrorNanos = 2_000L,
            meanAbsolutePercentageErrorBasisPoints = 1_000L,
            meanSignedErrorNanos = 500L,
        )
        assertEquals(
            WorkloadCostRiskDecision(
                baseEstimatedComputeCostNanos = 2_000L,
                uncertaintyPremiumNanos = 500L,
                riskAdjustedComputeCostNanos = 2_500L,
            ),
            policy.evaluate(2_000L, accuracy),
        )
    }

    @Test
    fun confidenceReducesPremiumAndConfiguredCapPreventsRunawayPenalty() {
        val policy = WorkloadCostRiskPolicy(confidenceSampleLimit = 4L)
        val accuracy = WorkloadPredictionAccuracyEstimate(
            sampleCount = 8L,
            meanAbsoluteErrorNanos = 8_000L,
            maximumAbsoluteErrorNanos = 20_000L,
            meanAbsolutePercentageErrorBasisPoints = 4_000L,
            meanSignedErrorNanos = 5_000L,
        )
        val decision = policy.evaluate(1_000L, accuracy)
        assertEquals(250L, decision.uncertaintyPremiumNanos)
        assertEquals(1_250L, decision.riskAdjustedComputeCostNanos)
    }

    @Test
    fun missingAccuracyAndZeroCostDoNotAddPremium() {
        val policy = WorkloadCostRiskPolicy()
        assertEquals(
            WorkloadCostRiskDecision(100L, 0L, 100L),
            policy.evaluate(100L, null),
        )
        val accuracy = WorkloadPredictionAccuracyEstimate(2L, 50L, 50L, 5_000L, 50L)
        assertEquals(
            WorkloadCostRiskDecision(0L, 0L, 0L),
            policy.evaluate(0L, accuracy),
        )
    }

    @Test
    fun saturatesAdjustedCostAndRejectsInvalidConfiguration() {
        val policy = WorkloadCostRiskPolicy(maximumPremiumBasisPoints = 10_000L)
        val accuracy = WorkloadPredictionAccuracyEstimate(
            sampleCount = 1L,
            meanAbsoluteErrorNanos = Long.MAX_VALUE,
            maximumAbsoluteErrorNanos = Long.MAX_VALUE,
            meanAbsolutePercentageErrorBasisPoints = Long.MAX_VALUE,
            meanSignedErrorNanos = Long.MAX_VALUE,
        )
        val decision = policy.evaluate(Long.MAX_VALUE - 10L, accuracy)
        assertEquals(Long.MAX_VALUE - 10L, decision.uncertaintyPremiumNanos)
        assertEquals(Long.MAX_VALUE, decision.riskAdjustedComputeCostNanos)
        assertFailsWith<IllegalArgumentException> { WorkloadCostRiskPolicy(maximumPremiumBasisPoints = 10_001L) }
        assertFailsWith<IllegalArgumentException> { WorkloadCostRiskPolicy(confidenceSampleLimit = 0L) }
    }
}
