package dev.chunkover.topology.loader

/**
 * Bounded, deterministic feedback about predicted versus observed detached-compute cost.
 *
 * Queue wait and owner-thread phases are deliberately excluded: only the
 * predicted compute estimate is compared with measured compute duration.
 * Every observation contributes; outliers are retained in the maximum and
 * influence the bounded EWMA rather than being silently discarded.
 */
public class WorkloadPredictionAccuracy(
    public val windowSize: Int = 16,
) {
    init {
        require(windowSize > 0) { "windowSize must be positive" }
    }

    private val values = LinkedHashMap<String, MutableAccuracy>()

    @Synchronized
    public fun record(workloadId: String, predictedNanos: Long, actualNanos: Long) {
        require(workloadId.matches(Regex("[a-z0-9][a-z0-9_.-]{1,127}"))) {
            "workloadId must be a stable workload identifier"
        }
        require(predictedNanos >= 0L) { "predictedNanos must not be negative" }
        require(actualNanos >= 0L) { "actualNanos must not be negative" }
        values.getOrPut(workloadId) { MutableAccuracy() }
            .record(predictedNanos, actualNanos, windowSize)
    }

    @Synchronized
    public fun estimate(workloadId: String): WorkloadPredictionAccuracyEstimate? =
        values[workloadId]?.snapshot()

    @Synchronized
    public fun snapshot(): Map<String, WorkloadPredictionAccuracyEstimate> =
        java.util.Collections.unmodifiableMap(
            values.toSortedMap().mapValuesTo(LinkedHashMap()) { (_, value) -> value.snapshot() },
        )

    private class MutableAccuracy {
        private var sampleCount = 0L
        private var meanAbsoluteError = 0L
        private var meanAbsolutePercentageErrorBasisPoints: Long? = null
        private var meanSignedError = 0L
        private var maximumAbsoluteError = 0L
        private var percentageSampleCount = 0L

        fun record(predicted: Long, actual: Long, windowSize: Int) {
            val predictedValue = java.math.BigInteger.valueOf(predicted)
            val actualValue = java.math.BigInteger.valueOf(actual)
            val signedError = actualValue.subtract(predictedValue)
            val absoluteError = signedError.abs().toClampedLong()
            val nextSampleCount = if (sampleCount == Long.MAX_VALUE) Long.MAX_VALUE else sampleCount + 1L
            val divisor = minOf(nextSampleCount, windowSize.toLong())
            meanAbsoluteError = ewma(meanAbsoluteError, absoluteError, divisor)
            meanSignedError = ewmaSigned(meanSignedError, signedError, divisor)
            maximumAbsoluteError = maxOf(maximumAbsoluteError, absoluteError)
            if (predicted > 0L) {
                val percentageError = signedError.abs()
                    .multiply(BASIS_POINTS)
                    .divide(predictedValue)
                    .toClampedLong()
                val nextPercentageCount = if (percentageSampleCount == Long.MAX_VALUE) {
                    Long.MAX_VALUE
                } else {
                    percentageSampleCount + 1L
                }
                val percentageDivisor = minOf(nextPercentageCount, windowSize.toLong())
                meanAbsolutePercentageErrorBasisPoints = meanAbsolutePercentageErrorBasisPoints
                    ?.let { ewma(it, percentageError, percentageDivisor) }
                    ?: percentageError
                percentageSampleCount = nextPercentageCount
            }
            sampleCount = nextSampleCount
        }

        fun snapshot() = WorkloadPredictionAccuracyEstimate(
            sampleCount = sampleCount,
            meanAbsoluteErrorNanos = meanAbsoluteError,
            maximumAbsoluteErrorNanos = maximumAbsoluteError,
            meanAbsolutePercentageErrorBasisPoints = meanAbsolutePercentageErrorBasisPoints,
            meanSignedErrorNanos = meanSignedError,
        )

        private fun ewma(current: Long, sample: Long, divisor: Long): Long {
            val currentValue = java.math.BigInteger.valueOf(current)
            return currentValue.add(
                java.math.BigInteger.valueOf(sample).subtract(currentValue)
                    .divide(java.math.BigInteger.valueOf(divisor)),
            ).toClampedLong()
        }

        private fun ewmaSigned(current: Long, sample: java.math.BigInteger, divisor: Long): Long {
            val currentValue = java.math.BigInteger.valueOf(current)
            return currentValue.add(
                sample.subtract(currentValue).divide(java.math.BigInteger.valueOf(divisor)),
            ).toClampedLong()
        }
    }

    private companion object {
        val BASIS_POINTS: java.math.BigInteger = java.math.BigInteger.valueOf(10_000L)
    }
}

/** Rolling-window EWMA diagnostics for one workload's compute-cost predictions. */
public data class WorkloadPredictionAccuracyEstimate(
    public val sampleCount: Long,
    public val meanAbsoluteErrorNanos: Long,
    public val maximumAbsoluteErrorNanos: Long,
    /** Basis points (100 = 1%); null when every prediction was zero. */
    public val meanAbsolutePercentageErrorBasisPoints: Long?,
    /** Positive means actual compute was slower than predicted. */
    public val meanSignedErrorNanos: Long,
)


private fun java.math.BigInteger.toClampedLong(): Long = when {
    this > java.math.BigInteger.valueOf(Long.MAX_VALUE) -> Long.MAX_VALUE
    this < java.math.BigInteger.valueOf(Long.MIN_VALUE) -> Long.MIN_VALUE
    else -> toLong()
}
