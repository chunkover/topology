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
        val bindings = LinkedHashMap<String, WorkloadExecutionBinding>()
        factories.forEach { factory ->
            try {
                factory.create(server, registry).forEach { binding ->
                    val previous = bindings.putIfAbsent(binding.descriptor.id, binding)
                    require(previous == null) {
                        "duplicate executable workload binding: ${binding.descriptor.id}"
                    }
                }
            } catch (failure: Throwable) {
                onFailure(failure)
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
