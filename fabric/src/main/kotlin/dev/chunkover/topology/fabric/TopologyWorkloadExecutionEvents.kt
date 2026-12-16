package dev.chunkover.topology.fabric

import dev.chunkover.topology.loader.WorkloadExecutionBinding
import dev.chunkover.topology.loader.WorkloadRegistry
import net.minecraft.server.MinecraftServer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Supplies one finite dependency graph of executable workloads for a server runtime.
 *
 * Factories run on the Minecraft server owner thread after metadata registration.
 * They may capture server-scoped context in typed [WorkloadExecutionBinding]s;
 * snapshot providers still run on the owner thread, while computers run detached.
 * Each binding is submitted at most once by this session. This is intended for
 * explicit finite batches, not recurring per-tick jobs or automatic game-wide
 * acceleration.
 */
public fun interface TopologyWorkloadExecutionFactory {
    public fun create(
        server: MinecraftServer,
        registry: WorkloadRegistry,
    ): Collection<WorkloadExecutionBinding>
}

/**
 * Fabric extension point for MODs that provide executable Topology workload batches.
 *
 * Register factories during MOD initialization. A factory is invoked once for
 * each server runtime. Its bindings are then dependency-scheduled under the
 * shared adaptive server-tick budget.
 */
public object TopologyWorkloadExecutionEvents {
    private val factories = CopyOnWriteArrayList<TopologyWorkloadExecutionFactory>()

    /**
     * Submits a new finite batch from a server-thread game event.
     *
     * Unlike registration factories, this method may be called repeatedly as
     * gameplay events occur. Every descriptor must exactly match registered
     * metadata and workload IDs must be unique within the batch. The batch is
     * admitted to the server's bounded queue and executed under the shared tick budget.
     */
    @JvmStatic
    public fun submit(
        server: MinecraftServer,
        bindings: Collection<WorkloadExecutionBinding>,
    ): dev.chunkover.topology.loader.WorkloadExecutionQueue.Submission =
        TopologyFabricEntrypoint.submitWorkloadBatch(server, bindings)

    /** Registers a factory for future server runtime initializations. */
    @JvmStatic
    public fun register(factory: TopologyWorkloadExecutionFactory): AutoCloseable {
        require(factories.addIfAbsent(factory)) { "workload execution factory is already registered" }
        return FactoryRegistration(factory)
    }

    internal fun createBindings(
        server: MinecraftServer,
        registry: WorkloadRegistry,
        onFailure: (Throwable) -> Unit,
    ): List<WorkloadExecutionBinding> {
        return collectBindings(
            registry = registry,
            factories = factories.toList(),
            create = { factory -> factory.create(server, registry) },
            onFailure = onFailure,
        )
    }

    /**
     * Validates a dynamic batch before it enters the runtime queue.
     * Every descriptor must be registered exactly as supplied, and a batch
     * may contain at most one binding for each workload ID.
     */
    internal fun validateBindings(
        registry: WorkloadRegistry,
        bindings: Collection<WorkloadExecutionBinding>,
    ): Boolean {
        val seen = HashSet<String>()
        return bindings.all { binding ->
            val id = binding.descriptor.id
            registry.find(id) == binding.descriptor && seen.add(id)
        }
    }

    internal fun collectBindings(
        registry: WorkloadRegistry,
        factories: Collection<TopologyWorkloadExecutionFactory>,
        create: (TopologyWorkloadExecutionFactory) -> Collection<WorkloadExecutionBinding>,
        onFailure: (Throwable) -> Unit,
    ): List<WorkloadExecutionBinding> {
        val bindings = LinkedHashMap<String, WorkloadExecutionBinding>()
        factories.forEach { factory ->
            try {
                // Treat each factory as one transaction: a bad binding must not
                // leave a partially accepted batch behind.
                val candidate = LinkedHashMap<String, WorkloadExecutionBinding>()
                create(factory).forEach { binding ->
                    val id = binding.descriptor.id
                    require(registry.find(id) == binding.descriptor) {
                        "executable workload must have matching registered metadata: $id"
                    }
                    require(id !in bindings && candidate.putIfAbsent(id, binding) == null) {
                        "duplicate executable workload binding: $id"
                    }
                }
                bindings.putAll(candidate)
            } catch (failure: Throwable) {
                runCatching { onFailure(failure) }
            }
        }
        return bindings.values.toList()
    }

    private class FactoryRegistration(
        private val factory: TopologyWorkloadExecutionFactory,
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (closed.compareAndSet(false, true)) factories.remove(factory)
        }
    }
}
