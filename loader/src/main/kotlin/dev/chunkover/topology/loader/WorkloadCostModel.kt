package dev.chunkover.topology.loader

/**
 * In-memory, shareable cost history for detached workload computation.
 *
 * Reuse one instance across execution sessions to carry estimates between
 * sessions. The model deliberately does not persist to disk or infer costs
 * across different workload IDs.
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
        require(workloadId.matches(Regex("[a-z0-9][a-z0-9_.-]{1,127}"))) {
            "workloadId must be a stable workload identifier"
        }
        require(durationNanos >= 0L) { "durationNanos must not be negative" }
        val estimate = estimates.getOrPut(workloadId) { MutableEstimate() }
        estimate.add(durationNanos, windowSize)
    }

    /** Returns the current estimate and retained sample count for one workload. */
    @Synchronized
    public fun estimate(workloadId: String): WorkloadCostEstimate? =
        estimates[workloadId]?.snapshot()

    /** Returns a stable, immutable snapshot ordered by workload ID. */
    @Synchronized
    public fun snapshot(): Map<String, WorkloadCostEstimate> =
        java.util.Collections.unmodifiableMap(
            estimates.toSortedMap().mapValuesTo(LinkedHashMap()) { (_, value) -> value.snapshot() },
        )

    private class MutableEstimate {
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
            // Both operands are non-negative Long values, so their difference
            // remains representable. The update stays between the two values.
            estimateNanos += (sampleNanos - estimateNanos) / divisor
            if (sampleCount < windowSize) sampleCount++
        }

        fun snapshot(): WorkloadCostEstimate = WorkloadCostEstimate(estimateNanos, sampleCount)
    }
}

/** Immutable per-workload measured-cost estimate. */
public data class WorkloadCostEstimate(
    public val estimatedComputeCostNanos: Long,
    public val sampleCount: Int,
)
