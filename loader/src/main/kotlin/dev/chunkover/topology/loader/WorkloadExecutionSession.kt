package dev.chunkover.topology.loader

/**
 * Type-erased session adapter created from a typed definition. The generic
 * callbacks remain captured inside the factory; the session never casts a
 * snapshot or result.
 */
public class WorkloadExecutionBinding internal constructor(
    public val descriptor: WorkloadDescriptor,
    internal val submit: (WorkloadExecutionCoordinator) -> WorkloadSubmission<*>,
) {
    public companion object {
        public fun <C : Any, S : Any, R : Any> create(
            definition: WorkloadDefinition<C, S, R>,
            context: C,
            isCurrent: (WorkloadCapture<S>) -> Boolean,
            publish: (R) -> Unit,
            onFailure: (Throwable) -> Unit = {},
        ): WorkloadExecutionBinding = WorkloadExecutionBinding(definition.descriptor) { coordinator ->
            coordinator.submit(definition, context, isCurrent, publish, onFailure)
        }
    }
}

/**
 * Owner-thread driver that connects dependency readiness to the bounded
 * coordinator. Call [pump] on the Minecraft owner thread each tick.
 *
 * This class deliberately accepts explicit bindings: registering a definition
 * in WorkloadRegistry alone never opts it into execution.
 */
public data class WorkloadSchedulingDecision(
    public val workloadId: String,
    public val priority: Int,
    public val estimatedComputeCostNanos: Long?,
    public val measuredComputeAverageNanos: Long?,
    public val selectedCostNanos: Long,
    public val reason: String,
)

public class WorkloadExecutionSession(
    private val coordinator: WorkloadExecutionCoordinator,
    bindings: Collection<WorkloadExecutionBinding>,
    private val maximumRetainedTaskMetrics: Int = 256,
) {
    private val graph = WorkloadExecutionGraph(bindings.map { it.descriptor })
    private val bindingsById: Map<String, WorkloadExecutionBinding>
    private val active = LinkedHashMap<String, WorkloadTask<*>>()
    private val taskHistory = LinkedHashMap<String, WorkloadTask<*>>()
    private val diagnosticValues = LinkedHashMap<String, String>()
    private val telemetry = WorkloadExecutionTelemetry()
    private val workloadTelemetry = LinkedHashMap<String, WorkloadExecutionTelemetry>()
    private var closed = false
    private var lastSchedulingDecisions: List<WorkloadSchedulingDecision> = emptyList()

    init {
        require(maximumRetainedTaskMetrics > 0) { "maximumRetainedTaskMetrics must be positive" }
        val map = LinkedHashMap<String, WorkloadExecutionBinding>()
        bindings.forEach { binding ->
            require(map.putIfAbsent(binding.descriptor.id, binding) == null) {
                "duplicate workload binding: ${binding.descriptor.id}"
            }
        }
        bindingsById = java.util.Collections.unmodifiableMap(map)
        map.keys.forEach { workloadTelemetry[it] = WorkloadExecutionTelemetry() }
    }

    /** Drains owner-thread completions, reconciles outcomes, then submits ready work. */
    @Synchronized
    public fun pump(maximumCompletions: Int = Int.MAX_VALUE, maximumSubmissions: Int = Int.MAX_VALUE): Int =
        pumpInternal(maximumCompletions, maximumSubmissions, null)

    /**
     * Runs one cooperative tick-budgeted pump. The duration limit is checked
     * between callbacks and submissions; owner-thread capture and one callback
     * cannot be interrupted once started.
     */
    @Synchronized
    public fun pump(budget: WorkloadTickBudget): Int =
        pumpInternal(budget.maximumCompletions, budget.maximumSubmissions, budget.maxDurationNanos)

    private fun pumpInternal(
        maximumCompletions: Int,
        maximumSubmissions: Int,
        timeBudgetNanos: Long?,
    ): Int {
        check(!closed) { "workload execution session is closed" }
        require(maximumCompletions >= 0) { "maximumCompletions must not be negative" }
        require(maximumSubmissions >= 0) { "maximumSubmissions must not be negative" }
        val startedAtNanos = System.nanoTime()
        val drained = if (timeBudgetNanos == null) {
            coordinator.drainCompletions(maximumCompletions)
        } else {
            coordinator.drainCompletions(maximumCompletions, timeBudgetNanos)
        }
        reconcileCompleted()
        var submitted = 0
        val ready = graph.readyWorkloads()
        val workloadSnapshots = telemetryByWorkloadSnapshot()
        val ordered = ready.map { id ->
            val descriptor = bindingsById.getValue(id).descriptor
            val measured = workloadSnapshots.getValue(id).compute.takeIf { it.count > 0L }?.averageNanos
            val selectedCost = measured ?: descriptor.estimatedComputeCostNanos ?: Long.MAX_VALUE
            WorkloadSchedulingDecision(
                workloadId = id,
                priority = descriptor.priority,
                estimatedComputeCostNanos = descriptor.estimatedComputeCostNanos,
                measuredComputeAverageNanos = measured,
                selectedCostNanos = selectedCost,
                reason = when {
                    measured != null -> "measured_compute_average"
                    descriptor.estimatedComputeCostNanos != null -> "declared_cost_hint"
                    else -> "unknown_cost_id_fallback"
                },
            )
        }.sortedWith(
            compareByDescending<WorkloadSchedulingDecision> { it.priority }
                .thenBy { it.selectedCostNanos }
                .thenBy { it.workloadId },
        )
        lastSchedulingDecisions = java.util.Collections.unmodifiableList(ordered)
        for (decision in ordered) {
            val id = decision.workloadId
            if (submitted >= maximumSubmissions) break
            if (timeBudgetNanos != null &&
                System.nanoTime() - startedAtNanos >= timeBudgetNanos
            ) break
            val result = try {
                bindingsById.getValue(id).submit(coordinator)
            } catch (failure: Throwable) {
                diagnosticValues[id] = formatFailure("SUBMISSION_FAILED", failure)
                telemetry.recordSubmissionFailure()
                workloadTelemetry.getValue(id).recordSubmissionFailure()
                graph.start(id)
                graph.fail(id)
                submitted++
                continue
            }
            when (result) {
                is WorkloadSubmission.Accepted<*> -> {
                    graph.start(id)
                    active[id] = result.task
                    telemetry.recordAccepted()
                    workloadTelemetry.getValue(id).recordAccepted()
                    taskHistory[id] = result.task
                    while (taskHistory.size > maximumRetainedTaskMetrics) {
                        taskHistory.remove(taskHistory.keys.first())
                    }
                    submitted++
                }
                is WorkloadSubmission.Ineligible -> {
                    diagnosticValues[id] = "INELIGIBLE: ${result.reason}"
                    telemetry.recordIneligible()
                    workloadTelemetry.getValue(id).recordIneligible()
                    graph.start(id)
                    graph.fail(id)
                    submitted++
                }
                WorkloadSubmission.SATURATED -> {
                    telemetry.recordSaturated()
                    workloadTelemetry.getValue(id).recordSaturated()
                    break
                }
                WorkloadSubmission.CLOSED -> {
                    telemetry.recordClosedAdmission()
                    workloadTelemetry.getValue(id).recordClosedAdmission()
                    graph.cancel(id)
                    submitted++
                }
            }
        }
        return drained + submitted
    }

    /** Requests cancellation of one active or not-yet-started workload. */
    @Synchronized
    public fun cancel(id: String): Boolean {
        check(!closed) { "workload execution session is closed" }
        val state = graph.snapshot()[id] ?: throw IllegalArgumentException("unknown workload ID: $id")
        if (state !in setOf(
                WorkloadExecutionGraph.State.BLOCKED,
                WorkloadExecutionGraph.State.READY,
                WorkloadExecutionGraph.State.RUNNING,
            )
        ) return false
        val task = active[id]
        if (task != null && !task.requestCancellation()) {
            reconcileCompleted()
            return false
        }
        graph.cancel(id)
        return true
    }

    /** Stops new submissions and requests cancellation of already-running work. */
    @Synchronized
    public fun close() {
        if (closed) return
        closed = true
        graph.cancelPending()
        active.forEach { (id, task) ->
            if (task.requestCancellation()) {
                if (graph.snapshot()[id] == WorkloadExecutionGraph.State.RUNNING) graph.cancel(id)
            }
        }
        reconcileCompleted()
    }

    @Synchronized
    public fun snapshot(): Map<String, WorkloadExecutionGraph.State> = graph.snapshot()

    @Synchronized
    public fun isComplete(): Boolean = graph.isComplete()

    /** Immutable aggregate counters and duration summaries for this session. */
    @Synchronized
    public fun telemetry(): WorkloadExecutionTelemetrySnapshot {
        refreshClosedTelemetry()
        return telemetry.snapshot()
    }

    /** Immutable aggregate telemetry indexed by workload ID. */
    @Synchronized
    public fun telemetryByWorkload(): Map<String, WorkloadExecutionTelemetrySnapshot> {
        refreshClosedTelemetry()
        return java.util.Collections.unmodifiableMap(
            workloadTelemetry.mapValuesTo(LinkedHashMap()) { (_, value) -> value.snapshot() },
        )
    }

    /** Immutable timing snapshots for the most recently accepted workloads. */
    @Synchronized
    public fun metrics(): Map<String, WorkloadTaskMetrics> =
        java.util.Collections.unmodifiableMap(
            taskHistory.mapValuesTo(LinkedHashMap()) { (_, task) -> task.metrics() },
        )

    /** Most recent deterministic ordering of dependency-ready admission candidates. */
    @Synchronized
    public fun schedulingDecisions(): List<WorkloadSchedulingDecision> = lastSchedulingDecisions

    private fun telemetryByWorkloadSnapshot(): Map<String, WorkloadExecutionTelemetrySnapshot> =
        workloadTelemetry.mapValues { (_, value) -> value.snapshot() }

    /** Immutable per-workload failure and eligibility diagnostics. */
    @Synchronized
    public fun diagnostics(): Map<String, String> =
        java.util.Collections.unmodifiableMap(LinkedHashMap(diagnosticValues))

    private fun reconcileCompleted() {
        val iterator = active.iterator()
        while (iterator.hasNext()) {
            val (id, task) = iterator.next()
            when (task.state) {
                WorkloadTaskState.PUBLISHED -> {
                    recordTerminal(id, task.metrics())
                    graph.succeed(id)
                    iterator.remove()
                }
                WorkloadTaskState.STALE -> {
                    recordTerminal(id, task.metrics())
                    graph.markStale(id)
                    iterator.remove()
                }
                WorkloadTaskState.FAILED -> {
                    recordTerminal(id, task.metrics())
                    task.failure?.let { diagnosticValues[id] = formatFailure("EXECUTION_FAILED", it) }
                    graph.fail(id)
                    iterator.remove()
                }
                WorkloadTaskState.CANCELLED -> {
                    recordTerminal(id, task.metrics())
                    if (graph.snapshot()[id] == WorkloadExecutionGraph.State.RUNNING) graph.cancel(id)
                    iterator.remove()
                }
                WorkloadTaskState.QUEUED,
                WorkloadTaskState.RUNNING,
                WorkloadTaskState.COMPLETED -> Unit
            }
        }
    }

    private fun recordTerminal(id: String, metrics: WorkloadTaskMetrics) {
        telemetry.recordTerminal(metrics)
        workloadTelemetry.getValue(id).recordTerminal(metrics)
    }

    private fun refreshClosedTelemetry() {
        if (closed) {
            coordinator.drainCompletions()
            reconcileCompleted()
        }
    }

    private fun formatFailure(stage: String, failure: Throwable): String {
        val type = failure::class.qualifiedName ?: failure::class.simpleName ?: "Throwable"
        val message = failure.message?.takeIf { it.isNotBlank() } ?: "no message"
        return "$stage: $type: $message"
    }
}
