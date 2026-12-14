package dev.chunkover.topology.loader

/** Aggregate for one monotonic duration dimension. */
public data class WorkloadDurationAggregate(
    public val count: Long,
    public val totalNanos: Long,
    public val maximumNanos: Long,
) {
    public val averageNanos: Long
        get() = if (count == 0L) 0L else totalNanos / count
}

/** Immutable aggregate telemetry snapshot for one execution session. */
public data class WorkloadExecutionTelemetrySnapshot(
    public val accepted: Long,
    public val succeeded: Long,
    public val failed: Long,
    public val stale: Long,
    public val cancelled: Long,
    public val ineligible: Long,
    public val saturated: Long,
    public val closedAdmissions: Long,
    public val submissionFailures: Long,
    public val active: Long,
    public val peakActive: Long,
    public val capture: WorkloadDurationAggregate,
    public val queueWait: WorkloadDurationAggregate,
    public val compute: WorkloadDurationAggregate,
    public val completionQueueWait: WorkloadDurationAggregate,
    public val completionHandling: WorkloadDurationAggregate,
)

/**
 * Thread-safe session-scoped counters and duration aggregates.
 *
 * Individual task samples are retained separately by WorkloadExecutionSession
 * with a fixed bound. These aggregates continue to account for every accepted
 * task for the lifetime of the session.
 */
internal class WorkloadExecutionTelemetry {
    private var accepted = 0L
    private var succeeded = 0L
    private var failed = 0L
    private var stale = 0L
    private var cancelled = 0L
    private var ineligible = 0L
    private var saturated = 0L
    private var closedAdmissions = 0L
    private var submissionFailures = 0L
    private var active = 0L
    private var peakActive = 0L

    private val capture = MutableDurationAggregate()
    private val queueWait = MutableDurationAggregate()
    private val compute = MutableDurationAggregate()
    private val completionQueueWait = MutableDurationAggregate()
    private val completionHandling = MutableDurationAggregate()

    @Synchronized
    fun recordAccepted() {
        accepted++
        active++
        if (active > peakActive) peakActive = active
    }

    @Synchronized
    fun recordIneligible() { ineligible++ }

    @Synchronized
    fun recordSaturated() { saturated++ }

    @Synchronized
    fun recordClosedAdmission() { closedAdmissions++ }

    @Synchronized
    fun recordSubmissionFailure() { submissionFailures++ }

    @Synchronized
    fun recordTerminal(metrics: WorkloadTaskMetrics) {
        when (metrics.state) {
            WorkloadTaskState.PUBLISHED -> succeeded++
            WorkloadTaskState.FAILED -> failed++
            WorkloadTaskState.STALE -> stale++
            WorkloadTaskState.CANCELLED -> cancelled++
            WorkloadTaskState.QUEUED,
            WorkloadTaskState.RUNNING,
            WorkloadTaskState.COMPLETED -> return
        }
        if (active > 0L) active--
        capture.add(metrics.captureDurationNanos)
        metrics.queueWaitNanos?.let(queueWait::add)
        metrics.computeDurationNanos?.let(compute::add)
        metrics.completionQueueWaitNanos?.let(completionQueueWait::add)
        metrics.completionHandlingNanos?.let(completionHandling::add)
    }

    @Synchronized
    fun snapshot(): WorkloadExecutionTelemetrySnapshot = WorkloadExecutionTelemetrySnapshot(
        accepted = accepted,
        succeeded = succeeded,
        failed = failed,
        stale = stale,
        cancelled = cancelled,
        ineligible = ineligible,
        saturated = saturated,
        closedAdmissions = closedAdmissions,
        submissionFailures = submissionFailures,
        active = active,
        peakActive = peakActive,
        capture = capture.snapshot(),
        queueWait = queueWait.snapshot(),
        compute = compute.snapshot(),
        completionQueueWait = completionQueueWait.snapshot(),
        completionHandling = completionHandling.snapshot(),
    )

    private class MutableDurationAggregate {
        private var count = 0L
        private var total = 0L
        private var maximum = 0L

        fun add(value: Long) {
            count++
            total = if (Long.MAX_VALUE - total < value) Long.MAX_VALUE else total + value
            if (value > maximum) maximum = value
        }

        fun snapshot(): WorkloadDurationAggregate =
            WorkloadDurationAggregate(count, total, maximum)
    }
}
