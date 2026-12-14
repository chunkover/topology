package dev.chunkover.topology.loader

/**
 * Adds a bounded uncertainty premium to compute cost for scheduling order only.
 *
 * The premium is based on observed absolute prediction error, divided by a
 * small confidence factor, and capped at one quarter of the base estimate.
 * It never changes resource-budget accounting or task eligibility.
 */
public class WorkloadCostRiskPolicy(
    public val maximumPremiumBasisPoints: Long = 2_500L,
    public val confidenceSampleLimit: Long = 4L,
) {
    init {
        require(maximumPremiumBasisPoints in 0L..10_000L)
        require(confidenceSampleLimit > 0L)
    }

    public fun evaluate(
        baseEstimatedComputeCostNanos: Long,
        accuracy: WorkloadPredictionAccuracyEstimate?,
    ): WorkloadCostRiskDecision {
        require(baseEstimatedComputeCostNanos >= 0L)
        if (accuracy == null || accuracy.sampleCount <= 0L ||
            accuracy.meanAbsoluteErrorNanos <= 0L || baseEstimatedComputeCostNanos == 0L
        ) {
            return WorkloadCostRiskDecision(baseEstimatedComputeCostNanos, 0L, baseEstimatedComputeCostNanos)
        }
        val confidenceDivisor = minOf(accuracy.sampleCount, confidenceSampleLimit)
        val uncertainty = accuracy.meanAbsoluteErrorNanos / confidenceDivisor
        val cap = java.math.BigInteger.valueOf(baseEstimatedComputeCostNanos)
            .multiply(java.math.BigInteger.valueOf(maximumPremiumBasisPoints))
            .divide(BASIS_POINTS)
            .toLong()
        val premium = minOf(uncertainty, cap)
        val adjusted = if (Long.MAX_VALUE - baseEstimatedComputeCostNanos < premium) {
            Long.MAX_VALUE
        } else {
            baseEstimatedComputeCostNanos + premium
        }
        return WorkloadCostRiskDecision(baseEstimatedComputeCostNanos, premium, adjusted)
    }

    private companion object {
        val BASIS_POINTS: java.math.BigInteger = java.math.BigInteger.valueOf(10_000L)
    }
}

/** Immutable scheduling-only cost risk result. */
public data class WorkloadCostRiskDecision(
    public val baseEstimatedComputeCostNanos: Long,
    public val uncertaintyPremiumNanos: Long,
    public val riskAdjustedComputeCostNanos: Long,
)
