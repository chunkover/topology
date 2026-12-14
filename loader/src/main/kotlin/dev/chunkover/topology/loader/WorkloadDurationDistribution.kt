package dev.chunkover.topology.loader

/**
 * Bounded rolling distribution of detached-compute durations per workload.
 *
 * The ring retains only the most recent [windowSize] compute observations.
 * Percentiles use nearest-rank selection, so small samples intentionally
 * produce conservative upper-tail estimates (often equal to the maximum).
 * Queueing and owner-thread phases are never recorded here.
 */
public class WorkloadDurationDistribution(
    public val windowSize: Int = 64,
) {
    init {
        require(windowSize > 0) { "windowSize must be positive" }
    }

    private val values = LinkedHashMap<String, MutableWindow>()

    @Synchronized
    public fun record(workloadId: String, durationNanos: Long) {
        require(workloadId.matches(Regex("[a-z0-9][a-z0-9_.-]{1,127}"))) {
            "workloadId must be a stable workload identifier"
        }
        require(durationNanos >= 0L) { "durationNanos must not be negative" }
        values.getOrPut(workloadId) { MutableWindow(windowSize) }.record(durationNanos)
    }

    @Synchronized
    public fun estimate(workloadId: String): WorkloadDurationTailEstimate? =
        values[workloadId]?.snapshot()

    @Synchronized
    public fun snapshot(): Map<String, WorkloadDurationTailEstimate> =
        java.util.Collections.unmodifiableMap(
            values.toSortedMap().mapValuesTo(LinkedHashMap()) { (_, value) -> value.snapshot() },
        )

    private class MutableWindow(private val capacity: Int) {
        private val samples = LongArray(capacity)
        private var nextIndex = 0
        private var retainedCount = 0
        private var totalCount = 0L

        fun record(durationNanos: Long) {
            samples[nextIndex] = durationNanos
            nextIndex = (nextIndex + 1) % capacity
            if (retainedCount < capacity) retainedCount++
            if (totalCount < Long.MAX_VALUE) totalCount++
        }

        fun snapshot(): WorkloadDurationTailEstimate {
            val ordered = samples.take(retainedCount).sorted()
            return WorkloadDurationTailEstimate(
                sampleCount = totalCount,
                retainedSampleCount = retainedCount,
                p95ComputeDurationNanos = ordered[nearestRankIndex(retainedCount, 95)],
                p99ComputeDurationNanos = ordered[nearestRankIndex(retainedCount, 99)],
            )
        }

        private fun nearestRankIndex(count: Int, percentile: Int): Int =
            ((count * percentile + 99) / 100 - 1).coerceAtLeast(0)
    }
}

/** Immutable upper-tail estimates from a bounded rolling window. */
public data class WorkloadDurationTailEstimate(
    /** Total observations, saturating at Long.MAX_VALUE. */
    public val sampleCount: Long,
    /** Number of recent observations currently retained in the rolling window. */
    public val retainedSampleCount: Int,
    /** Nearest-rank 95th percentile of retained detached-compute durations. */
    public val p95ComputeDurationNanos: Long,
    /** Nearest-rank 99th percentile of retained detached-compute durations. */
    public val p99ComputeDurationNanos: Long,
)
