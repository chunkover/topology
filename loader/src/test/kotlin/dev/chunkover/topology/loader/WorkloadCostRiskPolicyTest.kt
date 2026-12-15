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
    @Test
    fun tailRiskIsIgnoredUntilEnoughSamplesAndWhenTickPressureIsLowOrUnknown() {
        val policy = WorkloadCostRiskPolicy(minimumTailSamples = 4)
        val insufficient = WorkloadDurationTailEstimate(3L, 3, 5_000L, 8_000L)
        val sufficient = WorkloadDurationTailEstimate(4L, 4, 5_000L, 8_000L)

        assertEquals(0L, policy.evaluate(1_000L, null, insufficient,
            AdaptiveWorkloadTickBudgetController.Pressure.HIGH).tailRiskPremiumNanos)
        assertEquals(0L, policy.evaluate(1_000L, null, sufficient,
            AdaptiveWorkloadTickBudgetController.Pressure.LOW).tailRiskPremiumNanos)
        assertEquals(0L, policy.evaluate(1_000L, null, sufficient,
            AdaptiveWorkloadTickBudgetController.Pressure.UNKNOWN).tailRiskPremiumNanos)
    }

    @Test
    fun tailRiskPremiumScalesWithTickPressureAndSharesTheOverallCap() {
        val policy = WorkloadCostRiskPolicy()
        val tail = WorkloadDurationTailEstimate(8L, 8, 1_500L, 2_000L)

        val normal = policy.evaluate(1_000L, null, tail,
            AdaptiveWorkloadTickBudgetController.Pressure.NORMAL)
        assertEquals(125L, normal.tailRiskPremiumNanos)
        assertEquals(1_125L, normal.riskAdjustedComputeCostNanos)

        val high = policy.evaluate(1_000L, null, tail,
            AdaptiveWorkloadTickBudgetController.Pressure.HIGH)
        assertEquals(250L, high.tailRiskPremiumNanos)
        assertEquals(1_250L, high.riskAdjustedComputeCostNanos)

        val accuracy = WorkloadPredictionAccuracyEstimate(4L, 2_000L, 3_000L, 2_000L, 1_000L)
        val combined = policy.evaluate(1_000L, accuracy, tail,
            AdaptiveWorkloadTickBudgetController.Pressure.HIGH)
        assertEquals(250L, combined.uncertaintyPremiumNanos)
        assertEquals(250L, combined.tailRiskPremiumNanos)
        assertEquals(1_250L, combined.riskAdjustedComputeCostNanos)
    }

}
