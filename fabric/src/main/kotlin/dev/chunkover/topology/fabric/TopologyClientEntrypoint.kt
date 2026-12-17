package dev.chunkover.topology.fabric

import dev.chunkover.topology.loader.ClientRuntimeLevelTracker
import dev.chunkover.topology.loader.ClientWorkloadRuntime
import dev.chunkover.topology.loader.NativeRuntimeBridge
import dev.chunkover.topology.loader.RuntimeLifecycle
import dev.chunkover.topology.loader.SharedNativeRuntimePool
import dev.chunkover.topology.loader.WorkloadDefinition
import dev.chunkover.topology.loader.WorkloadDescriptor
import dev.chunkover.topology.loader.WorkloadExecutionBinding
import dev.chunkover.topology.loader.WorkloadExecutionDomain
import dev.chunkover.topology.loader.WorkloadExecutionQueue
import dev.chunkover.topology.loader.WorkloadRegistration
import dev.chunkover.topology.loader.WorkloadRegistry
import dev.chunkover.topology.loader.WorkloadTickBudget
import net.fabricmc.api.ClientModInitializer
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLevelEvents
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.world.level.chunk.LevelChunk
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger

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

public fun interface TopologyClientWorkloadRegistrationCallback {
    public fun register(registry: TopologyClientWorkloadRegistry)
}

public object TopologyClientWorkloadEvents {
    private val callbacks = CopyOnWriteArrayList<TopologyClientWorkloadRegistrationCallback>()

    @JvmStatic
    public fun register(callback: TopologyClientWorkloadRegistrationCallback): AutoCloseable {
        require(callbacks.addIfAbsent(callback)) { "client workload registration callback is already registered" }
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

/** Client-side executable workload submission API. */
public object TopologyClientWorkloadExecutionEvents {
    @JvmStatic
    public fun submit(bindings: Collection<WorkloadExecutionBinding>): WorkloadExecutionQueue.Submission =
        TopologyClientEntrypoint.submitWorkloadBatch(bindings)
}

public class TopologyClientEntrypoint : ClientModInitializer {
    override fun onInitializeClient() {
        ClientLifecycleEvents.CLIENT_STARTED.register(::onClientStarted)
        ClientLifecycleEvents.CLIENT_STOPPING.register(::onClientStopping)
        ClientLevelEvents.AFTER_CLIENT_LEVEL_CHANGE.register(::onClientLevelChanged)
        ClientChunkEvents.CHUNK_LOAD.register(::onClientChunkLoaded)
        ClientChunkEvents.CHUNK_UNLOAD.register(::onClientChunkUnloaded)
        ClientTickEvents.END_CLIENT_TICK.register(::onClientTick)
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
            val workerCount = configuredWorkerCount()
            var nativeLease: SharedNativeRuntimePool.Lease? = null
            var nativeLifecycle: RuntimeLifecycle? = null
            var nativeLevelTracker: ClientRuntimeLevelTracker? = null
            try {
                val lease = TopologyNativeRuntimePool.acquire()
                nativeLease = lease
                val bridge = NativeRuntimeBridge(
                    lease.api,
                    workerCount,
                    TopologyFabricEntrypoint.EXPECTED_ABI_VERSION,
                    closeApiOnClose = false,
                )
                val lifecycle = RuntimeLifecycle(bridge)
                nativeLifecycle = lifecycle
                nativeLevelTracker = ClientRuntimeLevelTracker(
                    lifecycle = lifecycle,
                    ownerThread = Thread.currentThread(),
                    worldIdPrefix = CLIENT_WORLD_ID,
                )
            } catch (failure: Throwable) {
                runCatching { nativeLevelTracker?.close() }.onFailure(failure::addSuppressed)
                runCatching { nativeLifecycle?.close() }.onFailure(failure::addSuppressed)
                runCatching { nativeLease?.close() }.onFailure(failure::addSuppressed)
                nativeLease = null
                LOGGER.log(Level.WARNING, "Topology native client runtime is unavailable; keeping the JVM client executor active", failure)
            }
            val runtime = ClientWorkloadRuntime(
                ownerThread = Thread.currentThread(),
                registry = registry,
                workerCount = workerCount,
                queueCapacity = 16,
                maximumPendingBatches = 16,
            )
            val current = ClientState(
                Thread.currentThread(), registry, runtime, nativeLifecycle, nativeLevelTracker, nativeLease,
            )
            state = current
            current.levelChanged(client.level)
            LOGGER.info(
                "Topology client workload runtime initialized with " +
                    "${clientRegistry.snapshot().size} client-local declarations",
            )
        }
    }

    private fun onClientLevelChanged(client: Minecraft, level: ClientLevel?) {
        val current = synchronized(lock) { state } ?: return
        runCatching { current.levelChanged(level) }
            .onFailure { LOGGER.log(Level.WARNING, "Failed to synchronize Topology client level lifecycle", it) }
    }

    private fun onClientChunkLoaded(level: ClientLevel, chunk: LevelChunk) {
        val client = Minecraft.getInstance()
        if (client.level !== level) return
        val current = synchronized(lock) { state } ?: return
        runCatching { current.chunkLoaded(level, chunk) }
            .onFailure { LOGGER.log(Level.WARNING, "Failed to register Topology client chunk load", it) }
    }

    private fun onClientChunkUnloaded(level: ClientLevel, chunk: LevelChunk) {
        val client = Minecraft.getInstance()
        if (client.level !== level) return
        val current = synchronized(lock) { state } ?: return
        runCatching { current.chunkUnloaded(level, chunk) }
            .onFailure { LOGGER.log(Level.WARNING, "Failed to register Topology client chunk unload", it) }
    }

    private fun onClientTick(client: Minecraft) {
        val current = synchronized(lock) { state } ?: return
        runCatching { current.runtime.pump(WorkloadTickBudget.CONSERVATIVE) }
            .onFailure { LOGGER.log(Level.WARNING, "Failed to pump Topology client workloads", it) }
    }

    private fun onClientStopping(client: Minecraft) {
        val closing = synchronized(lock) {
            val current = state ?: return
            state = null
            current
        }
        runCatching { closing.close() }
            .onFailure { LOGGER.log(Level.WARNING, "Failed to shut down Topology client workload runtime", it) }
    }

    private class ClientState(
        private val ownerThread: Thread,
        private val registry: WorkloadRegistry,
        val runtime: ClientWorkloadRuntime,
        private val nativeLifecycle: RuntimeLifecycle?,
        private val nativeLevelTracker: ClientRuntimeLevelTracker?,
        private val nativeLease: SharedNativeRuntimePool.Lease?,
    ) : AutoCloseable {
        fun levelChanged(level: ClientLevel?) {
            check(Thread.currentThread() === ownerThread)
            nativeDimensionId = level?.dimension()?.identifier()?.toString()
            nativeLevelTracker?.levelChanged(nativeDimensionId)
        }

        fun chunkLoaded(level: ClientLevel, chunk: LevelChunk) {
            check(Thread.currentThread() === ownerThread)
            if (level.dimension().identifier().toString() != activeDimensionId()) return
            nativeLevelTracker?.chunkLoaded(level.dimension().identifier().toString(), chunk.pos.x, chunk.pos.z)
        }

        fun chunkUnloaded(level: ClientLevel, chunk: LevelChunk) {
            check(Thread.currentThread() === ownerThread)
            nativeLevelTracker?.chunkUnloaded(level.dimension().identifier().toString(), chunk.pos.x, chunk.pos.z)
        }

        private fun activeDimensionId(): String? = nativeDimensionId

        private var nativeDimensionId: String? = null

        override fun close() {
            check(Thread.currentThread() === ownerThread) {
                "Topology client runtime must be closed on its owner thread"
            }
            var failure: Throwable? = null
            runCatching { runtime.close() }.onFailure { failure = it }
            runCatching { nativeLevelTracker?.close() }.onFailure { failure = accumulate(failure, it) }
            runCatching { nativeLifecycle?.close() }.onFailure {
                if (failure == null) failure = it else failure.addSuppressed(it)
            }
            runCatching { nativeLease?.close() }.onFailure {
                if (failure == null) failure = it else failure.addSuppressed(it)
            }
            runCatching { registry.close() }.onFailure {
                if (failure == null) failure = it else failure.addSuppressed(it)
            }
            failure?.let { throw IllegalStateException("failed to close Topology client state", it) }
        }
    }

    private fun configuredWorkerCount(): Int =
        System.getProperty("topology.client.workers")?.toIntOrNull()?.coerceIn(1, 16)
            ?: (Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, 4)

    internal companion object {
        private const val CLIENT_WORLD_ID = "minecraft-client"
        private val LOGGER: Logger = Logger.getLogger("Topology/Client")
        private val lock = Any()
        private var state: ClientState? = null

        @JvmStatic
        internal fun submitWorkloadBatch(
            bindings: Collection<WorkloadExecutionBinding>,
        ): WorkloadExecutionQueue.Submission {
            val current = synchronized(lock) { state }
                ?: return WorkloadExecutionQueue.Submission.CLOSED
            return current.runtime.submit(bindings)
        }
    }
}
