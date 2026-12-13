package dev.chunkover.topology.loader

/**
 * Declares the execution contract for a workload that may eventually be
 * scheduled by Topology. A descriptor is metadata only: registering it never
 * executes user code or grants permission to access Minecraft state.
 */
public data class WorkloadDescriptor(
    val id: String,
    val requiredRevisionComponents: Set<ChunkRevisionComponent>,
    val determinism: WorkloadDeterminism,
    val executionMode: WorkloadExecutionMode = WorkloadExecutionMode.DETACHED_READ_ONLY,
) {
    init {
        require(id.matches(Regex("[a-z0-9][a-z0-9_.-]{1,127}"))) {
            "workload id must be a stable namespaced-style identifier"
        }
        require(requiredRevisionComponents.isNotEmpty()) {
            "a workload must declare at least one revision component"
        }
        require(executionMode == WorkloadExecutionMode.DETACHED_READ_ONLY) {
            "only detached read-only workloads are currently supported"
        }
    }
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

/**
 * Thread-safe registry for workload contracts.
 *
 * The registry intentionally does not accept arbitrary task callbacks yet.
 * This first API milestone establishes stable identities and rejects unsafe
 * contracts before an execution/submission API is introduced.
 */
public class WorkloadRegistry : AutoCloseable {
    private val descriptors = linkedMapOf<String, WorkloadDescriptor>()
    private var closed = false

    @Synchronized
    public fun register(descriptor: WorkloadDescriptor): AutoCloseable {
        check(!closed) { "workload registry is closed" }
        require(descriptor.determinism != WorkloadDeterminism.NON_DETERMINISTIC) {
            "non-deterministic workloads cannot be registered for parallel execution"
        }
        require(descriptor.requiredRevisionComponents.all {
            it == ChunkRevisionComponent.BLOCK_STATES
        }) {
            "requested revision components are not currently supported by the Fabric capture adapter"
        }
        require(descriptor.id !in descriptors) { "workload is already registered: ${descriptor.id}" }
        descriptors[descriptor.id] = descriptor
        return Registration(this, descriptor.id)
    }

    @Synchronized
    public fun find(id: String): WorkloadDescriptor? = descriptors[id]

    @Synchronized
    public fun snapshot(): List<WorkloadDescriptor> = descriptors.values.toList()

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
        closed = true
    }

    @Synchronized
    private fun unregister(id: String) {
        if (!closed) descriptors.remove(id)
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
