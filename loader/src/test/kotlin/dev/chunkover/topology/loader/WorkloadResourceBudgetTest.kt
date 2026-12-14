package dev.chunkover.topology.loader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WorkloadResourceBudgetTest {
    private fun descriptor(
        ownerNanos: Long? = 100L,
        memoryBytes: Long? = 128L,
    ) = WorkloadDescriptor(
        id = "topology.resource-test",
        requiredRevisionComponents = setOf(ChunkRevisionComponent.BLOCK_STATES),
        determinism = WorkloadDeterminism.BITWISE,
        estimatedOwnerThreadCostNanos = ownerNanos,
        estimatedMemoryBytes = memoryBytes,
    )

    private fun load(
        active: Int = 0,
        queued: Int = 0,
        pending: Int = 0,
    ) = WorkloadCoordinatorLoad(
        inFlight = active + queued + pending,
        capacity = 16,
        activeWorkers = active,
        queuedWorkers = queued,
        pendingCompletions = pending,
        availableAdmissionPermits = 16 - active - queued - pending,
    )

    @Test
    fun enforcesOwnerThreadBudgetBeforeCapture() {
        val policy = WorkloadResourceBudgetPolicy(WorkloadResourceBudget(maximumOwnerThreadCostNanosPerPump = 150L))
        val decision = policy.evaluate(descriptor(ownerNanos = 100L), null, load(), 0L, 60L)
        assertFalse(decision.allowed)
        assertEquals("DEFERRED_OWNER_THREAD_BUDGET", decision.reason)
        assertEquals(160L, decision.projectedOwnerThreadCostNanos)
    }

    @Test
    fun capsActiveAndQueuedWorkerTasks() {
        val policy = WorkloadResourceBudgetPolicy(WorkloadResourceBudget(maximumConcurrentWorkers = 2))
        val decision = policy.evaluate(descriptor(), null, load(active = 1, queued = 1), 0L, 0L)
        assertFalse(decision.allowed)
        assertEquals("DEFERRED_WORKER_CONCURRENCY_BUDGET", decision.reason)
    }

    @Test
    fun capsPendingCompletionBacklog() {
        val policy = WorkloadResourceBudgetPolicy(WorkloadResourceBudget(maximumPendingCompletions = 1))
        val decision = policy.evaluate(descriptor(), null, load(pending = 1), 0L, 0L)
        assertFalse(decision.allowed)
        assertEquals("DEFERRED_COMPLETION_BACKLOG_BUDGET", decision.reason)
    }

    @Test
    fun memoryCeilingRequiresAndEnforcesDeclaredEstimates() {
        val policy = WorkloadResourceBudgetPolicy(
            WorkloadResourceBudget(maximumEstimatedInFlightBytes = 200L),
        )
        val unknown = policy.evaluate(descriptor(memoryBytes = null), null, load(), 0L, 0L)
        assertFalse(unknown.allowed)
        assertEquals("DEFERRED_UNKNOWN_MEMORY_ESTIMATE", unknown.reason)

        val overBudget = policy.evaluate(descriptor(memoryBytes = 128L), null, load(), 100L, 0L)
        assertFalse(overBudget.allowed)
        assertEquals("DEFERRED_MEMORY_BUDGET", overBudget.reason)
        assertEquals(228L, overBudget.projectedEstimatedInFlightBytes)
    }


    @Test
    fun unknownOwnerCostDoesNotBypassConfiguredMemoryCeiling() {
        val policy = WorkloadResourceBudgetPolicy(
            WorkloadResourceBudget(maximumEstimatedInFlightBytes = 1_024L),
        )
        val decision = policy.evaluate(
            descriptor(ownerNanos = null, memoryBytes = null),
            null,
            load(),
            0L,
            0L,
        )
        assertFalse(decision.allowed)
        assertEquals("DEFERRED_UNKNOWN_MEMORY_ESTIMATE", decision.reason)
    }

    @Test
    fun measuredOwnerThreadEstimateOverridesDescriptorHint() {
        val policy = WorkloadResourceBudgetPolicy(WorkloadResourceBudget(maximumOwnerThreadCostNanosPerPump = 150L))
        val estimate = WorkloadCostEstimate(
            estimatedComputeCostNanos = 10L,
            sampleCount = 1,
            estimatedCaptureCostNanos = 80L,
            captureSampleCount = 1,
            estimatedCompletionHandlingCostNanos = 40L,
            completionHandlingSampleCount = 1,
        )
        val decision = policy.evaluate(descriptor(ownerNanos = 500L), estimate, load(), 0L, 0L)
        assertTrue(decision.allowed)
        assertEquals(120L, decision.projectedOwnerThreadCostNanos)
    }

    @Test
    fun unknownOwnerCostDoesNotBreakExistingUnhintedWorkloads() {
        val decision = WorkloadResourceBudgetPolicy().evaluate(
            descriptor(ownerNanos = null), null, load(), 0L, 0L,
        )
        assertTrue(decision.allowed)
        assertEquals("ALLOWED_UNKNOWN_OWNER_THREAD_COST", decision.reason)
    }
}
