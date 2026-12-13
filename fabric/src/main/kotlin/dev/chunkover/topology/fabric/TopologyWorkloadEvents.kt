package dev.chunkover.topology.fabric

import dev.chunkover.topology.loader.WorkloadRegistry
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Called on the Minecraft server thread once for each Topology server runtime.
 *
 * Register workload definitions here. Registration is metadata-only; this
 * event does not execute snapshot providers or workload computers.
 */
public fun interface TopologyWorkloadRegistrationCallback {
    public fun register(registry: WorkloadRegistry)
}

/**
 * Fabric-facing extension point for MODs that declare Topology workloads.
 *
 * Install callbacks during MOD initialization. Each callback is invoked for
 * every server runtime created by Topology, and should register only stable
 * workload definitions. Returned callback handles remove the callback from
 * future server initializations; they do not mutate already-created registries.
 */
public object TopologyWorkloadEvents {
    private val callbacks = CopyOnWriteArrayList<TopologyWorkloadRegistrationCallback>()

    /** Registers a callback for future server runtime initializations. */
    @JvmStatic
    public fun register(callback: TopologyWorkloadRegistrationCallback): AutoCloseable {
        require(callbacks.addIfAbsent(callback)) { "workload registration callback is already registered" }
        return CallbackRegistration(callback)
    }

    internal fun registerInto(
        registry: WorkloadRegistry,
        onFailure: (Throwable) -> Unit,
    ) {
        callbacks.forEach { callback ->
            try {
                callback.register(registry)
            } catch (failure: Throwable) {
                onFailure(failure)
            }
        }
    }

    private class CallbackRegistration(
        private val callback: TopologyWorkloadRegistrationCallback,
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (closed.compareAndSet(false, true)) callbacks.remove(callback)
        }
    }
}
