package dev.chunkover.topology.loader

/**
 * In-memory, shareable multi-dimensional cost history for workload execution.
 *
 * Capture and completion handling are owner-thread costs; compute is detached
 * worker cost. Each dimension has an independent bounded-memory integer EWMA.
 * Reuse one instance across sessions to carry estimates between sessions.
 */
public class WorkloadCostModel(
    public val windowSize: Int = 8,
) {
    init {
        require(windowSize > 0) { "windowSize must be positive" }
    }

    private val estimates = LinkedHashMap<String, MutableEstimate>()

    /** Records one measured detached-compute duration in nanoseconds. */
    @Synchronized
    public fun record(workloadId: String, durationNanos: Long) {
        validateWorkloadId(workloadId)
        require(durationNanos >= 0L) { "durationNanos must not be negative" }
        estimates.getOrPut(workloadId) { MutableEstimate() }.compute.add(durationNanos, windowSize)
    }

    /** Records all available timing dimensions from one completed task. */
    @Synchronized
    public fun record(workloadId: String, metrics: WorkloadTaskMetrics) {
        validateWorkloadId(workloadId)
        require(metrics.captureDurationNanos >= 0L)
        require(metrics.computeDurationNanos == null || metrics.computeDurationNanos >= 0L)
        require(metrics.completionHandlingNanos == null || metrics.completionHandlingNanos >= 0L)
        val estimate = estimates.getOrPut(workloadId) { MutableEstimate() }
        estimate.capture.add(metrics.captureDurationNanos, windowSize)
        metrics.computeDurationNanos?.let { estimate.compute.add(it, windowSize) }
        metrics.completionHandlingNanos?.let { estimate.completionHandling.add(it, windowSize) }
    }

    /** Returns the current estimate and per-dimension retained sample counts. */
    @Synchronized
    public fun estimate(workloadId: String): WorkloadCostEstimate? =
        estimates[workloadId]?.snapshot()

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

    private class MutableEstimate {
        val capture = MutableDimension()
        val compute = MutableDimension()
        val completionHandling = MutableDimension()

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
            // BigInteger prevents signed overflow when the endpoints are far apart.
            val current = java.math.BigInteger.valueOf(estimateNanos)
            val sample = java.math.BigInteger.valueOf(sampleNanos)
            val next = current.add(sample.subtract(current).divide(java.math.BigInteger.valueOf(divisor)))
            estimateNanos = next.toLong()
            if (sampleCount < windowSize) sampleCount++
        }

        fun snapshot(): Pair<Long?, Int> =
            if (initialized) estimateNanos to sampleCount else null to 0
    }
}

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
