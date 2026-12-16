package dev.chunkover.topology.loader

/**
 * Bounded FIFO queue of independent workload batches.
 *
 * A single shared coordinator services every batch. Only the head batch is
 * pumped per server tick, ensuring that the configured tick budget is not
 * accidentally multiplied by the number of queued batches.
 */
public class WorkloadExecutionQueue(
    private val coordinator: WorkloadExecutionCoordinator,
    private val maximumPendingBatches: Int = 32,
) : AutoCloseable {
    public enum class Submission {
        ACCEPTED,
        EMPTY,
        SATURATED,
        CLOSED,
        INVALID,
    }

    private val pending = java.util.ArrayDeque<WorkloadExecutionSession>()
    private var closed = false

    init {
        require(maximumPendingBatches > 0) { "maximumPendingBatches must be positive" }
    }

    @Synchronized
    public fun submit(bindings: Collection<WorkloadExecutionBinding>): Submission {
        if (closed) return Submission.CLOSED
        if (bindings.isEmpty()) return Submission.EMPTY
        if (pending.size >= maximumPendingBatches) return Submission.SATURATED
        val session = try {
            WorkloadExecutionSession(coordinator, bindings)
        } catch (_: IllegalArgumentException) {
            // Invalid duplicate IDs, missing prerequisites, or dependency cycles
            // are rejected before the batch becomes visible to the scheduler.
            return Submission.INVALID
        }
        pending.addLast(session)
        return Submission.ACCEPTED
    }

    /**
     * Advances at most one batch using the caller's complete tick budget.
     * Pumping and publication must happen on the coordinator owner thread.
     */
    @Synchronized
    public fun pump(
        budget: WorkloadTickBudget,
        pressure: AdaptiveWorkloadTickBudgetController.Pressure =
            AdaptiveWorkloadTickBudgetController.Pressure.UNKNOWN,
    ): Int {
        check(!closed) { "workload execution queue is closed" }
        val session = pending.peekFirst() ?: return 0
        val used = session.pump(budget, pressure)
        if (session.isComplete()) {
            pending.removeFirst()
            session.close()
        }
        return used
    }

    @Synchronized
    public fun pendingBatches(): Int = pending.size

    @Synchronized
    public fun isEmpty(): Boolean = pending.isEmpty()

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        while (pending.isNotEmpty()) pending.removeFirst().close()
    }
}
