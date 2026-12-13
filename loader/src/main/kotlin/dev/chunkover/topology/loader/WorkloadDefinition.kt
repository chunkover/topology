package dev.chunkover.topology.loader

/**
 * An owned, detached input snapshot paired with the trusted revision token
 * that describes the state from which it was captured.
 *
 * [value] must be immutable after construction and must not contain live
 * Minecraft objects, mutable aliases into the world, or callbacks into the
 * game. The generic type provides compile-time plumbing, not deep immutability.
 */
public class WorkloadCapture<S : Any>(
    public val value: S,
    public val revision: CompositeChunkRevision,
)

/**
 * Captures a workload's input on the Minecraft owner thread.
 *
 * Implementations must only read state represented by the returned revision.
 * The caller is responsible for invoking this provider on the owning thread;
 * a future coordinator will enforce that boundary before this API is executable.
 */
public fun interface WorkloadSnapshotProvider<C : Any, S : Any> {
    public fun capture(context: C): WorkloadCapture<S>
}

/**
 * Pure detached computation over an owned snapshot.
 *
 * Implementations must not access Minecraft/JVM game objects, mutate the
 * snapshot, perform world I/O, or depend on thread-local game state. This
 * interface is declarative for now and is not submitted to the native scheduler.
 */
public fun interface WorkloadComputer<S : Any, R : Any> {
    public fun compute(snapshot: S): R
}

/**
 * A type-safe workload definition connecting owner-thread capture to detached
 * computation. Snapshot and result types are preserved end-to-end by Kotlin's
 * type system; no unchecked casts or erased result channel are needed.
 *
 * Construction does not register, capture, execute, or schedule the workload.
 */
public class WorkloadDefinition<C : Any, S : Any, R : Any>(
    public val descriptor: WorkloadDescriptor,
    public val snapshotProvider: WorkloadSnapshotProvider<C, S>,
    public val computer: WorkloadComputer<S, R>,
) {
    init {
        require(descriptor.executionMode == WorkloadExecutionMode.DETACHED_READ_ONLY) {
            "only detached read-only workload definitions are currently supported"
        }
    }

    /** Checks a captured input against the workload's declared revision requirements. */
    public fun evaluate(capture: WorkloadCapture<S>): WorkloadEligibility {
        val missing = capture.revision.coverage.missingFor(
            descriptor.requiredRevisionComponents,
        )
        return if (missing.isEmpty()) {
            WorkloadEligibility.ELIGIBLE
        } else {
            WorkloadEligibility.INSUFFICIENT_REVISION(missing)
        }
    }
}
