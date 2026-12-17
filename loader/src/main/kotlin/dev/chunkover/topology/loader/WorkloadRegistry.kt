package dev.chunkover.topology.loader

/**
 * Declares the execution contract for a workload that may eventually be
 * scheduled by Topology. A descriptor is metadata only: registering it never
 * executes user code or grants permission to access Minecraft state.
 */
public class WorkloadDescriptor(
    public val id: String,
    requiredRevisionComponents: Set<ChunkRevisionComponent>,
    public val determinism: WorkloadDeterminism,
    public val executionMode: WorkloadExecutionMode = WorkloadExecutionMode.DETACHED_READ_ONLY,
    dependencies: Set<String> = emptySet(),
    /** Higher values are admitted first among dependency-ready workloads. */
    public val priority: Int = 0,
    /** Optional detached-compute cost hint used until measured samples exist. */
    public val estimatedComputeCostNanos: Long? = null,
    public val estimatedMemoryBytes: Long? = null,
    public val estimatedOwnerThreadCostNanos: Long? = null,
    /** Logical Minecraft side that owns this workload's inputs and publication. */
    public val executionDomain: WorkloadExecutionDomain = WorkloadExecutionDomain.SERVER_AUTHORITATIVE,
) {
    /** Defensive immutable copy: callers cannot change a registered contract through an alias. */
    public val requiredRevisionComponents: Set<ChunkRevisionComponent> =
        java.util.Collections.unmodifiableSet(LinkedHashSet(requiredRevisionComponents))
    /** Workload IDs that must complete before this workload may be scheduled. */
    public val dependencies: Set<String> =
        java.util.Collections.unmodifiableSet(LinkedHashSet(dependencies))

    init {
        require(id.matches(Regex("[a-z0-9][a-z0-9_.-]{1,127}"))) {
            "workload id must be a stable namespaced-style identifier"
        }
        require(this.requiredRevisionComponents.isNotEmpty()) {
            "a workload must declare at least one revision component"
        }
        require(estimatedComputeCostNanos == null || estimatedComputeCostNanos >= 0L) {
            "estimatedComputeCostNanos must not be negative"
        }
        require(estimatedMemoryBytes == null || estimatedMemoryBytes >= 0L)
        require(estimatedOwnerThreadCostNanos == null || estimatedOwnerThreadCostNanos >= 0L)
        require(this.dependencies.none { dependency ->
            !dependency.matches(Regex("[a-z0-9][a-z0-9_.-]{1,127}")) || dependency == id
        }) { "dependencies must be valid workload IDs and cannot include the workload itself" }
        require(executionMode == WorkloadExecutionMode.DETACHED_READ_ONLY) {
            "only detached read-only workloads are currently supported"
        }
    }

    override fun equals(other: Any?): Boolean =
        other is WorkloadDescriptor &&
            id == other.id &&
            requiredRevisionComponents == other.requiredRevisionComponents &&
            determinism == other.determinism &&
            executionMode == other.executionMode &&
            executionDomain == other.executionDomain &&
            dependencies == other.dependencies &&
            priority == other.priority &&
            estimatedComputeCostNanos == other.estimatedComputeCostNanos &&
            estimatedMemoryBytes == other.estimatedMemoryBytes &&
            estimatedOwnerThreadCostNanos == other.estimatedOwnerThreadCostNanos

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + requiredRevisionComponents.hashCode()
        result = 31 * result + determinism.hashCode()
        result = 31 * result + executionMode.hashCode()
        result = 31 * result + executionDomain.hashCode()
        result = 31 * result + dependencies.hashCode()
        result = 31 * result + priority.hashCode()
        result = 31 * result + estimatedComputeCostNanos.hashCode()
        result = 31 * result + estimatedMemoryBytes.hashCode()
        result = 31 * result + estimatedOwnerThreadCostNanos.hashCode()
        return result
    }

    override fun toString(): String =
        "WorkloadDescriptor(id=$id, requiredRevisionComponents=$requiredRevisionComponents, " +
            "determinism=$determinism, executionMode=$executionMode, executionDomain=$executionDomain, dependencies=$dependencies, priority=$priority, estimatedComputeCostNanos=$estimatedComputeCostNanos, estimatedMemoryBytes=$estimatedMemoryBytes, estimatedOwnerThreadCostNanos=$estimatedOwnerThreadCostNanos)"
}

/** Determinism guarantee requested by a workload. */
public enum class WorkloadDeterminism {
    /** Same input must produce byte-for-byte equivalent logical output. */
    BITWISE,
    /** Same input must produce equivalent output under the workload's documented equality. */
    SEMANTIC,
    /** Output may vary; this mode is not currently eligible for automatic scheduling. */
    NON_DETERMINISTIC,
}

/**
 * Logical Minecraft side that owns a workload.
 *
 * In an integrated single-player process, client-local and server-authoritative
 * work remain separate domains even though they share one JVM process. This
 * declaration does not transfer authority or make data safe to share.
 */
public enum class WorkloadExecutionDomain {
    /** Client presentation, input, and other strictly local state. */
    CLIENT_LOCAL,
    /** World/game state whose authority belongs to the logical server. */
    SERVER_AUTHORITATIVE,
}

/** Explicit boundary; mutation modes remain unavailable until commit coverage exists. */
public enum class WorkloadExecutionMode {
    DETACHED_READ_ONLY,
    /** Reserved marker; rejected until complete owner-thread commit contracts exist. */
    OWNER_THREAD_MUTATION_RESERVED,
}

/** Result of checking a descriptor against a trusted captured revision. */
public sealed interface WorkloadEligibility {
    public data object ELIGIBLE : WorkloadEligibility
    public data class INSUFFICIENT_REVISION(
        public val missingComponents: Set<ChunkRevisionComponent>,
    ) : WorkloadEligibility
    public data object UNSUPPORTED_DETERMINISM : WorkloadEligibility
}

/** A typed registration handle retaining the exact definition registered under its descriptor ID. */
public class WorkloadRegistration<C : Any, S : Any, R : Any> internal constructor(
    public val definition: WorkloadDefinition<C, S, R>,
    private val descriptorRegistration: AutoCloseable,
) : AutoCloseable {
    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)

    public val descriptor: WorkloadDescriptor
        get() = definition.descriptor

    override fun close() {
        if (closed.compareAndSet(false, true)) descriptorRegistration.close()
    }
}

/**
 * Thread-safe registry for workload contracts.
 *
 * The registry intentionally does not accept arbitrary task callbacks yet.
 * This first API milestone establishes stable identities and rejects unsafe
 * contracts before an execution/submission API is introduced.
 */
public class WorkloadRegistry : AutoCloseable {
    private val descriptors = linkedMapOf<String, WorkloadDescriptor>()
    private val definitions = linkedMapOf<String, WorkloadDefinition<*, *, *>>()
    private var closed = false

    /** Registers a descriptor without attaching executable provider/computer callbacks. */
    @Synchronized
    public fun register(descriptor: WorkloadDescriptor): AutoCloseable {
        check(!closed) { "workload registry is closed" }
        registerDescriptor(descriptor)
        return Registration(this, descriptor.id)
    }

    /**
     * Registers a typed definition while retaining its exact generic contract
     * in the returned handle. Registration remains metadata-only: the registry
     * never invokes the provider or computer.
     */
    @Synchronized
    public fun <C : Any, S : Any, R : Any> register(
        definition: WorkloadDefinition<C, S, R>,
    ): WorkloadRegistration<C, S, R> {
        check(!closed) { "workload registry is closed" }
        registerDescriptor(definition.descriptor)
        definitions[definition.descriptor.id] = definition
        return WorkloadRegistration(definition, Registration(this, definition.descriptor.id))
    }

    private fun registerDescriptor(descriptor: WorkloadDescriptor) {
        require(descriptor.determinism != WorkloadDeterminism.NON_DETERMINISTIC) {
            "non-deterministic workloads cannot be registered for parallel execution"
        }
        require(descriptor.id !in descriptors) { "workload is already registered: ${descriptor.id}" }
        descriptors[descriptor.id] = descriptor
    }

    @Synchronized
    public fun find(id: String): WorkloadDescriptor? = descriptors[id]

    @Synchronized
    public fun snapshot(): List<WorkloadDescriptor> = descriptors.values.toList()

    /**
     * Returns only descriptors owned by [domain].
     *
     * This is a discovery/filtering operation, not permission to execute a
     * workload. A future side-specific coordinator must still enforce owner
     * thread, revision coverage, and publication rules.
     */
    @Synchronized
    public fun snapshot(domain: WorkloadExecutionDomain): List<WorkloadDescriptor> =
        descriptors.values.filter { it.executionDomain == domain }

    /** Returns a registered definition with its generic types preserved as an opaque discovery value. */
    @Synchronized
    public fun findDefinition(id: String): WorkloadDefinition<*, *, *>? = definitions[id]

    /** Returns definitions in registration order for diagnostics and future planner integration. */
    @Synchronized
    public fun definitionsSnapshot(): List<WorkloadDefinition<*, *, *>> = definitions.values.toList()

    /** Returns definitions owned by one logical Minecraft side, without executing them. */
    @Synchronized
    public fun definitionsSnapshot(domain: WorkloadExecutionDomain): List<WorkloadDefinition<*, *, *>> =
        definitions.values.filter { it.descriptor.executionDomain == domain }

    /**
     * Returns a deterministic prerequisite-first order for all registered workloads.
     * Missing dependencies and cycles fail closed; no partial order is returned.
     * Lexicographic tie-breaking makes the result independent of registration order.
     */
    @Synchronized
    public fun executionOrder(): List<WorkloadDescriptor> {
        check(!closed) { "workload registry is closed" }
        val missing = descriptors.values.flatMap { descriptor ->
            descriptor.dependencies.filterNot(descriptors::containsKey).map { descriptor.id to it }
        }
        require(missing.isEmpty()) {
            "workload dependencies are not registered: " +
                missing.sortedWith(compareBy({ it.first }, { it.second }))
                    .joinToString { it.first + " -> " + it.second }
        }
        val remaining = descriptors.mapValues { (_, descriptor) -> descriptor.dependencies.size }.toMutableMap()
        val dependents = descriptors.keys.associateWith { mutableListOf<String>() }
        descriptors.values.forEach { descriptor ->
            descriptor.dependencies.forEach { dependency -> dependents.getValue(dependency).add(descriptor.id) }
        }
        val ready = java.util.PriorityQueue<String>()
        remaining.filterValues { it == 0 }.keys.forEach(ready::add)
        val ordered = ArrayList<WorkloadDescriptor>(descriptors.size)
        while (ready.isNotEmpty()) {
            val id = ready.remove()
            ordered += descriptors.getValue(id)
            dependents.getValue(id).sorted().forEach { dependent ->
                val count = remaining.getValue(dependent) - 1
                remaining[dependent] = count
                if (count == 0) ready.add(dependent)
            }
        }
        require(ordered.size == descriptors.size) {
            "workload dependency cycle detected among: " +
                remaining.filterValues { it > 0 }.keys.sorted().joinToString()
        }
        return ordered
    }

    /**
     * Returns deterministic parallelizable waves. Every descriptor in a wave
     * depends only on descriptors in earlier waves, so entries in one wave
     * may be considered concurrently by a future execution planner.
     *
     * This is a planning result only; it does not capture or execute workloads.
     * Missing dependencies and cycles fail closed.
     */
    @Synchronized
    public fun executionLayers(): List<List<WorkloadDescriptor>> {
        check(!closed) { "workload registry is closed" }
        val missing = descriptors.values.flatMap { descriptor ->
            descriptor.dependencies.filterNot(descriptors::containsKey).map { descriptor.id to it }
        }
        require(missing.isEmpty()) {
            "workload dependencies are not registered: " +
                missing.sortedWith(compareBy({ it.first }, { it.second }))
                    .joinToString { it.first + " -> " + it.second }
        }

        val remaining = descriptors.mapValues { (_, descriptor) -> descriptor.dependencies.size }.toMutableMap()
        val dependents = descriptors.keys.associateWith { mutableListOf<String>() }
        descriptors.values.forEach { descriptor ->
            descriptor.dependencies.forEach { dependency -> dependents.getValue(dependency).add(descriptor.id) }
        }

        var ready = java.util.PriorityQueue<String>()
        remaining.filterValues { it == 0 }.keys.forEach(ready::add)
        val layers = ArrayList<List<WorkloadDescriptor>>()
        var visited = 0
        while (ready.isNotEmpty()) {
            val current = ready.toList().sorted()
            layers += java.util.Collections.unmodifiableList(current.map(descriptors::getValue))
            visited += current.size
            val next = java.util.PriorityQueue<String>()
            current.forEach { id ->
                dependents.getValue(id).forEach { dependent ->
                    val count = remaining.getValue(dependent) - 1
                    remaining[dependent] = count
                    if (count == 0) next.add(dependent)
                }
            }
            ready = next
        }
        require(visited == descriptors.size) {
            "workload dependency cycle detected among: " +
                remaining.filterValues { it > 0 }.keys.sorted().joinToString()
        }
        return java.util.Collections.unmodifiableList(layers)
    }

    @Synchronized
    public fun evaluate(
        id: String,
        coverage: ChunkRevisionCoverage,
    ): WorkloadEligibility {
        check(!closed) { "workload registry is closed" }
        val descriptor = descriptors[id] ?: error("workload is not registered: $id")
        val missing = coverage.missingFor(descriptor.requiredRevisionComponents)
        return if (missing.isEmpty()) {
            WorkloadEligibility.ELIGIBLE
        } else {
            WorkloadEligibility.INSUFFICIENT_REVISION(missing)
        }
    }

    @Synchronized
    override fun close() {
        descriptors.clear()
        definitions.clear()
        closed = true
    }

    @Synchronized
    private fun unregister(id: String) {
        if (!closed) {
            descriptors.remove(id)
            definitions.remove(id)
        }
    }

    private class Registration(
        private val registry: WorkloadRegistry,
        private val id: String,
    ) : AutoCloseable {
        private var closed = false

        @Synchronized
        override fun close() {
            if (closed) return
            registry.unregister(id)
            closed = true
        }
    }
}
