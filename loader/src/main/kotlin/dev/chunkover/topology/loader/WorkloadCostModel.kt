package dev.chunkover.topology.loader

/**
 * In-memory, shareable multi-dimensional cost history for workload execution.
 *
 * Capture and completion handling are owner-thread costs; compute is detached
 * worker cost. Each dimension has an independent bounded-memory integer EWMA.
 * Compute smoothing reacts to repeated, material prediction errors and returns
 * to its configured window only after sustained accuracy.
 */
public class WorkloadCostModel(
    public val windowSize: Int = 8,
    public val highPredictionErrorBasisPoints: Long = 5_000L,
    public val accuratePredictionErrorBasisPoints: Long = 1_000L,
    public val requiredConsecutiveHighErrors: Int = 2,
    public val requiredConsecutiveAccurateSamples: Int = 3,
    public val minimumAdaptiveWindowSize: Int = minOf(2, windowSize),
    public val tailWindowSize: Int = 64,
) {
    init {
        require(windowSize > 0) { "windowSize must be positive" }
        require(highPredictionErrorBasisPoints > accuratePredictionErrorBasisPoints)
        require(accuratePredictionErrorBasisPoints >= 0L)
        require(requiredConsecutiveHighErrors > 0)
        require(requiredConsecutiveAccurateSamples > 0)
        require(minimumAdaptiveWindowSize > 0 && minimumAdaptiveWindowSize <= windowSize)
        require(tailWindowSize > 0) { "tailWindowSize must be positive" }
    }

    private val estimates = LinkedHashMap<String, MutableEstimate>()
    private val predictionAccuracyHistory = WorkloadPredictionAccuracy()
    private val computeTailHistory = WorkloadDurationDistribution(tailWindowSize)

    /** Records one measured detached-compute duration in nanoseconds. */
    @Synchronized
    public fun record(workloadId: String, durationNanos: Long) {
        validateWorkloadId(workloadId)
        require(durationNanos >= 0L) { "durationNanos must not be negative" }
        estimates.getOrPut(workloadId) { MutableEstimate(windowSize) }
            .compute.add(durationNanos, windowSize)
        computeTailHistory.record(workloadId, durationNanos)
    }

    /** Records all available timing dimensions from one completed task. */
    @Synchronized
    public fun record(workloadId: String, metrics: WorkloadTaskMetrics) {
        recordInternal(workloadId, metrics, null)
    }

    /**
     * Records task timings and evaluates the prediction used for this execution.
     * Only repeated, material compute prediction errors reduce the compute EWMA
     * window; capture and completion handling retain their independent windows.
     */
    @Synchronized
    public fun record(
        workloadId: String,
        metrics: WorkloadTaskMetrics,
        predictedComputeCostNanos: Long?,
    ) {
        recordInternal(workloadId, metrics, predictedComputeCostNanos)
    }

    private fun recordInternal(
        workloadId: String,
        metrics: WorkloadTaskMetrics,
        predictedComputeCostNanos: Long?,
    ) {
        validateWorkloadId(workloadId)
        require(metrics.captureDurationNanos >= 0L)
        require(metrics.computeDurationNanos == null || metrics.computeDurationNanos >= 0L)
        require(metrics.completionHandlingNanos == null || metrics.completionHandlingNanos >= 0L)
        require(predictedComputeCostNanos == null || predictedComputeCostNanos >= 0L)
        val estimate = estimates.getOrPut(workloadId) { MutableEstimate(windowSize) }
        estimate.capture.add(metrics.captureDurationNanos, windowSize)
        val actualCompute = metrics.computeDurationNanos
        if (actualCompute != null) {
            predictedComputeCostNanos?.let { prediction ->
                predictionAccuracyHistory.record(workloadId, prediction, actualCompute)
            }
            estimate.adaptComputeWindow(predictedComputeCostNanos, actualCompute)
            estimate.compute.add(actualCompute, estimate.effectiveComputeWindowSize)
            computeTailHistory.record(workloadId, actualCompute)
        }
        metrics.completionHandlingNanos?.let { estimate.completionHandling.add(it, windowSize) }
    }

    /** Returns the current estimate and per-dimension retained sample counts. */
    @Synchronized
    public fun estimate(workloadId: String): WorkloadCostEstimate? =
        estimates[workloadId]?.snapshot()

    /** Returns the current adaptive smoothing state for one workload. */
    @Synchronized
    public fun adaptation(workloadId: String): WorkloadCostAdaptationSnapshot? =
        estimates[workloadId]?.adaptationSnapshot()

    /** Returns prediction accuracy accumulated across sessions sharing this model. */
    @Synchronized
    public fun predictionAccuracy(workloadId: String): WorkloadPredictionAccuracyEstimate? =
        predictionAccuracyHistory.estimate(workloadId)

    /** Returns immutable prediction accuracy diagnostics ordered by workload ID. */
    @Synchronized
    public fun predictionAccuracySnapshot(): Map<String, WorkloadPredictionAccuracyEstimate> =
        predictionAccuracyHistory.snapshot()

    /** Returns the bounded rolling compute-duration tail estimate for one workload. */
    @Synchronized
    public fun computeTailRisk(workloadId: String): WorkloadDurationTailEstimate? =
        computeTailHistory.estimate(workloadId)

    /** Returns immutable rolling compute-duration tail estimates ordered by workload ID. */
    @Synchronized
    public fun computeTailRiskSnapshot(): Map<String, WorkloadDurationTailEstimate> =
        computeTailHistory.snapshot()

    /** Returns immutable adaptive smoothing diagnostics ordered by workload ID. */
    @Synchronized
    public fun adaptationSnapshot(): Map<String, WorkloadCostAdaptationSnapshot> =
        java.util.Collections.unmodifiableMap(
            estimates.toSortedMap().mapValuesTo(LinkedHashMap()) { (_, value) -> value.adaptationSnapshot() },
        )

    /** Returns the lower median of measured compute estimates as an ordering-only cold-start prior. */
    @Synchronized
    public fun computeBaselineNanos(): Long? {
        val values = estimates.values.mapNotNull { value ->
            val snapshot = value.compute.snapshot()
            snapshot.first?.takeIf { snapshot.second > 0 }
        }.sorted()
        return values.getOrNull((values.size - 1) / 2)
    }

    /** Returns a stable, immutable snapshot ordered by workload ID. */
    @Synchronized
    public fun snapshot(): Map<String, WorkloadCostEstimate> =
        java.util.Collections.unmodifiableMap(
            estimates.toSortedMap().mapValuesTo(LinkedHashMap()) { (_, value) -> value.snapshot() },
        )

    private fun validateWorkloadId(workloadId: String) {
        require(workloadId.matches(Regex("[a-z0-9][a-z0-9_.-]{1,127}"))) {
            "workloadId must be a stable workload identifier"
        }
    }

    private inner class MutableEstimate(baseWindowSize: Int) {
        val capture = MutableDimension()
        val compute = MutableDimension()
        val completionHandling = MutableDimension()
        private val configuredWindowSize = baseWindowSize
        var effectiveComputeWindowSize: Int = baseWindowSize
            private set
        private var consecutiveHighErrors = 0
        private var consecutiveAccurateSamples = 0
        private var lastErrorBasisPoints: Long? = null
        private var adaptationState = "STABLE"

        fun adaptComputeWindow(predicted: Long?, actual: Long) {
            // Do not calibrate a cold-start sample against a hint or cohort prior:
            // there is no workload-specific measured baseline to adapt yet.
            if (predicted == null || compute.snapshot().second == 0 || predicted == 0L) return
            val error = java.math.BigInteger.valueOf(actual)
                .subtract(java.math.BigInteger.valueOf(predicted))
                .abs()
            val errorBasisPoints = error.multiply(PERCENTAGE_BASIS_POINTS)
                .divide(java.math.BigInteger.valueOf(predicted))
                .toClampedLong()
            lastErrorBasisPoints = errorBasisPoints
            when {
                errorBasisPoints >= highPredictionErrorBasisPoints -> {
                    consecutiveHighErrors = incrementSaturated(consecutiveHighErrors)
                    consecutiveAccurateSamples = 0
                    if (consecutiveHighErrors >= requiredConsecutiveHighErrors &&
                        effectiveComputeWindowSize > minimumAdaptiveWindowSize
                    ) {
                        effectiveComputeWindowSize = maxOf(
                            minimumAdaptiveWindowSize,
                            effectiveComputeWindowSize / 2,
                        )
                        consecutiveHighErrors = 0
                        adaptationState = "RESPONDING_TO_HIGH_ERROR"
                    }
                }
                errorBasisPoints <= accuratePredictionErrorBasisPoints -> {
                    consecutiveAccurateSamples = incrementSaturated(consecutiveAccurateSamples)
                    consecutiveHighErrors = 0
                    if (consecutiveAccurateSamples >= requiredConsecutiveAccurateSamples &&
                        effectiveComputeWindowSize < configuredWindowSize
                    ) {
                        effectiveComputeWindowSize = configuredWindowSize
                        adaptationState = "RECOVERED_TO_BASE_WINDOW"
                    } else if (effectiveComputeWindowSize == configuredWindowSize) {
                        adaptationState = "STABLE"
                    }
                }
                else -> {
                    consecutiveHighErrors = 0
                    consecutiveAccurateSamples = 0
                    adaptationState = "HOLDING"
                }
            }
        }

        fun snapshot(): WorkloadCostEstimate {
            val computeSnapshot = compute.snapshot()
            val captureSnapshot = capture.snapshot()
            val completionSnapshot = completionHandling.snapshot()
            return WorkloadCostEstimate(
                estimatedComputeCostNanos = computeSnapshot.first ?: 0L,
                sampleCount = computeSnapshot.second,
                estimatedCaptureCostNanos = captureSnapshot.first,
                captureSampleCount = captureSnapshot.second,
                estimatedCompletionHandlingCostNanos = completionSnapshot.first,
                completionHandlingSampleCount = completionSnapshot.second,
            )
        }

        fun adaptationSnapshot() = WorkloadCostAdaptationSnapshot(
            effectiveWindowSize = effectiveComputeWindowSize,
            configuredWindowSize = configuredWindowSize,
            lastPredictionErrorBasisPoints = lastErrorBasisPoints,
            consecutiveHighErrorSamples = consecutiveHighErrors,
            consecutiveAccurateSamples = consecutiveAccurateSamples,
            state = adaptationState,
        )
    }

    private class MutableDimension {
        private var initialized = false
        private var estimateNanos = 0L
        private var sampleCount = 0

        fun add(sampleNanos: Long, windowSize: Int) {
            if (!initialized) {
                estimateNanos = sampleNanos
                sampleCount = 1
                initialized = true
                return
            }
            val divisor = minOf(sampleCount.toLong() + 1L, windowSize.toLong())
            val current = java.math.BigInteger.valueOf(estimateNanos)
            val sample = java.math.BigInteger.valueOf(sampleNanos)
            val next = current.add(sample.subtract(current).divide(java.math.BigInteger.valueOf(divisor)))
            estimateNanos = next.toLong()
            if (sampleCount < windowSize) sampleCount++
        }

        fun snapshot(): Pair<Long?, Int> =
            if (initialized) estimateNanos to sampleCount else null to 0
    }

    private fun incrementSaturated(value: Int): Int = if (value == Int.MAX_VALUE) value else value + 1

    private companion object {
        val PERCENTAGE_BASIS_POINTS: java.math.BigInteger = java.math.BigInteger.valueOf(10_000L)
    }
}

/** Immutable adaptive smoothing diagnostics for one workload. */
public data class WorkloadCostAdaptationSnapshot(
    public val effectiveWindowSize: Int,
    public val configuredWindowSize: Int,
    public val lastPredictionErrorBasisPoints: Long?,
    public val consecutiveHighErrorSamples: Int,
    public val consecutiveAccurateSamples: Int,
    public val state: String,
)

/** Immutable per-workload estimates, with independent sample counts per dimension. */
public data class WorkloadCostEstimate(
    public val estimatedComputeCostNanos: Long,
    public val sampleCount: Int,
    public val estimatedCaptureCostNanos: Long? = null,
    public val captureSampleCount: Int = 0,
    public val estimatedCompletionHandlingCostNanos: Long? = null,
    public val completionHandlingSampleCount: Int = 0,
) {
    /** Estimated cost charged to the Minecraft owner thread. */
    public val estimatedOwnerThreadCostNanos: Long
        get() = addSaturated(
            estimatedCaptureCostNanos ?: 0L,
            estimatedCompletionHandlingCostNanos ?: 0L,
        )

    private fun addSaturated(left: Long, right: Long): Long =
        if (Long.MAX_VALUE - left < right) Long.MAX_VALUE else left + right
}

private val PERCENTAGE_BASIS_POINTS: java.math.BigInteger = java.math.BigInteger.valueOf(10_000L)

private fun java.math.BigInteger.toClampedLong(): Long = when {
    this > java.math.BigInteger.valueOf(Long.MAX_VALUE) -> Long.MAX_VALUE
    this < java.math.BigInteger.valueOf(Long.MIN_VALUE) -> Long.MIN_VALUE
    else -> toLong()
}
