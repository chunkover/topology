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

        /**
         * Creates a binding whose owner-thread revision validation can yield
         * and resume on a later tick without discarding the computed result.
         */
        public fun <C : Any, S : Any, R : Any> createWithDeferredValidation(
            definition: WorkloadDefinition<C, S, R>,
            context: C,
            validate: (WorkloadCapture<S>) -> WorkloadValidationResult,
            publish: (R) -> Unit,
            onFailure: (Throwable) -> Unit = {},
        ): WorkloadExecutionBinding = WorkloadExecutionBinding(definition.descriptor) { coordinator ->
            coordinator.submitWithDeferredValidation(definition, context, validate, publish, onFailure)
        }
    }
}

/**
 * Deterministic backpressure policy for owner-thread workload admission.
 *
 * It reduces admission before the bounded executor is fully saturated, leaving
 * room for completions and avoiding repeated expensive snapshot captures.
 */
public data class WorkloadAdmissionPolicy(
    public val elevatedUtilizationThreshold: Double = 0.75,
    public val highUtilizationThreshold: Double = 0.90,
    public val elevatedMaximumSubmissions: Int = 1,
) {
    init {
        require(elevatedUtilizationThreshold in 0.0..<highUtilizationThreshold)
        require(highUtilizationThreshold <= 1.0)
        require(elevatedMaximumSubmissions >= 0)
    }

    public fun maximumSubmissions(
        requested: Int,
        load: WorkloadCoordinatorLoad,
    ): Int {
        require(requested >= 0)
        return when {
            load.availableAdmissionPermits == 0 ||
                load.utilization >= highUtilizationThreshold -> 0
            load.utilization >= elevatedUtilizationThreshold ->
                minOf(requested, elevatedMaximumSubmissions)
            else -> requested
        }
    }

    public fun decision(load: WorkloadCoordinatorLoad): String = when {
        load.availableAdmissionPermits == 0 -> "DEFERRED_CAPACITY_EXHAUSTED"
        load.utilization >= highUtilizationThreshold -> "DEFERRED_HIGH_UTILIZATION"
        load.utilization >= elevatedUtilizationThreshold -> "THROTTLED_ELEVATED_UTILIZATION"
        else -> "ADMISSION_NORMAL"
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
    public val selectedCostNanos: Long,
    public val reason: String,
    public val coordinatorUtilization: Double,
    public val admission: String,
    public val estimatedCaptureCostNanos: Long?,
    public val estimatedCompletionHandlingCostNanos: Long?,
    public val estimatedOwnerThreadCostNanos: Long?,
    public val resourceBudget: String = "NOT_EVALUATED",
    public val waitAgePumps: Long = 0L,
    public val effectivePriority: Long = priority.toLong(),
    public val baseEstimatedComputeCostNanos: Long? = null,
    public val predictionRiskPremiumNanos: Long = 0L,
    public val tailRiskPremiumNanos: Long = 0L,
)

public class WorkloadExecutionSession(
    private val coordinator: WorkloadExecutionCoordinator,
    bindings: Collection<WorkloadExecutionBinding>,
    private val maximumRetainedTaskMetrics: Int = 256,
    private val costModel: WorkloadCostModel = WorkloadCostModel(),
    private val admissionPolicy: WorkloadAdmissionPolicy = WorkloadAdmissionPolicy(),
    private val resourceBudgetPolicy: WorkloadResourceBudgetPolicy = WorkloadResourceBudgetPolicy(),
    private val costRiskPolicy: WorkloadCostRiskPolicy = WorkloadCostRiskPolicy(),
) {
    private val graph = WorkloadExecutionGraph(bindings.map { it.descriptor })
    private val bindingsById: Map<String, WorkloadExecutionBinding>
    private val active = LinkedHashMap<String, WorkloadTask<*>>()
    private val readyWaitAgePumps = LinkedHashMap<String, Long>()
    private val taskHistory = LinkedHashMap<String, WorkloadTask<*>>()
    private val diagnosticValues = LinkedHashMap<String, String>()
    private val telemetry = WorkloadExecutionTelemetry()
    private val workloadTelemetry = LinkedHashMap<String, WorkloadExecutionTelemetry>()
    private val predictedComputeCosts = LinkedHashMap<String, Long>()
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
        pumpInternal(maximumCompletions, maximumSubmissions, null,
            AdaptiveWorkloadTickBudgetController.Pressure.UNKNOWN)

    /**
     * Runs one cooperative tick-budgeted pump. The duration limit is checked
     * between callbacks and submissions; owner-thread capture and one callback
     * cannot be interrupted once started.
     */
    @Synchronized
    public fun pump(budget: WorkloadTickBudget): Int =
        pumpInternal(budget.maximumCompletions, budget.maximumSubmissions, budget.maxDurationNanos,
            AdaptiveWorkloadTickBudgetController.Pressure.UNKNOWN)

    /** Applies the latest tick-pressure observation to tail-risk ordering for this pump. */
    @Synchronized
    public fun pump(
        budget: WorkloadTickBudget,
        tickPressure: AdaptiveWorkloadTickBudgetController.Pressure,
    ): Int = pumpInternal(budget.maximumCompletions, budget.maximumSubmissions, budget.maxDurationNanos, tickPressure)

    private fun pumpInternal(
        maximumCompletions: Int,
        maximumSubmissions: Int,
        timeBudgetNanos: Long?,
        tickPressure: AdaptiveWorkloadTickBudgetController.Pressure,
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
        val load = coordinator.loadSnapshot()
        val admissionLimit = admissionPolicy.maximumSubmissions(maximumSubmissions, load)
        val ready = graph.readyWorkloads()
        val baseline = costModel.computeBaselineNanos()
        val ordered = ready.map { id ->
            val descriptor = bindingsById.getValue(id).descriptor
            val estimate = costModel.estimate(id)
            val measured = estimate?.takeIf { it.sampleCount > 0 }?.estimatedComputeCostNanos
            val baseCost = measured ?: descriptor.estimatedComputeCostNanos ?: baseline ?: Long.MAX_VALUE
            val risk = if (baseCost == Long.MAX_VALUE) {
                WorkloadCostRiskDecision(baseCost, 0L, baseCost)
            } else {
                costRiskPolicy.evaluate(
                    baseCost,
                    costModel.predictionAccuracy(id),
                    costModel.computeTailRisk(id),
                    tickPressure,
                )
            }
            val selectedCost = risk.riskAdjustedComputeCostNanos
            val waitAge = readyWaitAgePumps[id] ?: 0L
            val effectivePriority = saturatedAdd(descriptor.priority.toLong(), waitAge)
            val ownerThreadCost = estimate?.takeIf { it.captureSampleCount > 0 }
                ?.estimatedOwnerThreadCostNanos
            WorkloadSchedulingDecision(
                workloadId = id,
                priority = descriptor.priority,
                estimatedComputeCostNanos = descriptor.estimatedComputeCostNanos,
                selectedCostNanos = selectedCost,
                reason = when {
                    measured != null -> "measured_cost_model"
                    descriptor.estimatedComputeCostNanos != null -> "declared_cost_hint"
                    baseline != null -> "cohort_median_prior"
                    else -> "unknown_cost_id_fallback"
                },
                coordinatorUtilization = load.utilization,
                admission = admissionPolicy.decision(load),
                estimatedCaptureCostNanos = estimate?.estimatedCaptureCostNanos,
                estimatedCompletionHandlingCostNanos = estimate?.estimatedCompletionHandlingCostNanos,
                estimatedOwnerThreadCostNanos = ownerThreadCost ?: descriptor.estimatedOwnerThreadCostNanos,
                resourceBudget = "NOT_EVALUATED",
                waitAgePumps = waitAge,
                effectivePriority = effectivePriority,
                baseEstimatedComputeCostNanos = baseCost.takeUnless { it == Long.MAX_VALUE },
                predictionRiskPremiumNanos = risk.uncertaintyPremiumNanos,
                tailRiskPremiumNanos = risk.tailRiskPremiumNanos,
            )
        }.sortedWith(
            compareByDescending<WorkloadSchedulingDecision> { it.effectivePriority }
                .thenBy { it.estimatedOwnerThreadCostNanos ?: Long.MAX_VALUE }
                .thenBy { it.selectedCostNanos }
                .thenBy { it.workloadId },
        )
        lastSchedulingDecisions = java.util.Collections.unmodifiableList(ordered)
        var ownerCostAdmitted = 0L
        var activeBytes = 0L
        for ((id, _) in active) {
            activeBytes = saturatedAdd(activeBytes, bindingsById.getValue(id).descriptor.estimatedMemoryBytes ?: 0L)
        }
        for (decision in ordered) {
            val id = decision.workloadId
            if (submitted >= admissionLimit) break
            if (timeBudgetNanos != null &&
                System.nanoTime() - startedAtNanos >= timeBudgetNanos
            ) break
            val descriptor = bindingsById.getValue(id).descriptor
            val resourceDecision = resourceBudgetPolicy.evaluate(
                descriptor, costModel.estimate(id), coordinator.loadSnapshot(), activeBytes, ownerCostAdmitted,
            )
            lastSchedulingDecisions = java.util.Collections.unmodifiableList(
                lastSchedulingDecisions.map {
                    if (it.workloadId == id) it.copy(resourceBudget = resourceDecision.reason) else it
                },
            )
            if (!resourceDecision.allowed) continue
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
                    if (decision.reason != "unknown_cost_id_fallback") {
                        predictedComputeCosts[id] = decision.selectedCostNanos
                    }
                    ownerCostAdmitted = resourceDecision.projectedOwnerThreadCostNanos
                    descriptor.estimatedMemoryBytes?.let { activeBytes = saturatedAdd(activeBytes, it) }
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
        val statesAfterPump = graph.snapshot()
        ready.forEach { id ->
            if (statesAfterPump[id] == WorkloadExecutionGraph.State.READY) {
                readyWaitAgePumps[id] = incrementSaturated(readyWaitAgePumps[id] ?: 0L)
            } else {
                readyWaitAgePumps.remove(id)
            }
        }
        readyWaitAgePumps.keys.removeAll { statesAfterPump[it] != WorkloadExecutionGraph.State.READY }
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

    /** Immutable per-workload prediction-versus-observation diagnostics. */
    @Synchronized
    public fun predictionAccuracy(): Map<String, WorkloadPredictionAccuracyEstimate> =
        costModel.predictionAccuracySnapshot()

    /** Immutable rolling p95/p99 detached-compute duration estimates by workload. */
    @Synchronized
    public fun computeTailRisk(): Map<String, WorkloadDurationTailEstimate> =
        costModel.computeTailRiskSnapshot()

    /** Immutable diagnostics for adaptive compute-cost smoothing by workload. */
    @Synchronized
    public fun costAdaptation(): Map<String, WorkloadCostAdaptationSnapshot> =
        costModel.adaptationSnapshot()

    /** Most recent deterministic ordering of dependency-ready admission candidates. */
    @Synchronized
    public fun schedulingDecisions(): List<WorkloadSchedulingDecision> = lastSchedulingDecisions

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
        val predicted = predictedComputeCosts.remove(id)
        costModel.record(id, metrics, predicted)
        telemetry.recordTerminal(metrics)
        workloadTelemetry.getValue(id).recordTerminal(metrics)
    }

    private fun refreshClosedTelemetry() {
        if (closed) {
            coordinator.drainCompletions()
            reconcileCompleted()
        }
    }

    private fun incrementSaturated(value: Long): Long = if (value == Long.MAX_VALUE) value else value + 1L

    private fun saturatedAdd(left: Long, right: Long): Long =
        if (Long.MAX_VALUE - left < right) Long.MAX_VALUE else left + right

    private fun formatFailure(stage: String, failure: Throwable): String {
        val type = failure::class.qualifiedName ?: failure::class.simpleName ?: "Throwable"
        val message = failure.message?.takeIf { it.isNotBlank() } ?: "no message"
        return "$stage: $type: $message"
    }
}
