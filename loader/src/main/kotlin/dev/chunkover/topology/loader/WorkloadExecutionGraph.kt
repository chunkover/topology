package dev.chunkover.topology.loader

/**
 * Dependency-aware state machine for one planned workload batch.
 *
 * This class does not capture snapshots, submit computations, or publish
 * results. The caller owns execution and reports each transition. A dependent
 * becomes READY only after every prerequisite succeeds. Any unsuccessful
 * prerequisite cancels descendants without affecting independent branches.
 */
public class WorkloadExecutionGraph(descriptors: Collection<WorkloadDescriptor>) {
    public enum class State {
        BLOCKED,
        READY,
        RUNNING,
        SUCCEEDED,
        FAILED,
        STALE,
        CANCELLED,
    }

    private val descriptorsById: Map<String, WorkloadDescriptor>
    private val dependents: Map<String, List<String>>
    private val states: MutableMap<String, State>

    init {
        val byId = LinkedHashMap<String, WorkloadDescriptor>()
        descriptors.forEach { descriptor ->
            require(byId.putIfAbsent(descriptor.id, descriptor) == null) {
                "duplicate workload ID: ${descriptor.id}"
            }
        }
        val missing = byId.values.flatMap { descriptor ->
            descriptor.dependencies.filterNot(byId::containsKey).map { descriptor.id to it }
        }
        require(missing.isEmpty()) {
            "workload dependencies are not registered: " +
                missing.sortedWith(compareBy({ it.first }, { it.second }))
                    .joinToString { it.first + " -> " + it.second }
        }

        val reverse = byId.keys.associateWith { mutableListOf<String>() }
        val indegree = byId.mapValues { (_, descriptor) -> descriptor.dependencies.size }.toMutableMap()
        byId.values.forEach { descriptor ->
            descriptor.dependencies.forEach { dependency -> reverse.getValue(dependency).add(descriptor.id) }
        }
        val ready = java.util.PriorityQueue<String>()
        indegree.filterValues { it == 0 }.keys.forEach(ready::add)
        var visited = 0
        while (ready.isNotEmpty()) {
            val id = ready.remove()
            visited++
            reverse.getValue(id).sorted().forEach { dependent ->
                val count = indegree.getValue(dependent) - 1
                indegree[dependent] = count
                if (count == 0) ready.add(dependent)
            }
        }
        require(visited == byId.size) {
            "workload dependency cycle detected among: " +
                indegree.filterValues { it > 0 }.keys.sorted().joinToString()
        }

        descriptorsById = java.util.Collections.unmodifiableMap(byId)
        dependents = java.util.Collections.unmodifiableMap(
            reverse.mapValues { (_, values) -> values.sorted() },
        )
        states = byId.mapValuesTo(LinkedHashMap()) { (_, descriptor) ->
            if (descriptor.dependencies.isEmpty()) State.READY else State.BLOCKED
        }
    }

    /** Current ready-to-submit IDs in deterministic lexicographic order. */
    @Synchronized
    public fun readyWorkloads(): List<String> =
        states.filterValues { it == State.READY }.keys.sorted()

    /** Returns an immutable snapshot of all node states. */
    @Synchronized
    public fun snapshot(): Map<String, State> =
        java.util.Collections.unmodifiableMap(LinkedHashMap(states))

    /** True when every node has reached a terminal state. An empty graph is complete. */
    @Synchronized
    public fun isComplete(): Boolean = states.values.all(::isTerminal)

    /**
     * Stops admission of pending work while allowing already-running work to
     * report its outcome. This is useful during orderly session shutdown.
     */
    @Synchronized
    public fun cancelPending(): List<String> {
        val cancelled = states.filterValues { it == State.BLOCKED || it == State.READY }
            .keys.sorted()
        cancelled.forEach { states[it] = State.CANCELLED }
        return cancelled
    }

    private fun isTerminal(state: State): Boolean =
        state in setOf(State.SUCCEEDED, State.FAILED, State.STALE, State.CANCELLED)

    @Synchronized
    public fun start(id: String) {
        transition(id, State.READY, State.RUNNING)
    }

    /** Marks successful completion and releases dependents whose other prerequisites succeeded. */
    @Synchronized
    public fun succeed(id: String) {
        transition(id, State.RUNNING, State.SUCCEEDED)
        refreshDependents(id)
    }

    @Synchronized
    public fun fail(id: String) {
        transition(id, State.RUNNING, State.FAILED)
        cancelBlockedDescendants(id)
    }

    /** A result that fails revision revalidation cannot satisfy dependencies. */
    @Synchronized
    public fun markStale(id: String) {
        transition(id, State.RUNNING, State.STALE)
        cancelBlockedDescendants(id)
    }

    /** Cancels a node and all descendants; independent branches remain runnable. */
    @Synchronized
    public fun cancel(id: String) {
        val current = stateOf(id)
        check(current in setOf(State.BLOCKED, State.READY, State.RUNNING)) {
            "workload cannot be cancelled from state $current: $id"
        }
        states[id] = State.CANCELLED
        cancelBlockedDescendants(id)
    }

    private fun transition(id: String, expected: State, update: State) {
        val current = stateOf(id)
        check(current == expected) {
            "invalid workload transition for $id: expected $expected, was $current"
        }
        states[id] = update
    }

    private fun stateOf(id: String): State =
        states[id] ?: throw IllegalArgumentException("unknown workload ID: $id")

    private fun refreshDependents(completedId: String) {
        dependents.getValue(completedId).forEach { dependent ->
            if (states.getValue(dependent) == State.BLOCKED) {
                val prerequisites = descriptorsById.getValue(dependent).dependencies
                if (prerequisites.all { states.getValue(it) == State.SUCCEEDED }) {
                    states[dependent] = State.READY
                }
            }
        }
    }

    private fun cancelBlockedDescendants(rootId: String) {
        val pending = java.util.ArrayDeque<String>()
        dependents.getValue(rootId).forEach(pending::addLast)
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (states.getValue(id) == State.BLOCKED || states.getValue(id) == State.READY) {
                states[id] = State.CANCELLED
                dependents.getValue(id).forEach(pending::addLast)
            }
        }
    }
}
