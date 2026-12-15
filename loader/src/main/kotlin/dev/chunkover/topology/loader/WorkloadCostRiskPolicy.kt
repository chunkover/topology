package dev.chunkover.topology.loader

/**
 * Adds bounded prediction-error and tail-risk premiums to compute cost ordering.
 *
 * Prediction error is always considered when available. The p99 tail premium
 * is considered only after a minimum sample count and is scaled by observed
 * tick pressure. Both premiums share one cap and affect ordering only.
 */
public class WorkloadCostRiskPolicy(
    public val maximumPremiumBasisPoints: Long = 2_500L,
    public val confidenceSampleLimit: Long = 4L,
    public val minimumTailSamples: Int = 4,
    public val normalPressureTailBasisPoints: Long = 1_250L,
) {
    init {
        require(maximumPremiumBasisPoints in 0L..10_000L)
        require(confidenceSampleLimit > 0L)
        require(minimumTailSamples > 0)
        require(normalPressureTailBasisPoints in 0L..10_000L)
    }

    public fun evaluate(
        baseEstimatedComputeCostNanos: Long,
        accuracy: WorkloadPredictionAccuracyEstimate?,
        tail: WorkloadDurationTailEstimate? = null,
        pressure: AdaptiveWorkloadTickBudgetController.Pressure =
            AdaptiveWorkloadTickBudgetController.Pressure.UNKNOWN,
    ): WorkloadCostRiskDecision {
        require(baseEstimatedComputeCostNanos >= 0L)
        val accuracyPremium = if (
            accuracy == null || accuracy.sampleCount <= 0L ||
            accuracy.meanAbsoluteErrorNanos <= 0L || baseEstimatedComputeCostNanos == 0L
        ) {
            0L
        } else {
            accuracy.meanAbsoluteErrorNanos / minOf(accuracy.sampleCount, confidenceSampleLimit)
        }
        val tailPremium = if (
            baseEstimatedComputeCostNanos == 0L || tail == null ||
            tail.retainedSampleCount < minimumTailSamples
        ) {
            0L
        } else {
            val pressureBasisPoints = when (pressure) {
                AdaptiveWorkloadTickBudgetController.Pressure.HIGH -> 10_000L
                AdaptiveWorkloadTickBudgetController.Pressure.NORMAL -> normalPressureTailBasisPoints
                AdaptiveWorkloadTickBudgetController.Pressure.LOW,
                AdaptiveWorkloadTickBudgetController.Pressure.UNKNOWN -> 0L
            }
            val excess = (tail.p99ComputeDurationNanos - baseEstimatedComputeCostNanos)
                .coerceAtLeast(0L)
            multiplyDivideSaturated(excess, pressureBasisPoints, 10_000L)
        }
        val cap = multiplyDivideSaturated(baseEstimatedComputeCostNanos, maximumPremiumBasisPoints, 10_000L)
        val appliedAccuracyPremium = accuracyPremium.coerceAtMost(cap)
        val appliedTailPremium = tailPremium.coerceAtMost(cap - appliedAccuracyPremium)
        val combined = appliedAccuracyPremium + appliedTailPremium
        val adjusted = addSaturated(baseEstimatedComputeCostNanos, combined)
        return WorkloadCostRiskDecision(
            baseEstimatedComputeCostNanos = baseEstimatedComputeCostNanos,
            uncertaintyPremiumNanos = combined,
            riskAdjustedComputeCostNanos = adjusted,
            tailRiskPremiumNanos = appliedTailPremium,
        )
    }

    private fun addSaturated(left: Long, right: Long): Long =
        if (Long.MAX_VALUE - left < right) Long.MAX_VALUE else left + right

    private fun multiplyDivideSaturated(value: Long, multiplier: Long, divisor: Long): Long =
        java.math.BigInteger.valueOf(value)
            .multiply(java.math.BigInteger.valueOf(multiplier))
            .divide(java.math.BigInteger.valueOf(divisor))
            .min(java.math.BigInteger.valueOf(Long.MAX_VALUE))
            .toLong()
}

/** Immutable scheduling-only cost risk result. */
public data class WorkloadCostRiskDecision(
    public val baseEstimatedComputeCostNanos: Long,
    public val uncertaintyPremiumNanos: Long,
    public val riskAdjustedComputeCostNanos: Long,
    public val tailRiskPremiumNanos: Long = 0L,
)
