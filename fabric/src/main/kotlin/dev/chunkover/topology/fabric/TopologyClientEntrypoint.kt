package dev.chunkover.topology.fabric

import dev.chunkover.topology.loader.WorkloadDefinition
import dev.chunkover.topology.loader.WorkloadDescriptor
import dev.chunkover.topology.loader.WorkloadExecutionDomain
import dev.chunkover.topology.loader.WorkloadRegistration
import dev.chunkover.topology.loader.WorkloadRegistry
import net.fabricmc.api.ClientModInitializer
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents
import net.minecraft.client.Minecraft
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Client-only view of the workload registry.
 *
 * The wrapper prevents a client MOD from registering server-authoritative
 * work through the client initialization path. It intentionally exposes
 * declarations only; client execution is not enabled by this adapter yet.
 */
public class TopologyClientWorkloadRegistry internal constructor(
    private val delegate: WorkloadRegistry,
) {
    public fun <C : Any, S : Any, R : Any> register(
        definition: WorkloadDefinition<C, S, R>,
    ): WorkloadRegistration<C, S, R> {
        require(definition.descriptor.executionDomain == WorkloadExecutionDomain.CLIENT_LOCAL) {
            "client workload registration requires CLIENT_LOCAL execution domain"
        }
        return delegate.register(definition)
    }

    public fun snapshot(): List<WorkloadDescriptor> =
        delegate.snapshot(WorkloadExecutionDomain.CLIENT_LOCAL)

    public fun definitionsSnapshot(): List<WorkloadDefinition<*, *, *>> =
        delegate.definitionsSnapshot(WorkloadExecutionDomain.CLIENT_LOCAL)
}

/** Called on the Minecraft client thread for each client runtime lifetime. */
public fun interface TopologyClientWorkloadRegistrationCallback {
    public fun register(registry: TopologyClientWorkloadRegistry)
}

/**
 * Client-side MOD extension point. Register callbacks during MOD initialization.
 * Each callback is invoked once when the client runtime starts. Registrations
 * are discarded when the client stops.
 */
public object TopologyClientWorkloadEvents {
    private val callbacks = CopyOnWriteArrayList<TopologyClientWorkloadRegistrationCallback>()

    @JvmStatic
    public fun register(callback: TopologyClientWorkloadRegistrationCallback): AutoCloseable {
        require(callbacks.addIfAbsent(callback)) {
            "client workload registration callback is already registered"
        }
        return CallbackRegistration(callback)
    }

    internal fun registerInto(
        registry: TopologyClientWorkloadRegistry,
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
        private val callback: TopologyClientWorkloadRegistrationCallback,
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (closed.compareAndSet(false, true)) callbacks.remove(callback)
        }
    }
}

/**
 * Fabric client lifecycle adapter.
 *
 * This milestone establishes client-side initialization and side-isolated
 * workload declarations. It deliberately does not load the native runtime or
 * execute client workloads until client snapshot capture, scheduling, and
 * owner-thread publication have their own validated implementation.
 */
public class TopologyClientEntrypoint : ClientModInitializer {
    override fun onInitializeClient() {
        ClientLifecycleEvents.CLIENT_STARTED.register(::onClientStarted)
        ClientLifecycleEvents.CLIENT_STOPPING.register(::onClientStopping)
        LOGGER.info("Topology Fabric client lifecycle adapter initialized")
    }

    private fun onClientStarted(client: Minecraft) {
        synchronized(lock) {
            check(state == null) { "Topology client runtime is already initialized" }
            val registry = WorkloadRegistry()
            val clientRegistry = TopologyClientWorkloadRegistry(registry)
            TopologyClientWorkloadEvents.registerInto(clientRegistry) { failure ->
                LOGGER.log(Level.WARNING, "A MOD client workload registration callback failed", failure)
            }
            state = ClientState(Thread.currentThread(), registry)
            LOGGER.info("Topology client workload registry initialized with ${clientRegistry.snapshot().size} client-local declarations")
        }
    }

    private fun onClientStopping(client: Minecraft) {
        val closing = synchronized(lock) {
            val current = state ?: return
            state = null
            current
        }
        runCatching { closing.close() }
            .onFailure { LOGGER.log(Level.WARNING, "Failed to shut down Topology client workload registry", it) }
    }

    private class ClientState(
        private val ownerThread: Thread,
        private val registry: WorkloadRegistry,
    ) : AutoCloseable {
        override fun close() {
            check(Thread.currentThread() === ownerThread) {
                "Topology client runtime must be closed on its owner thread"
            }
            registry.close()
        }
    }

    private companion object {
        val LOGGER: Logger = Logger.getLogger("Topology/Client")
        val lock = Any()
        var state: ClientState? = null
    }
}
