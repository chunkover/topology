package dev.chunkover.topology.paper

import dev.chunkover.topology.loader.CompositeChunkRevision
import dev.chunkover.topology.loader.WorkloadDefinition
import dev.chunkover.topology.loader.WorkloadExecutionCoordinator
import dev.chunkover.topology.loader.WorkloadExecutionDomain
import dev.chunkover.topology.loader.WorkloadRegistry
import dev.chunkover.topology.loader.WorkloadSubmission
import dev.chunkover.topology.loader.WorkloadValidationResult
import org.bukkit.World
import org.bukkit.plugin.java.JavaPlugin
import org.bukkit.scheduler.BukkitTask
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Opt-in server-authoritative detached workload API for Paper plugins.
 *
 * Snapshot providers run synchronously on the Paper server thread. Computers
 * run on a bounded Topology worker pool and must operate only on detached
 * immutable data. Validation and publication return to the server thread.
 * A computer may use [nativeKernels] with primitive snapshots to invoke a
 * native kernel; it must never pass Bukkit objects to native code.
 *
 * Registering a workload does not execute it automatically. The owning
 * plugin must explicitly submit it when its input is ready.
 */
public class TopologyPaperWorkloads internal constructor(
    plugin: JavaPlugin,
    nativeRuntime: dev.chunkover.topology.loader.NativeFfmRuntimeControl,
    workerCount: Int,
    queueCapacity: Int = 64,
    private val maximumCompletionsPerTick: Int = 16,
    private val completionBudgetNanos: Long = 1_000_000L,
) : AutoCloseable {
    /** Restricted native kernel access; runtime lifecycle remains owned by Topology. */
    public val nativeKernels: TopologyPaperNativeKernels = TopologyPaperNativeKernels(nativeRuntime)

    private val ownerThread = Thread.currentThread()
    private val registry = WorkloadRegistry()
    private val coordinator = WorkloadExecutionCoordinator(ownerThread, workerCount, queueCapacity)
    private val closed = AtomicBoolean(false)
    private val drainTask: BukkitTask

    init {
        require(maximumCompletionsPerTick > 0)
        require(completionBudgetNanos > 0L)
        drainTask = plugin.server.scheduler.runTaskTimer(
            plugin,
            Runnable { drainCompletions() },
            1L,
            1L,
        )
    }

    /** Registers a server-authoritative detached workload definition. */
    public fun <C : Any, S : Any, R : Any> register(
        definition: WorkloadDefinition<C, S, R>,
    ): AutoCloseable {
        checkOwnerThread()
        checkOpen()
        require(definition.descriptor.executionDomain == WorkloadExecutionDomain.SERVER_AUTHORITATIVE) {
            "Paper workloads must use the SERVER_AUTHORITATIVE execution domain"
        }
        return registry.register(definition)
    }

    /**
     * Captures on the Paper server thread, computes on a bounded worker, then
     * revalidates and publishes on the Paper server thread.
     *
     * [validate] must re-read every input component represented by the capture
     * revision. It may return DEFERRED to spread validation over later ticks.
     */
    public fun <C : Any, S : Any, R : Any> submit(
        definition: WorkloadDefinition<C, S, R>,
        context: C,
        validate: (CompositeChunkRevision, S) -> WorkloadValidationResult,
        publish: (R) -> Unit,
        onFailure: (Throwable) -> Unit = {},
    ): WorkloadSubmission<R> {
        checkOwnerThread()
        checkOpen()
        require(registry.findDefinition(definition.descriptor.id) === definition) {
            "the exact workload definition instance must be registered before submission"
        }
        return coordinator.submitWithDeferredValidation(
            definition = definition,
            context = context,
            validate = { capture -> validate(capture.revision, capture.value) },
            publish = publish,
            onFailure = onFailure,
        )
    }

    /**
     * Returns the stable native dimension identifier used by Topology's Paper
     * lifecycle adapter for [world]. Safe to call on the Paper server thread.
     */
    public fun nativeDimensionId(world: World): String {
        checkOwnerThread()
        checkOpen()
        return world.uid.toString()
    }

    /** Drains a bounded number of completions on the Paper server thread. */
    public fun drainCompletions(): Int {
        checkOwnerThread()
        if (closed.get()) return 0
        return coordinator.drainCompletions(maximumCompletionsPerTick, completionBudgetNanos)
    }

    override fun close() {
        checkOwnerThread()
        if (!closed.compareAndSet(false, true)) return
        drainTask.cancel()
        var failure: Throwable? = null
        runCatching { coordinator.close() }.onFailure { failure = it }
        runCatching { registry.close() }.onFailure {
            if (failure == null) failure = it else failure.addSuppressed(it)
        }
        failure?.let { throw IllegalStateException("failed to close Paper workload runtime", it) }
    }

    public companion object {
        /** Stable native lifecycle world ID used by this Paper adapter. */
        public const val NATIVE_WORLD_ID: String = "paper-server"
    }

    private fun checkOwnerThread() {
        check(Thread.currentThread() === ownerThread) {
            "Paper workload API must be called on the Paper server thread"
        }
    }

    private fun checkOpen() = check(!closed.get()) { "Paper workload runtime is closed" }
}
