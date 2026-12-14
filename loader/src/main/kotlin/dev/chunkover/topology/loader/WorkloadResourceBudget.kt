package dev.chunkover.topology.loader

/** Deterministic admission ceilings for owner-thread, worker, completion and declared-memory resources. */
public data class WorkloadResourceBudget(
    public val maximumOwnerThreadCostNanosPerPump: Long = 2_000_000L,
    public val maximumConcurrentWorkers: Int = 4,
    public val maximumPendingCompletions: Int = 8,
    public val maximumEstimatedInFlightBytes: Long? = null,
) {
    init {
        require(maximumOwnerThreadCostNanosPerPump >= 0L)
        require(maximumConcurrentWorkers >= 0)
        require(maximumPendingCompletions >= 0)
        require(maximumEstimatedInFlightBytes == null || maximumEstimatedInFlightBytes >= 0L)
    }
}

public data class WorkloadResourceBudgetDecision(
    public val allowed: Boolean,
    public val reason: String,
    public val projectedOwnerThreadCostNanos: Long,
    public val projectedConcurrentWorkers: Int,
    public val projectedPendingCompletions: Int,
    public val projectedEstimatedInFlightBytes: Long?,
)

public class WorkloadResourceBudgetPolicy(
    public val budget: WorkloadResourceBudget = WorkloadResourceBudget(),
) {
    public fun evaluate(
        descriptor: WorkloadDescriptor,
        estimate: WorkloadCostEstimate?,
        load: WorkloadCoordinatorLoad,
        activeEstimatedBytes: Long,
        ownerThreadCostAlreadyAdmittedNanos: Long,
    ): WorkloadResourceBudgetDecision {
        val ownerCost = estimate?.takeIf { it.captureSampleCount > 0 }?.estimatedOwnerThreadCostNanos
            ?: descriptor.estimatedOwnerThreadCostNanos
        val projectedOwner = add(ownerThreadCostAlreadyAdmittedNanos, ownerCost ?: 0L)
        val projectedWorkers = add(add(load.activeWorkers, load.queuedWorkers), 1)
        val projectedCompletions = add(load.pendingCompletions, 1)
        val projectedBytes = descriptor.estimatedMemoryBytes?.let { add(activeEstimatedBytes, it) }
        val reason = when {
            projectedOwner > budget.maximumOwnerThreadCostNanosPerPump -> "DEFERRED_OWNER_THREAD_BUDGET"
            projectedWorkers > budget.maximumConcurrentWorkers -> "DEFERRED_WORKER_CONCURRENCY_BUDGET"
            projectedCompletions > budget.maximumPendingCompletions -> "DEFERRED_COMPLETION_BACKLOG_BUDGET"
            budget.maximumEstimatedInFlightBytes != null && descriptor.estimatedMemoryBytes == null ->
                "DEFERRED_UNKNOWN_MEMORY_ESTIMATE"
            budget.maximumEstimatedInFlightBytes != null && projectedBytes!! > budget.maximumEstimatedInFlightBytes ->
                "DEFERRED_MEMORY_BUDGET"
            ownerCost == null -> "ALLOWED_UNKNOWN_OWNER_THREAD_COST"
            else -> "RESOURCE_BUDGET_ALLOWED"
        }
        return WorkloadResourceBudgetDecision(
            reason.startsWith("ALLOWED_") || reason == "RESOURCE_BUDGET_ALLOWED",
            reason, projectedOwner, projectedWorkers, projectedCompletions, projectedBytes,
        )
    }

    private fun add(a: Long, b: Long): Long = if (Long.MAX_VALUE - a < b) Long.MAX_VALUE else a + b
    private fun add(a: Int, b: Int): Int = if (Int.MAX_VALUE - a < b) Int.MAX_VALUE else a + b
}
