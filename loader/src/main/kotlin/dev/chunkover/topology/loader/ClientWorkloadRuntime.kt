package dev.chunkover.topology.loader

/**
 * A bounded execution runtime owned by one logical Minecraft side.
 * Snapshot capture, validation, and publication stay on the owner thread;
 * detached computers run on a private bounded worker pool.
 */
public class ClientWorkloadRuntime(
    private val ownerThread: Thread,
    private val registry: WorkloadRegistry,
    workerCount: Int = 2,
    queueCapacity: Int = 16,
    maximumPendingBatches: Int = 16,
) : AutoCloseable {
    private val coordinator = WorkloadExecutionCoordinator(ownerThread, workerCount, queueCapacity)
    private val queue = WorkloadExecutionQueue(coordinator, maximumPendingBatches)
    private var closed = false

    public fun submit(bindings: Collection<WorkloadExecutionBinding>): WorkloadExecutionQueue.Submission {
        checkOwner()
        check(!closed) { "client workload runtime is closed" }
        if (bindings.isEmpty()) return WorkloadExecutionQueue.Submission.EMPTY
        val ids = HashSet<String>()
        val valid = bindings.all { binding ->
            binding.descriptor.executionDomain == WorkloadExecutionDomain.CLIENT_LOCAL &&
                registry.find(binding.descriptor.id) == binding.descriptor &&
                ids.add(binding.descriptor.id)
        }
        if (!valid) return WorkloadExecutionQueue.Submission.INVALID
        return queue.submit(bindings)
    }

    public fun pump(budget: WorkloadTickBudget = WorkloadTickBudget.CONSERVATIVE): Int {
        checkOwner()
        check(!closed) { "client workload runtime is closed" }
        return queue.pump(budget)
    }

    public fun pendingBatches(): Int = queue.pendingBatches()

    override fun close() {
        checkOwner()
        if (closed) return
        closed = true
        queue.close()
        coordinator.close()
    }

    private fun checkOwner() {
        check(Thread.currentThread() === ownerThread) {
            "client workload runtime operations must run on the client owner thread"
        }
    }
}
