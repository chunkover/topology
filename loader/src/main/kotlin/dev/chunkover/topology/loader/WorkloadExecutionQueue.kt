package dev.chunkover.topology.loader

/**
 * Bounded owner-thread queue for independently triggered workload batches.
 *
 * A batch is a finite dependency graph. The queue keeps one shared coordinator
 * and advances batches under one tick budget, so repeated triggers cannot
 * create an unbounded number of execution sessions or multiply per-tick work.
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
    }

    private val pending = java.util.ArrayDeque<WorkloadExecutionSession>()
    private var closed = false

    init {
        require(maximumPendingBatches > 0) { "maximumPendingBatches must be positive" }
    }

    /** Adds one finite batch without executing capture providers on the caller. */
    @Synchronized
    public fun submit(bindings: Collection<WorkloadExecutionBinding>): Submission {
        if (closed) return Submission.CLOSED
        if (bindings.isEmpty()) return Submission.EMPTY
        if (pending.size >= maximumPendingBatches) return Submission.SATURATED
        val session = WorkloadExecutionSession(coordinator, bindings)
        pending.addLast(session)
        return Submission.ACCEPTED
    }

    /**
     * Advances queued batches in FIFO order using a single aggregate budget.
     * All session pumping and publication must occur on the coordinator owner thread.
     */
    @Synchronized
    public fun pump(
        budget: WorkloadTickBudget,
        pressure: AdaptiveWorkloadTickBudgetController.Pressure =
            AdaptiveWorkloadTickBudgetController.Pressure.UNKNOWN,
    ): Int {
        check(!closed) { "workload execution queue is closed" }
        var remainingNanos = budget.maxDurationNanos
        var remainingCompletions = budget.maximumCompletions
        var remainingSubmissions = budget.maximumSubmissions
        var operations = 0

        while (pending.isNotEmpty() &&
            remainingNanos > 0L &&
            remainingCompletions > 0 &&
            remainingSubmissions > 0
        ) {
            val session = pending.peekFirst()
            val startedAt = System.nanoTime()
            val used = session.pump(
                WorkloadTickBudget(remainingNanos, remainingCompletions, remainingSubmissions),
                pressure,
            )
            operations += used
            remainingCompletions = (remainingCompletions - used).coerceAtLeast(0)
            remainingSubmissions = (remainingSubmissions - used).coerceAtLeast(0)
            remainingNanos = (remainingNanos - (System.nanoTime() - startedAt).coerceAtLeast(0L))
                .coerceAtLeast(0L)
            if (session.isComplete()) {
                pending.removeFirst()
                session.close()
            } else if (used == 0) {
                break
            }
        }
        return operations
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
