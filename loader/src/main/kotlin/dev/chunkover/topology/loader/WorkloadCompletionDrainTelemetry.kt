package dev.chunkover.topology.loader

/** Immutable lifetime and most-recent measurements for owner-thread completion drains. */
public data class WorkloadCompletionDrainTelemetrySnapshot(
    public val drainCount: Long,
    public val totalCompletions: Long,
    public val lastDurationNanos: Long?,
    public val lastCompletions: Int,
    public val totalDurationNanos: Long,
    public val maximumDurationNanos: Long,
    public val averageDurationNanos: Long,
)

/**
 * Records the cost Topology itself adds while handling completed workloads.
 *
 * This is intentionally separate from the Minecraft tick-pressure sample,
 * which is captured before Topology begins draining completions.
 */
public class WorkloadCompletionDrainTelemetry {
    private var drainCount: Long = 0L
    private var totalCompletions: Long = 0L
    private var lastDurationNanos: Long? = null
    private var lastCompletions: Int = 0
    private var totalDurationNanos: Long = 0L
    private var maximumDurationNanos: Long = 0L

    @Synchronized
    public fun record(durationNanos: Long, completions: Int) {
        require(durationNanos >= 0L) { "durationNanos must not be negative" }
        require(completions >= 0) { "completions must not be negative" }
        drainCount = incrementSaturated(drainCount)
        totalCompletions = addSaturated(totalCompletions, completions.toLong())
        lastDurationNanos = durationNanos
        lastCompletions = completions
        totalDurationNanos = addSaturated(totalDurationNanos, durationNanos)
        maximumDurationNanos = maxOf(maximumDurationNanos, durationNanos)
    }

    @Synchronized
    public fun snapshot(): WorkloadCompletionDrainTelemetrySnapshot {
        return WorkloadCompletionDrainTelemetrySnapshot(
            drainCount = drainCount,
            totalCompletions = totalCompletions,
            lastDurationNanos = lastDurationNanos,
            lastCompletions = lastCompletions,
            totalDurationNanos = totalDurationNanos,
            maximumDurationNanos = maximumDurationNanos,
            averageDurationNanos = if (drainCount == 0L) 0L else totalDurationNanos / drainCount,
        )
    }

    private fun incrementSaturated(value: Long): Long =
        if (value == Long.MAX_VALUE) Long.MAX_VALUE else value + 1L

    private fun addSaturated(left: Long, right: Long): Long =
        if (Long.MAX_VALUE - left < right) Long.MAX_VALUE else left + right
}
