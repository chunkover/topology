package dev.chunkover.topology.loader

/**
 * Per-owner-tick limits for draining completions and admitting detached work.
 *
 * The duration is a cooperative budget: checks happen between completion
 * callbacks and workload submissions. A callback or snapshot provider already
 * executing on the owner thread cannot be preempted.
 */
public data class WorkloadTickBudget(
    public val maxDurationNanos: Long,
    public val maximumCompletions: Int,
    public val maximumSubmissions: Int,
) {
    init {
        require(maxDurationNanos >= 0L) { "maxDurationNanos must not be negative" }
        require(maximumCompletions >= 0) { "maximumCompletions must not be negative" }
        require(maximumSubmissions >= 0) { "maximumSubmissions must not be negative" }
    }

    public companion object {
        /** A conservative starting policy; tune only from measured server behavior. */
        public val CONSERVATIVE: WorkloadTickBudget =
            WorkloadTickBudget(
                maxDurationNanos = 500_000L,
                maximumCompletions = 2,
                maximumSubmissions = 2,
            )
    }
}
