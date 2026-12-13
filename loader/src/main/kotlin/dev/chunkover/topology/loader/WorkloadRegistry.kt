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
) {
    /** Defensive immutable copy: callers cannot change a registered contract through an alias. */
    public val requiredRevisionComponents: Set<ChunkRevisionComponent> =
        java.util.Collections.unmodifiableSet(LinkedHashSet(requiredRevisionComponents))

    init {
        require(id.matches(Regex("[a-z0-9][a-z0-9_.-]{1,127}"))) {
            "workload id must be a stable namespaced-style identifier"
        }
        require(this.requiredRevisionComponents.isNotEmpty()) {
            "a workload must declare at least one revision component"
        }
        require(executionMode == WorkloadExecutionMode.DETACHED_READ_ONLY) {
            "only detached read-only workloads are currently supported"
        }
    }

    override fun equals(other: Any?): Boolean =
        other is WorkloadDescriptor &&
            id == other.id &&
            requiredRevisionComponents == other.requiredRevisionComponents &&
            determinism == other.determinism &&
            executionMode == other.executionMode

    override fun hashCode(): Int =
        (((id.hashCode() * 31 + requiredRevisionComponents.hashCode()) * 31 +
            determinism.hashCode()) * 31 + executionMode.hashCode())

    override fun toString(): String =
        "WorkloadDescriptor(id=$id, requiredRevisionComponents=$requiredRevisionComponents, " +
            "determinism=$determinism, executionMode=$executionMode)"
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

    /** Returns a registered definition with its generic types preserved as an opaque discovery value. */
    @Synchronized
    public fun findDefinition(id: String): WorkloadDefinition<*, *, *>? = definitions[id]

    /** Returns definitions in registration order for diagnostics and future planner integration. */
    @Synchronized
    public fun definitionsSnapshot(): List<WorkloadDefinition<*, *, *>> = definitions.values.toList()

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
