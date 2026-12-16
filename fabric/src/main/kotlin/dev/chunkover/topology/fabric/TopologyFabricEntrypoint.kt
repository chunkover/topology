package dev.chunkover.topology.fabric

import com.mojang.brigadier.Command
import dev.chunkover.topology.loader.BlockEntityLifecycleEpochTracker
import dev.chunkover.topology.loader.BlockStateMutationEpochTracker
import dev.chunkover.topology.loader.BlockEntityMembershipRevision
import dev.chunkover.topology.loader.ChunkSnapshotRevision
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import dev.chunkover.topology.loader.ChunkRevisionComponent
import dev.chunkover.topology.loader.WorkloadSnapshotProvider
import dev.chunkover.topology.loader.WorkloadExecutionCoordinator
import dev.chunkover.topology.loader.WorkloadTickBudget
import dev.chunkover.topology.loader.WorkloadCompletionDrainTelemetry
import dev.chunkover.topology.loader.AdaptiveWorkloadTickBudgetController
import dev.chunkover.topology.loader.WorkloadDescriptor
import dev.chunkover.topology.loader.WorkloadDeterminism
import dev.chunkover.topology.loader.WorkloadDefinition
import dev.chunkover.topology.loader.WorkloadComputer
import dev.chunkover.topology.loader.WorkloadCapture
import dev.chunkover.topology.loader.WorkloadRegistry
import dev.chunkover.topology.loader.WorkloadExecutionBinding
import dev.chunkover.topology.loader.WorkloadExecutionSession
import dev.chunkover.topology.loader.WorkloadExecutionQueue
import dev.chunkover.topology.loader.WorkloadValidationResult
import dev.chunkover.topology.loader.CompositeChunkRevision
import dev.chunkover.topology.loader.NativeFfmRuntimeControl
import dev.chunkover.topology.loader.OwnerThreadCommitProtocol
import dev.chunkover.topology.loader.OwnerThreadCommitResult
import dev.chunkover.topology.loader.NativeRuntimeBridge
import dev.chunkover.topology.loader.RuntimeLifecycle
import net.fabricmc.api.ModInitializer
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerBlockEntityEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLevelEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.core.BlockPos
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.chunk.LevelChunk
import java.nio.file.Path
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Level
import java.util.logging.Logger

/**
 * First concrete Minecraft adapter.
 *
 * Lifecycle hooks forward stable identifiers only. The opt-in analyze command
 * captures one chunk on the server thread and sends primitive data to native
 * workers; native code never receives Minecraft objects or mutates game state.
 */
private enum class ChunkSummaryQueueResult { ACCEPTED, SATURATED, CLOSED }

public class TopologyFabricEntrypoint : ModInitializer {
    override fun onInitialize() {
        ServerLevelEvents.LOAD.register(::onLevelLoad)
        ServerLevelEvents.UNLOAD.register(::onLevelUnload)
        ServerChunkEvents.CHUNK_LOAD.register(::onChunkLoad)
        ServerBlockEntityEvents.BLOCK_ENTITY_LOAD.register(::onBlockEntityLoad)
        ServerBlockEntityEvents.BLOCK_ENTITY_UNLOAD.register(::onBlockEntityUnload)
        ServerChunkEvents.CHUNK_UNLOAD.register(::onChunkUnload)
        ServerLifecycleEvents.SERVER_STOPPED.register(::onServerStopped)
        ServerTickEvents.START_SERVER_TICK.register(::onServerTickStart)
        ServerTickEvents.END_SERVER_TICK.register(::onServerTick)
        CommandRegistrationCallback.EVENT.register { dispatcher, _, _ ->
            dispatcher.register(
                Commands.literal("topology")
                    .then(Commands.literal("status").executes { context ->
                        val status = runtimeStatus(context.source.server)
                        context.source.sendSuccess({ Component.literal(status) }, false)
                        Command.SINGLE_SUCCESS
                    })
                    .then(Commands.literal("workloads").executes { context ->
                        val state = synchronized(states) { states[context.source.server] }
                        val summary = state?.workloadSummary()
                            ?: "Topology workload registry is unavailable (native runtime is not initialized)"
                        context.source.sendSuccess({ Component.literal(summary) }, false)
                        Command.SINGLE_SUCCESS
                    })
                    .then(Commands.literal("analyze-region").executes { context ->
                        val player = context.source.playerOrException
                        val level = player.level() as ServerLevel
                        val dimension = dimensionId(level)
                        val chunkX = Math.floorDiv(player.blockPosition().x, 16)
                        val chunkZ = Math.floorDiv(player.blockPosition().z, 16)
                        val regionX = Math.floorDiv(chunkX, REGION_SIZE_CHUNKS)
                        val regionZ = Math.floorDiv(chunkZ, REGION_SIZE_CHUNKS)
                        val state = stateFor(context.source.server) ?: run {
                            context.source.sendFailure(
                                Component.literal("Topology native runtime is unavailable; configure -D$NATIVE_LIBRARY_PROPERTY=<absolute library path>"),
                            )
                            return@executes 0
                        }
                        val submission = state.submitRegionSummary(
                            level = level,
                            dimension = dimension,
                            regionX = regionX,
                            regionZ = regionZ,
                            publish = { summaries ->
                                val nonAirBlocks = summaries.sumOf { it.nonAirBlocks }
                                val highestBlockY = summaries.mapNotNull { it.topNonAirY }.maxOrNull()
                                context.source.sendSuccess(
                                    { Component.literal("Topology processed region ($regionX, $regionZ): " +
                                        summaries.map { it.chunkX to it.chunkZ }.distinct().size +
                                        " chunks; " + nonAirBlocks + " non-air blocks; highest Y=" +
                                        (highestBlockY?.toString() ?: "none")) },
                                    false,
                                )
                            },
                            onFailure = { failure ->
                                LOGGER.log(Level.WARNING, "Topology region workload failed", failure)
                                context.source.sendFailure(Component.literal("Topology region computation failed or became stale"))
                            },
                        )
                        when (submission) {
                            ChunkSummaryQueueResult.ACCEPTED -> context.source.sendSuccess(
                                { Component.literal("Topology queued a bounded sample of loaded chunks in region ($regionX, $regionZ) for incremental capture") },
                                false,
                            )
                            ChunkSummaryQueueResult.SATURATED -> {
                                context.source.sendFailure(Component.literal("Topology region capture queue is full or the region has no tracked loaded chunks"))
                                return@executes 0
                            }
                            ChunkSummaryQueueResult.CLOSED -> {
                                context.source.sendFailure(Component.literal("Topology workload runtime is shutting down"))
                                return@executes 0
                            }
                        }
                        Command.SINGLE_SUCCESS
                    })
                    .then(Commands.literal("analyze-chunk").executes { context ->
                        val player = context.source.playerOrException
                        val level = player.level() as ServerLevel
                        val chunk = level.getChunkAt(player.blockPosition())
                        val state = stateFor(context.source.server) ?: run {
                            context.source.sendFailure(
                                Component.literal("Topology native runtime is unavailable; configure -D$NATIVE_LIBRARY_PROPERTY=<absolute library path>"),
                            )
                            return@executes 0
                        }
                        val dimension = dimensionId(level)
                        val submission = try {
                            state.submitChunkSummary(
                                level = level,
                                chunk = chunk,
                                dimension = dimension,
                                publish = { summaries ->
                                    val nonAirBlocks = summaries.sumOf { it.nonAirBlocks }
                                    val highestBlockY = summaries.mapNotNull { it.topNonAirY }.maxOrNull()
                                    val highestText = highestBlockY?.toString() ?: "none"
                                    context.source.sendSuccess(
                                        { Component.literal("Topology asynchronously processed chunk " + chunk.pos + ": " + nonAirBlocks + " non-air blocks; highest Y=" + highestText) },
                                        false,
                                    )
                                },
                                onFailure = { failure ->
                                    LOGGER.log(Level.WARNING, "Topology chunk workload failed", failure)
                                    context.source.sendFailure(Component.literal("Topology chunk computation failed"))
                                },
                            )
                        } catch (failure: Throwable) {
                            LOGGER.log(Level.WARNING, "Unable to capture or submit Topology chunk workload", failure)
                            context.source.sendFailure(Component.literal("Topology could not submit the chunk workload"))
                            return@executes 0
                        }
                        when (submission) {
                            ChunkSummaryQueueResult.ACCEPTED -> Unit
                            ChunkSummaryQueueResult.SATURATED -> {
                                context.source.sendFailure(Component.literal("Topology workload queue is full; try again shortly"))
                                return@executes 0
                            }
                            ChunkSummaryQueueResult.CLOSED -> {
                                context.source.sendFailure(Component.literal("Topology workload runtime is shutting down"))
                                return@executes 0
                            }
                        }
                        context.source.sendSuccess(
                            { Component.literal("Topology queued chunk " + chunk.pos + " for native parallel computation") },
                            false,
                        )
                        Command.SINGLE_SUCCESS
                    })
            )
        }

        LOGGER.info("Topology Fabric 26.4 lifecycle adapter initialized")
    }

    private fun onLevelLoad(server: MinecraftServer, level: ServerLevel) {
        val state = stateFor(server) ?: return
        val dimensionId = dimensionId(level)
        check(dimensionId !in state.levels) { "duplicate level load: $dimensionId" }
        state.lifecycle.dimensionLoaded(SERVER_WORLD_ID, dimensionId)
        state.registerLevel(level)
    }

    private fun onLevelUnload(server: MinecraftServer, level: ServerLevel) {
        val dimensionId = dimensionId(level)
        blockEntityEpochTracker(server).dimensionUnloaded(dimensionId)
        blockStateMutationEpochTracker(server).dimensionUnloaded(dimensionId)
        val state = synchronized(states) { states[server] } ?: return
        state.invalidateAutomaticChunkSummaries(dimensionId)
        state.unregisterLevel(dimensionId)
        val chunks = state.levels.remove(dimensionId) ?: return

        // Some shutdown paths may not deliver a separate unload callback for
        // every remaining chunk. Drain our tracked coordinates before closing
        // the dimension so the native registry sees a valid parent-child order.
        var failure: Throwable? = null
        for ((x, z) in chunks.toList()) {
            state.invalidateChunkGeneration(dimensionId, x, z)
            runCatching {
                state.lifecycle.chunkUnloaded(SERVER_WORLD_ID, dimensionId, x, z)
            }.onFailure { failure = accumulate(failure, it) }
        }
        runCatching {
            state.lifecycle.dimensionUnloaded(SERVER_WORLD_ID, dimensionId)
        }.onFailure { failure = accumulate(failure, it) }
        failure?.let { LOGGER.log(Level.WARNING, "Failed to fully unload dimension $dimensionId", it) }
    }

    @Suppress("UNUSED_PARAMETER")
    private fun onChunkLoad(level: ServerLevel, chunk: LevelChunk, newlyGenerated: Boolean) {
        val dimensionId = dimensionId(level)
        blockEntityEpochTracker(level.server).chunkLoaded(dimensionId, chunk.pos.x, chunk.pos.z)
        blockStateMutationEpochTracker(level.server).chunkLoaded(dimensionId, chunk.pos.x, chunk.pos.z)
        val state = synchronized(states) { states[level.server] } ?: return
        val chunks = state.levels[dimensionId] ?: return
        val coordinate = chunk.pos.x to chunk.pos.z
        if (chunks.add(coordinate)) {
            state.lifecycle.chunkLoaded(SERVER_WORLD_ID, dimensionId, coordinate.first, coordinate.second)
            state.markChunkLoaded(dimensionId, coordinate.first, coordinate.second)
            state.enqueueAutomaticChunkSummary(level, coordinate.first, coordinate.second)
        }
    }

    private fun onChunkUnload(level: ServerLevel, chunk: LevelChunk) {
        val dimensionId = dimensionId(level)
        blockEntityEpochTracker(level.server).chunkUnloaded(dimensionId, chunk.pos.x, chunk.pos.z)
        blockStateMutationEpochTracker(level.server).chunkUnloaded(dimensionId, chunk.pos.x, chunk.pos.z)
        val state = synchronized(states) { states[level.server] } ?: return
        val chunks = state.levels[dimensionId] ?: return
        val coordinate = chunk.pos.x to chunk.pos.z
        state.invalidateAutomaticChunkSummary(dimensionId, coordinate.first, coordinate.second)
        if (chunks.remove(coordinate)) {
            state.invalidateChunkGeneration(dimensionId, coordinate.first, coordinate.second)
            state.lifecycle.chunkUnloaded(SERVER_WORLD_ID, dimensionId, coordinate.first, coordinate.second)
        }
    }


    private fun onBlockEntityLoad(blockEntity: BlockEntity, level: ServerLevel) {
        advanceBlockEntityLifecycleEpoch(blockEntity, level)
    }

    private fun onBlockEntityUnload(blockEntity: BlockEntity, level: ServerLevel) {
        advanceBlockEntityLifecycleEpoch(blockEntity, level)
    }

    private fun advanceBlockEntityLifecycleEpoch(blockEntity: BlockEntity, level: ServerLevel) {
        val position = blockEntity.blockPos
        val chunkX = Math.floorDiv(position.x, 16)
        val chunkZ = Math.floorDiv(position.z, 16)
        blockEntityEpochTracker(level.server).membershipChanged(
            dimensionId(level),
            chunkX,
            chunkZ,
        )
    }

    private fun onServerTickStart(server: MinecraftServer) {
        val state = synchronized(states) { states[server] } ?: return
        state.markTickStart()
    }

    private fun onServerTick(server: MinecraftServer) {
        val state = synchronized(states) { states[server] } ?: return
        runCatching { state.observeTickAndDrainWorkloadCompletions() }
            .onFailure { LOGGER.log(Level.WARNING, "Failed to observe tick pressure or drain Topology workload completions", it) }
    }

    private fun onServerStopped(server: MinecraftServer) {
        synchronized(blockEntityEpochTrackers) {
            blockEntityEpochTrackers.remove(server)?.clear()
        }
        synchronized(blockStateMutationEpochTrackers) {
            blockStateMutationEpochTrackers.remove(server)?.clear()
        }
        val state = synchronized(states) { states.remove(server) } ?: return
        runCatching { state.close() }
            .onFailure { LOGGER.log(Level.WARNING, "Failed to shut down Topology native runtime", it) }
    }

    private fun runtimeStatus(server: MinecraftServer): String {
        val state = synchronized(states) { states[server] }
        if (state != null) {
            return state.statusSummary()
        }

        val library = System.getProperty(NATIVE_LIBRARY_PROPERTY)
        return if (library.isNullOrBlank()) {
            "Topology runtime: disabled (set -D$NATIVE_LIBRARY_PROPERTY=<absolute library path> and restart the server)"
        } else {
            "Topology runtime: unavailable (native initialization failed; inspect the server log)"
        }
    }

    private fun stateFor(server: MinecraftServer): ServerState? {
        synchronized(states) {
            states[server]?.let { return it }
            if (nativeUnavailable) return null
        }

        val library = System.getProperty(NATIVE_LIBRARY_PROPERTY)
        if (library.isNullOrBlank()) {
            synchronized(states) { nativeUnavailable = true }
            LOGGER.warning(
                "Topology native runtime is disabled: set -D$NATIVE_LIBRARY_PROPERTY=<absolute library path>"
            )
            return null
        }

        var api: NativeFfmRuntimeControl? = null
        return try {
            val workerCount = configuredWorkerCount()
            val nativeApi = NativeFfmRuntimeControl(Path.of(library))
            api = nativeApi
            val bridge = NativeRuntimeBridge(nativeApi, workerCount, EXPECTED_ABI_VERSION)
            val lifecycle = RuntimeLifecycle(bridge)
            lifecycle.worldLoaded(SERVER_WORLD_ID)
            val state = ServerState(server, lifecycle, nativeApi, workerCount, blockEntityEpochTracker(server))
            TopologyWorkloadEvents.registerInto(state.workloadRegistry) { registrationFailure ->
                LOGGER.log(Level.WARNING, "A MOD workload registration callback failed", registrationFailure)
            }
            val executionBindings = TopologyWorkloadExecutionEvents.createBindings(server, state.workloadRegistry) { failure ->
                LOGGER.log(Level.WARNING, "A MOD executable workload factory failed", failure)
            }
            runCatching { state.installExecutionBindings(executionBindings) }
                .onFailure { LOGGER.log(Level.WARNING, "Unable to create the server workload execution session", it) }
            synchronized(states) {
                states[server]?.let {
                    lifecycle.close()
                    return it
                }
                states[server] = state
            }
            state
        } catch (failure: Throwable) {
            runCatching { api?.close() }.onFailure(failure::addSuppressed)
            synchronized(states) { nativeUnavailable = true }
            LOGGER.log(Level.SEVERE, "Unable to initialize Topology native runtime; disabling it for this process", failure)
            null
        }
    }

    private fun configuredWorkerCount(): Int {
        val default = (Runtime.getRuntime().availableProcessors().coerceAtLeast(2) - 1)
        val configured = System.getProperty(WORKER_COUNT_PROPERTY)?.toIntOrNull() ?: default
        require(configured > 0) { "$WORKER_COUNT_PROPERTY must be a positive integer" }
        return configured
    }

    private fun dimensionId(level: ServerLevel): String =
        level.dimension().identifier().toString()

    private fun accumulate(previous: Throwable?, next: Throwable): Throwable {
        if (previous == null) return next
        previous.addSuppressed(next)
        return previous
    }

    private class ServerState(
        private val server: MinecraftServer,
        val lifecycle: RuntimeLifecycle,
        val compute: NativeFfmRuntimeControl,
        private val workerCount: Int,
        val blockEntityLifecycleEpochs: BlockEntityLifecycleEpochTracker,
        val levels: MutableMap<String, MutableSet<Pair<Int, Int>>> = linkedMapOf(),
    ) : AutoCloseable {
        val workloadRegistry = WorkloadRegistry()
        private val chunkSummaryDescriptor = WorkloadDescriptor(
            id = "topology.chunk-column-summary",
            requiredRevisionComponents = setOf(ChunkRevisionComponent.BLOCK_STATES),
            determinism = WorkloadDeterminism.BITWISE,
        )
        private val chunkSummaryRegistration = workloadRegistry.register(chunkSummaryDescriptor)
        private val regionSummaryDescriptor = WorkloadDescriptor(
            id = "topology.region-column-summary",
            requiredRevisionComponents = setOf(ChunkRevisionComponent.BLOCK_STATES),
            determinism = WorkloadDeterminism.BITWISE,
        )
        private val regionSummaryRegistration = workloadRegistry.register(regionSummaryDescriptor)
        private val liveLevels = linkedMapOf<String, ServerLevel>()
        private val generations = ConcurrentHashMap<Triple<String, Int, Int>, Long>()
        private val generationSequence = AtomicLong()
        val commitProtocol = OwnerThreadCommitProtocol(Thread.currentThread())
        val ownerThread: Thread = Thread.currentThread()
        private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
        private val tickBudgetController = AdaptiveWorkloadTickBudgetController()
        private val completionDrainTelemetry = WorkloadCompletionDrainTelemetry()
        private var tickStartedAtNanos: Long? = null
        @Volatile private var lastSessionPumpDurationNanos: Long? = null
        private val workloadCoordinator = WorkloadExecutionCoordinator(
            ownerThread = Thread.currentThread(),
            workerCount = Math.min(workerCount, 4).coerceAtLeast(1),
            queueCapacity = 16,
        )

        private val workloadQueue = WorkloadExecutionQueue(workloadCoordinator)
        private var executionBindingsInstalled = false
        private val chunkSummarySessions = ArrayDeque<WorkloadExecutionSession>()
        private val automaticChunkSummaryCache = ChunkSummaryCache()
        private val automaticChunkSummaryQueue = ArrayDeque<ChunkSummaryCache.Key>()
        private val automaticChunkSummaryQueued = HashSet<ChunkSummaryCache.Key>()
        private val automaticChunkSummaryInFlight = HashSet<ChunkSummaryCache.Key>()
        private val offThreadMutationQueue = ConcurrentLinkedQueue<ChunkSummaryCache.Key>()
        private val offThreadMutationKeys = ConcurrentHashMap.newKeySet<ChunkSummaryCache.Key>()
        private data class PendingRegionCapture(
            val level: ServerLevel,
            val dimension: String,
            val regionX: Int,
            val regionZ: Int,
            val capture: FabricRegionCaptureSession,
            val publish: (List<dev.chunkover.topology.loader.NativeRegionColumnSummary>) -> Unit,
            val onFailure: (Throwable) -> Unit,
            var processedChunks: Int = 0,
        )

        private val regionCaptureSessions = ArrayDeque<PendingRegionCapture>()

        fun registerLevel(level: ServerLevel) {
            check(Thread.currentThread() === ownerThread)
            val dimension = level.dimension().identifier().toString()
            liveLevels[dimension] = level
            levels[dimension] = linkedSetOf()
        }

        fun unregisterLevel(dimension: String) {
            check(Thread.currentThread() === ownerThread)
            liveLevels.remove(dimension)
        }

        private fun lifecycleLevel(dimension: String): ServerLevel? = liveLevels[dimension]
        private val regionSummarySessions = ArrayDeque<WorkloadExecutionSession>()

        fun installExecutionBindings(bindings: Collection<WorkloadExecutionBinding>) {
            check(Thread.currentThread() === ownerThread) {
                "workload bindings must be installed on the server owner thread"
            }
            check(!executionBindingsInstalled) { "workload execution bindings are already installed" }
            executionBindingsInstalled = true
            if (bindings.isNotEmpty()) {
                check(workloadQueue.submit(bindings) == WorkloadExecutionQueue.Submission.ACCEPTED) {
                    "initial workload batch could not be admitted"
                }
            }
        }

        fun submitWorkloadBatch(bindings: Collection<WorkloadExecutionBinding>): WorkloadExecutionQueue.Submission {
            if (closed.get()) return WorkloadExecutionQueue.Submission.CLOSED
            check(Thread.currentThread() === ownerThread) {
                "workload batches must be submitted on the server owner thread"
            }
            if (bindings.isEmpty()) return WorkloadExecutionQueue.Submission.EMPTY
            if (!TopologyWorkloadExecutionEvents.validateBindings(workloadRegistry, bindings)) {
                return WorkloadExecutionQueue.Submission.INVALID
            }
            return workloadQueue.submit(bindings)
        }

        fun markChunkLoaded(dimension: String, x: Int, z: Int) {
            generations[Triple(dimension, x, z)] = generationSequence.incrementAndGet()
        }

        fun invalidateChunkGeneration(dimension: String, x: Int, z: Int) {
            generations.remove(Triple(dimension, x, z))
        }

        fun chunkGeneration(dimension: String, x: Int, z: Int): Long? =
            generations[Triple(dimension, x, z)]

        fun statusSummary(): String {
            val loadedChunkCount = levels.values.sumOf { it.size }
            val loadedDimensionCount = levels.size
            val tick = tickBudgetController.diagnostics()
            val tickDuration = tick.lastTickDurationNanos?.let { "${it / 1_000_000.0}ms" } ?: "warming up"
            val smoothedDuration = tick.smoothedTickDurationNanos?.let { "${it / 1_000_000.0}ms" } ?: "warming up"
            val pressureRatio = tick.pressureRatio?.let { "${"%.2f".format(java.util.Locale.ROOT, it)}x" } ?: "unknown"
            val effectiveTick = tick.lastEffectiveTickDurationNanos?.let { "${it / 1_000_000.0}ms" } ?: "warming up"
            val drain = completionDrainTelemetry.snapshot()
            val lastDrain = drain.lastDurationNanos?.let { "${it / 1_000.0}us/${drain.lastCompletions} callbacks" } ?: "not sampled"
            return "Topology runtime: active; native scheduler workers=$workerCount; " +
                "loaded dimensions=$loadedDimensionCount; tracked chunks=$loadedChunkCount; " +
                "workload workers=${Math.min(workerCount, 4).coerceAtLeast(1)}; " +
                "tick sample=$tickDuration; previous Topology drain=${tick.lastTopologyDrainDurationNanos?.div(1_000.0) ?: "unknown"}us; " +
                "combined pressure input=$effectiveTick; tick EWMA=$smoothedDuration; pressure=${tick.pressure}; " +
                "pressure ratio=$pressureRatio; completion budget=${tick.budget.maxDurationNanos / 1_000}us/" +
                "${tick.budget.maximumCompletions} callbacks; last adjustment=${tick.lastAdjustment}; " +
                "observations=${tick.observations}; increases=${tick.increases}; decreases=${tick.decreases}; " +
                "last Topology drain=$lastDrain; drain average=${drain.averageDurationNanos / 1_000.0}us; " +
                "drain max=${drain.maximumDurationNanos / 1_000.0}us; total callbacks=${drain.totalCompletions}; " +
                "automatic summary queue=${automaticChunkSummaryQueue.size}; cached chunk summaries=${automaticChunkSummaryCache.size()}"
        }

        fun workloadSummary(): String {
            val registered = workloadRegistry.snapshot()
            if (registered.isEmpty()) return "No Topology workloads are registered"
            val metadata = registered.joinToString(
                prefix = "Registered Topology workloads: ",
                separator = "; ",
            ) { descriptor ->
                descriptor.id + " [determinism=" + descriptor.determinism.name +
                    ", requires=" + descriptor.requiredRevisionComponents
                        .map { it.name }
                        .sorted()
                        .joinToString(",") + "]"
            }
            val queuedBatches = workloadQueue.pendingBatches()
            val execution = if (queuedBatches == 0) "No pending MOD workload batches" else
                "Pending MOD workload batches=$queuedBatches"
            return "$metadata. $execution. Pending chunk-summary sessions=${chunkSummarySessions.size}; " +
                "automatic summary queue=${automaticChunkSummaryQueue.size}; cached chunk summaries=${automaticChunkSummaryCache.size()}; " +
                "region captures=${regionCaptureSessions.size}; region summary sessions=${regionSummarySessions.size}"
        }

        /**
         * Returns a detached summary only while its chunk lifecycle and observed
         * mutation epoch still match the values used to compute it.
         *
         * This is an owner-thread API: callers must not retain the result as a
         * live-world view, and must treat null as a cache miss.
         */
        fun cachedChunkSummary(
            dimension: String,
            chunkX: Int,
            chunkZ: Int,
        ): List<dev.chunkover.topology.loader.NativeChunkColumnSummary>? {
            check(Thread.currentThread() === ownerThread) {
                "cached chunk summaries may only be read on the server owner thread"
            }
            if (closed.get() || (chunkX to chunkZ) !in levels[dimension].orEmpty()) return null
            val generation = chunkGeneration(dimension, chunkX, chunkZ) ?: return null
            val mutationEpoch = observedBlockStateMutationEpoch(
                server,
                dimension,
                chunkX,
                chunkZ,
            ) ?: return null
            return automaticChunkSummaryCache
                .get(ChunkSummaryCache.Key(dimension, chunkX, chunkZ), generation, mutationEpoch)
                ?.summaries
                ?.toList()
        }

        fun enqueueAutomaticChunkSummary(level: ServerLevel, chunkX: Int, chunkZ: Int) {
            if (closed.get() || Thread.currentThread() !== ownerThread) return
            val key = ChunkSummaryCache.Key(level.dimension().identifier().toString(), chunkX, chunkZ)
            if (automaticChunkSummaryQueued.add(key)) {
                if (automaticChunkSummaryQueue.size >= MAX_PENDING_AUTOMATIC_CHUNK_SUMMARIES) {
                    automaticChunkSummaryQueued.remove(key)
                    return
                }
                automaticChunkSummaryQueue.addLast(key)
            }
        }

        fun invalidateAutomaticChunkSummary(dimension: String, chunkX: Int, chunkZ: Int) {
            val key = ChunkSummaryCache.Key(dimension, chunkX, chunkZ)
            automaticChunkSummaryCache.invalidate(key)
            automaticChunkSummaryQueued.remove(key)
            automaticChunkSummaryQueue.remove(key)
            offThreadMutationKeys.remove(key)
            offThreadMutationQueue.remove(key)
        }

        fun invalidateAutomaticChunkSummaries(dimension: String) {
            automaticChunkSummaryCache.invalidateDimension(dimension)
            automaticChunkSummaryQueued.removeAll { it.dimension == dimension }
            automaticChunkSummaryQueue.removeAll { it.dimension == dimension }
            offThreadMutationKeys.removeAll { it.dimension == dimension }
            offThreadMutationQueue.removeAll { it.dimension == dimension }
        }

        fun enqueueOffThreadMutationInvalidation(dimension: String, chunkX: Int, chunkZ: Int) {
            val key = ChunkSummaryCache.Key(dimension, chunkX, chunkZ)
            if (key !in offThreadMutationKeys && offThreadMutationKeys.size >= MAX_PENDING_OFF_THREAD_INVALIDATIONS) return
            if (offThreadMutationKeys.add(key)) offThreadMutationQueue.offer(key)
        }

        private fun drainOffThreadMutationInvalidations() {
            repeat(MAX_OFF_THREAD_INVALIDATIONS_PER_TICK) {
                val key = offThreadMutationQueue.poll() ?: return
                offThreadMutationKeys.remove(key)
                val level = lifecycleLevel(key.dimension) ?: return@repeat
                onBlockStateMutationObserved(level, key.dimension, key.chunkX, key.chunkZ)
            }
        }

        fun onBlockStateMutationObserved(level: ServerLevel, dimension: String, chunkX: Int, chunkZ: Int) {
            check(Thread.currentThread() === ownerThread)
            val key = ChunkSummaryCache.Key(dimension, chunkX, chunkZ)
            automaticChunkSummaryCache.invalidate(key)
            if (key in automaticChunkSummaryInFlight) automaticChunkSummaryQueued.remove(key)
            enqueueAutomaticChunkSummary(level, chunkX, chunkZ)
        }

        private fun pumpAutomaticChunkSummaryQueue() {
            if (automaticChunkSummaryQueue.isEmpty() || closed.get()) return
            val key = automaticChunkSummaryQueue.removeFirst()
            if (!automaticChunkSummaryQueued.contains(key)) return
            if (key in automaticChunkSummaryInFlight) {
                automaticChunkSummaryQueue.addLast(key)
                return
            }
            val level = levels[key.dimension]?.let { _ ->
                // Resolve the live dimension from the server without loading a chunk.
                lifecycleLevel(key.dimension)
            } ?: run {
                automaticChunkSummaryQueued.remove(key)
                return
            }
            val chunk = level.getChunkSource().getChunkNow(key.chunkX, key.chunkZ)
            if (chunk == null || chunkGeneration(key.dimension, key.chunkX, key.chunkZ) == null) {
                automaticChunkSummaryQueued.remove(key)
                return
            }
            val generation = checkNotNull(chunkGeneration(key.dimension, key.chunkX, key.chunkZ))
            val mutationEpoch = observedBlockStateMutationEpoch(
                level.server,
                key.dimension,
                key.chunkX,
                key.chunkZ,
            ) ?: run {
                automaticChunkSummaryQueued.remove(key)
                return
            }
            if (automaticChunkSummaryCache.get(key, generation, mutationEpoch) != null) {
                automaticChunkSummaryQueued.remove(key)
                return
            }
            automaticChunkSummaryInFlight.add(key)
            val result = runCatching {
                submitChunkSummary(
                    level = level,
                    chunk = chunk,
                    dimension = key.dimension,
                    publish = { summaries ->
                        val currentGeneration = chunkGeneration(key.dimension, key.chunkX, key.chunkZ)
                        val currentMutationEpoch = observedBlockStateMutationEpoch(
                            level.server,
                            key.dimension,
                            key.chunkX,
                            key.chunkZ,
                        )
                        if (currentGeneration != null && currentMutationEpoch != null) {
                            automaticChunkSummaryCache.publish(
                                key,
                                currentGeneration,
                                currentMutationEpoch,
                                summaries,
                            )
                        }
                        automaticChunkSummaryInFlight.remove(key)
                        if (key !in automaticChunkSummaryQueue) automaticChunkSummaryQueued.remove(key)
                    },
                    onFailure = { failure ->
                        automaticChunkSummaryInFlight.remove(key)
                        if (key !in automaticChunkSummaryQueue) automaticChunkSummaryQueued.remove(key)
                        LOGGER.log(Level.FINE, "Automatic chunk summary was not published for $key", failure)
                    },
                )
            }.getOrElse {
                automaticChunkSummaryInFlight.remove(key)
                LOGGER.log(Level.WARNING, "Unable to schedule automatic chunk summary for $key", it)
                ChunkSummaryQueueResult.SATURATED
            }
            when (result) {
                ChunkSummaryQueueResult.ACCEPTED -> Unit
                ChunkSummaryQueueResult.SATURATED -> automaticChunkSummaryQueue.addLast(key)
                ChunkSummaryQueueResult.CLOSED -> automaticChunkSummaryQueued.remove(key)
            }
        }

        fun submitChunkSummary(
            level: ServerLevel,
            chunk: LevelChunk,
            dimension: String,
            publish: (List<dev.chunkover.topology.loader.NativeChunkColumnSummary>) -> Unit,
            onFailure: (Throwable) -> Unit = {},
        ): ChunkSummaryQueueResult {
            if (closed.get()) return ChunkSummaryQueueResult.CLOSED
            check(Thread.currentThread() === ownerThread) {
                "chunk summary workloads must be queued on the server owner thread"
            }
            if (chunkSummarySessions.size >= MAX_PENDING_CHUNK_SUMMARY_SESSIONS) {
                return ChunkSummaryQueueResult.SATURATED
            }

            // Snapshot capture is deferred until the session is pumped at
            // END_SERVER_TICK, so the command only creates a bounded work item.
            val snapshotMinY = level.minY
            val snapshotHeight = level.height
            val chunkX = chunk.pos.x
            val chunkZ = chunk.pos.z
            check(workloadRegistry.find(chunkSummaryDescriptor.id) === chunkSummaryDescriptor) {
                "built-in chunk summary workload is not registered"
            }
            val definition = WorkloadDefinition(
                descriptor = chunkSummaryDescriptor,
                snapshotProvider = WorkloadSnapshotProvider<Unit, IntArray> {
                    val generation = chunkGeneration(dimension, chunkX, chunkZ)
                        ?: error("Topology has not registered this chunk's current lifecycle")
                    val snapshot = FabricChunkSnapshotAdapter.capture(level, chunk)
                    WorkloadCapture(
                        snapshot,
                        CompositeChunkRevision.of(ChunkSnapshotRevision(generation, snapshot)),
                    )
                },
                computer = WorkloadComputer { snapshot ->
                    check(!closed.get()) { "Topology server runtime is closing" }
                    compute.summarizeChunkScheduled(
                        SERVER_WORLD_ID,
                        dimension,
                        chunkX,
                        chunkZ,
                        snapshot,
                        16,
                        16,
                        snapshotHeight,
                        snapshotMinY,
                    )
                },
            )
            val binding = WorkloadExecutionBinding.create(
                definition = definition,
                context = Unit,
                isCurrent = { capture ->
                    val result = commitProtocol.commitIfCurrent(
                        revision = capture.revision,
                        currentGeneration = { chunkGeneration(dimension, chunkX, chunkZ) },
                        currentBlockStateIds = { FabricChunkSnapshotAdapter.capture(level, chunk) },
                    ) { Unit }
                    result == OwnerThreadCommitResult.COMMITTED
                },
                publish = publish,
                onFailure = onFailure,
            )
            chunkSummarySessions.addLast(WorkloadExecutionSession(workloadCoordinator, listOf(binding)))
            return ChunkSummaryQueueResult.ACCEPTED
        }

        fun submitRegionSummary(
            level: ServerLevel,
            dimension: String,
            regionX: Int,
            regionZ: Int,
            publish: (List<dev.chunkover.topology.loader.NativeRegionColumnSummary>) -> Unit,
            onFailure: (Throwable) -> Unit = {},
        ): ChunkSummaryQueueResult {
            if (closed.get()) return ChunkSummaryQueueResult.CLOSED
            check(Thread.currentThread() === ownerThread) {
                "region summary workloads must be queued on the server owner thread"
            }
            if (regionCaptureSessions.size + regionSummarySessions.size >= MAX_PENDING_REGION_SUMMARY_SESSIONS) {
                return ChunkSummaryQueueResult.SATURATED
            }
            val cellsPerChunk = 16L * 16L * level.height
            if (cellsPerChunk <= 0L) return ChunkSummaryQueueResult.SATURATED
            val maximumChunks = minOf(
                REGION_SIZE_CHUNKS * REGION_SIZE_CHUNKS,
                (FabricRegionSnapshotAdapter.MAX_REGION_CELLS / cellsPerChunk).toInt(),
            )
            if (maximumChunks <= 0) return ChunkSummaryQueueResult.SATURATED
            val coordinates = levels[dimension]
                .orEmpty()
                .filter { (x, z) ->
                    Math.floorDiv(x, REGION_SIZE_CHUNKS) == regionX &&
                        Math.floorDiv(z, REGION_SIZE_CHUNKS) == regionZ
                }
                .sortedWith(compareBy<Pair<Int, Int>>({ it.second }, { it.first }))
                .take(maximumChunks)
            if (coordinates.isEmpty()) return ChunkSummaryQueueResult.SATURATED
            val capture = FabricRegionSnapshotAdapter.beginCapture(
                level,
                coordinates,
                REGION_SIZE_CHUNKS,
                regionX,
                regionZ,
            )
            regionCaptureSessions.addLast(
                PendingRegionCapture(level, dimension, regionX, regionZ, capture, publish, onFailure),
            )
            return ChunkSummaryQueueResult.ACCEPTED
        }

        private fun installRegionSummarySession(
            pending: PendingRegionCapture,
            capture: FabricRegionCapture,
        ) {
            check(capture.chunks.isNotEmpty())
            check(workloadRegistry.find(regionSummaryDescriptor.id) === regionSummaryDescriptor)
            val first = capture.chunks.first()
            val revision = CompositeChunkRevision.of(
                ChunkSnapshotRevision(first.generation, first.blockStateIds),
            )
            val definition = WorkloadDefinition(
                descriptor = regionSummaryDescriptor,
                snapshotProvider = WorkloadSnapshotProvider<Unit, FabricRegionCapture> {
                    WorkloadCapture(capture, revision)
                },
                computer = WorkloadComputer { snapshot ->
                    check(!closed.get()) { "Topology server runtime is closing" }
                    val coordinates = IntArray(snapshot.chunks.size * 2)
                    val totalCells = snapshot.chunks.sumOf { it.blockStateIds.size }
                    val blockStateIds = IntArray(totalCells)
                    var cellOffset = 0
                    snapshot.chunks.forEachIndexed { index, chunk ->
                        coordinates[index * 2] = chunk.chunkX
                        coordinates[index * 2 + 1] = chunk.chunkZ
                        System.arraycopy(
                            chunk.blockStateIds,
                            0,
                            blockStateIds,
                            cellOffset,
                            chunk.blockStateIds.size,
                        )
                        cellOffset += chunk.blockStateIds.size
                    }
                    compute.summarizeRegionScheduled(
                        SERVER_WORLD_ID,
                        pending.dimension,
                        snapshot.regionX,
                        snapshot.regionZ,
                        coordinates,
                        blockStateIds,
                        16,
                        16,
                        snapshot.height,
                        snapshot.minY,
                    )
                },
            )
            val validationSession = FabricRegionValidationSession(capture)
            val binding = WorkloadExecutionBinding.createWithDeferredValidation(
                definition = definition,
                context = Unit,
                validate = { workloadCapture ->
                    val staged = validationSession.validateNext { source ->
                        val current = pending.level.getChunkSource()
                            .getChunkNow(source.chunkX, source.chunkZ)
                        current != null &&
                            current.level === pending.level &&
                            current.pos.x == source.chunkX &&
                            current.pos.z == source.chunkZ &&
                            chunkGeneration(pending.dimension, source.chunkX, source.chunkZ) == source.generation &&
                            observedBlockStateMutationEpoch(
                                pending.level.server,
                                pending.dimension,
                                source.chunkX,
                                source.chunkZ,
                            ) == source.observedMutationEpoch
                    }
                    when (staged) {
                        WorkloadValidationResult.DEFERRED -> WorkloadValidationResult.DEFERRED
                        WorkloadValidationResult.STALE -> WorkloadValidationResult.STALE
                        WorkloadValidationResult.CURRENT -> {
                            // The staged pass spreads cheap lifecycle checks across ticks.
                            // This final exact scan is the atomic owner-thread validation
                            // that closes the window in which an earlier chunk could change
                            // after its staged check.
                            val result = commitProtocol.commitIfCurrent(
                                revision = workloadCapture.revision,
                                currentGeneration = {
                                    chunkGeneration(pending.dimension, first.chunkX, first.chunkZ)
                                },
                                currentBlockStateIds = {
                                    val current = pending.level.getChunkSource()
                                        .getChunkNow(first.chunkX, first.chunkZ)
                                    if (current == null) IntArray(0)
                                    else FabricChunkSnapshotAdapter.capture(pending.level, current)
                                },
                                additionalRevisionIsCurrent = {
                                    FabricRegionSnapshotAdapter.matches(
                                        pending.level,
                                        workloadCapture.value,
                                        currentChunk = { x, z ->
                                            pending.level.getChunkSource().getChunkNow(x, z)
                                        },
                                        generationFor = { x, z ->
                                            chunkGeneration(pending.dimension, x, z)
                                        },
                                        mutationEpochFor = { x, z ->
                                            observedBlockStateMutationEpoch(
                                                pending.level.server,
                                                pending.dimension,
                                                x,
                                                z,
                                            )
                                        },
                                    )
                                },
                            ) { Unit }
                            if (result == OwnerThreadCommitResult.COMMITTED) {
                                WorkloadValidationResult.CURRENT
                            } else {
                                WorkloadValidationResult.STALE
                            }
                        }
                    }
                },
                publish = pending.publish,
                onFailure = pending.onFailure,
            )
            regionSummarySessions.addLast(
                WorkloadExecutionSession(workloadCoordinator, listOf(binding)),
            )
        }

        fun markTickStart() {
            tickStartedAtNanos = System.nanoTime()
        }

        fun observeTickAndDrainWorkloadCompletions(): Int {
            val startedAt = tickStartedAtNanos
            tickStartedAtNanos = null
            val budget = if (startedAt == null) {
                tickBudgetController.currentBudget()
            } else {
                // The current drain has not happened yet. Use the previous
                // measured drain to estimate total owner-thread tick cost.
                val previousDrainNanos = completionDrainTelemetry.snapshot().lastDurationNanos ?: 0L
                tickBudgetController.observeTickDuration(
                    tickDurationNanos = (System.nanoTime() - startedAt).coerceAtLeast(0L),
                    topologyDrainDurationNanos = previousDrainNanos,
                )
            }
            val startedAtNanos = System.nanoTime()
            var remainingCompletions = budget.maximumCompletions
            var remainingSubmissions = budget.maximumSubmissions
            var operations = 0
            try {
                drainOffThreadMutationInvalidations()
                pumpAutomaticChunkSummaryQueue()
                for (pending in regionCaptureSessions.toList()) {
                    val elapsed = (System.nanoTime() - startedAtNanos).coerceAtLeast(0L)
                    val remainingNanos = (budget.maxDurationNanos - elapsed).coerceAtLeast(0L)
                    if (remainingNanos == 0L || remainingCompletions == 0 || remainingSubmissions == 0) break
                    val allowance = minOf(remainingSubmissions, MAX_REGION_CAPTURE_CHUNKS_PER_TICK)
                    val progress = pending.capture.pump(
                        pending.level,
                        allowance,
                        remainingNanos,
                        currentChunk = { x, z -> pending.level.getChunkSource().getChunkNow(x, z) },
                        generationFor = { x, z -> chunkGeneration(pending.dimension, x, z) },
                        mutationEpochFor = { x, z ->
                            observedBlockStateMutationEpoch(
                                pending.level.server,
                                pending.dimension,
                                x,
                                z,
                            )
                        },
                    )
                    val used = (progress.processedChunks - pending.processedChunks).coerceAtLeast(0)
                    pending.processedChunks = progress.processedChunks
                    operations += used
                    remainingCompletions = (remainingCompletions - used).coerceAtLeast(0)
                    remainingSubmissions = (remainingSubmissions - used).coerceAtLeast(0)
                    when (progress.state) {
                        FabricRegionCaptureState.CAPTURING -> Unit
                        FabricRegionCaptureState.COMPLETE -> {
                            regionCaptureSessions.remove(pending)
                            runCatching {
                                installRegionSummarySession(pending, checkNotNull(pending.capture.result()))
                            }.onFailure(pending.onFailure)
                        }
                        FabricRegionCaptureState.STALE -> {
                            regionCaptureSessions.remove(pending)
                            runCatching { pending.onFailure(IllegalStateException("Region capture became stale")) }
                                .onFailure { LOGGER.log(Level.WARNING, "Region capture failure callback failed", it) }
                        }
                    }
                }

                workloadQueue.let { queue ->
                    val elapsed = (System.nanoTime() - startedAtNanos).coerceAtLeast(0L)
                    val remainingNanos = (budget.maxDurationNanos - elapsed).coerceAtLeast(0L)
                    if (remainingNanos > 0L && remainingCompletions > 0 && remainingSubmissions > 0) {
                        val used = queue.pump(
                            WorkloadTickBudget(remainingNanos, remainingCompletions, remainingSubmissions),
                            tickBudgetController.diagnostics().pressure,
                        )
                        operations += used
                        remainingCompletions = (remainingCompletions - used).coerceAtLeast(0)
                        remainingSubmissions = (remainingSubmissions - used).coerceAtLeast(0)
                    }
                }
                val sessions = buildList {
                    chunkSummarySessions.forEach { add(it) }
                    regionSummarySessions.forEach { add(it) }
                }
                for (session in sessions) {
                    val elapsed = (System.nanoTime() - startedAtNanos).coerceAtLeast(0L)
                    val remainingNanos = (budget.maxDurationNanos - elapsed).coerceAtLeast(0L)
                    if (remainingNanos == 0L || remainingCompletions == 0 || remainingSubmissions == 0) break
                    val used = session.pump(
                        WorkloadTickBudget(remainingNanos, remainingCompletions, remainingSubmissions),
                        tickBudgetController.diagnostics().pressure,
                    )
                    operations += used
                    // pump() reports completions + admissions as one count.
                    // Subtracting from both caps is conservative and guarantees
                    // that a collection of sessions cannot multiply the tick budget.
                    remainingCompletions = (remainingCompletions - used).coerceAtLeast(0)
                    remainingSubmissions = (remainingSubmissions - used).coerceAtLeast(0)
                }
                chunkSummarySessions.removeAll { it.isComplete() }
                regionSummarySessions.removeAll { it.isComplete() }
                return operations
            } finally {
                lastSessionPumpDurationNanos = (System.nanoTime() - startedAtNanos).coerceAtLeast(0L)
            }
        }

        fun drainWorkloadCompletions(budget: WorkloadTickBudget): Int {
            val startedAt = System.nanoTime()
            var completions = 0
            try {
                completions = workloadCoordinator.drainCompletions(
                    budget.maximumCompletions,
                    budget.maxDurationNanos,
                )
                return completions
            } finally {
                completionDrainTelemetry.record(
                    durationNanos = (System.nanoTime() - startedAt).coerceAtLeast(0L),
                    completions = completions,
                )
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            // Do not destroy the native runtime while any JVM worker may still
            // be inside an FFM downcall. A failed worker drain intentionally
            // leaves the native runtime open rather than risking use-after-close.
            workloadQueue.close()
            chunkSummarySessions.forEach { it.close() }
            chunkSummarySessions.clear()
            regionCaptureSessions.clear()
            regionSummarySessions.forEach { it.close() }
            regionSummarySessions.clear()
            workloadCoordinator.close()
            workloadRegistry.close()
            var failure: Throwable? = null
            runCatching { lifecycle.close() }.onFailure { failure = it }
            generations.clear()
            liveLevels.clear()
            automaticChunkSummaryCache.clear()
            automaticChunkSummaryQueue.clear()
            automaticChunkSummaryQueued.clear()
            automaticChunkSummaryInFlight.clear()
            offThreadMutationQueue.clear()
            offThreadMutationKeys.clear()
            blockEntityLifecycleEpochs.clear()
            failure?.let { throw IllegalStateException("failed to close Topology server state", it) }
        }
    }

    public companion object {
        const val EXPECTED_ABI_VERSION = 5
        const val SERVER_WORLD_ID = "minecraft-server"
        const val NATIVE_LIBRARY_PROPERTY = "topology.native.library"
        const val WORKER_COUNT_PROPERTY = "topology.worker-count"
        const val MAX_PENDING_CHUNK_SUMMARY_SESSIONS = 16
        const val MAX_PENDING_AUTOMATIC_CHUNK_SUMMARIES = 256
        const val MAX_PENDING_OFF_THREAD_INVALIDATIONS = 256
        const val MAX_OFF_THREAD_INVALIDATIONS_PER_TICK = 64
        const val MAX_PENDING_REGION_SUMMARY_SESSIONS = 1
        const val MAX_REGION_CAPTURE_CHUNKS_PER_TICK = 1
        const val REGION_SIZE_CHUNKS = 8

        val LOGGER: Logger = Logger.getLogger("Topology")

        /**
         * Called by the BlockEntity#setChanged mixin. This advances an
         * invalidation epoch only; it is not proof of complete data coverage.
         */
        private val blockEntityEpochTrackers: MutableMap<MinecraftServer, BlockEntityLifecycleEpochTracker> =
            IdentityHashMap()

        private val blockStateMutationEpochTrackers: MutableMap<MinecraftServer, BlockStateMutationEpochTracker> =
            IdentityHashMap()

        private fun blockStateMutationEpochTracker(server: MinecraftServer): BlockStateMutationEpochTracker =
            synchronized(blockStateMutationEpochTrackers) {
                blockStateMutationEpochTrackers.getOrPut(server) { BlockStateMutationEpochTracker() }
            }

        /**
         * Current observed LevelChunk#setBlockState mutation epoch. This is an
         * early invalidation hint only; exact block-state comparison is still required.
         */
        @JvmStatic
        public fun observedBlockStateMutationEpoch(
            server: MinecraftServer,
            dimension: String,
            chunkX: Int,
            chunkZ: Int,
        ): Long? = synchronized(blockStateMutationEpochTrackers) {
            blockStateMutationEpochTrackers[server]?.currentEpoch(dimension, chunkX, chunkZ)
        }

        /** Called by the allowlisted LevelChunk mutation hook. */
        @JvmStatic
        public fun onBlockStateMutationObserved(chunk: LevelChunk) {
            val level = chunk.level as? ServerLevel ?: return
            val dimension = level.dimension().identifier().toString()
            blockStateMutationEpochTracker(level.server).mutationObserved(
                dimension,
                chunk.pos.x,
                chunk.pos.z,
            )
            val state = synchronized(states) { states[level.server] } ?: return
            // The ASM hook may observe generation or MOD activity outside the
            // server thread. The epoch tracker is thread-safe; cache/queue
            // mutation is deliberately confined to the owner thread.
            if (Thread.currentThread() === state.ownerThread) {
                state.onBlockStateMutationObserved(level, dimension, chunk.pos.x, chunk.pos.z)
            } else {
                state.enqueueOffThreadMutationInvalidation(dimension, chunk.pos.x, chunk.pos.z)
            }
        }

        private fun blockEntityEpochTracker(server: MinecraftServer): BlockEntityLifecycleEpochTracker =
            synchronized(blockEntityEpochTrackers) {
                blockEntityEpochTrackers.getOrPut(server) { BlockEntityLifecycleEpochTracker() }
            }

        /**
         * Read-only lifecycle epoch diagnostic. This reports observed notifications,
         * not complete Block Entity data revision coverage.
         */
        @JvmStatic
        public fun observedBlockEntityEpoch(
            server: MinecraftServer,
            dimension: String,
            chunkX: Int,
            chunkZ: Int,
        ): Long? = synchronized(blockEntityEpochTrackers) {
            blockEntityEpochTrackers[server]?.currentEpoch(dimension, chunkX, chunkZ)
        }

        /**
         * Captures the adapter's conservative Block Entity membership token.
         * Live instances use identity plus observed lifecycle invalidation;
         * pending entries use copied persisted NBT. This is not full
         * BLOCK_ENTITIES revision coverage.
         */
        @JvmStatic
        public fun captureBlockEntityMembershipRevision(
            level: ServerLevel,
            chunk: LevelChunk,
        ): BlockEntityMembershipRevision? =
            FabricBlockEntityMembershipAdapter.captureTracked(
                level,
                chunk,
                level.dimension().identifier().toString(),
                blockEntityEpochTracker(level.server),
            )

        /** Revalidates a token captured by [captureBlockEntityMembershipRevision]. */
        @JvmStatic
        public fun matchesBlockEntityMembershipRevision(
            level: ServerLevel,
            chunk: LevelChunk,
            revision: BlockEntityMembershipRevision,
        ): Boolean =
            FabricBlockEntityMembershipAdapter.matchesTracked(
                level,
                chunk,
                level.dimension().identifier().toString(),
                blockEntityEpochTracker(level.server),
                revision,
            )

        @JvmStatic
        public fun onBlockEntityMarkedChanged(level: ServerLevel, position: BlockPos) {
            blockEntityEpochTracker(level.server).dataMarkedChanged(
                level.dimension().identifier().toString(),
                Math.floorDiv(position.x, 16),
                Math.floorDiv(position.z, 16),
            )
        }
        private val states: MutableMap<MinecraftServer, ServerState> = IdentityHashMap()

        /**
         * Reads an automatically computed, detached chunk summary if its
         * lifecycle generation and observed mutation epoch are still current.
         * Must be called on the Minecraft server thread. Returns null on a miss.
         */
        @JvmStatic
        public fun cachedChunkSummary(
            server: MinecraftServer,
            dimension: String,
            chunkX: Int,
            chunkZ: Int,
        ): List<dev.chunkover.topology.loader.NativeChunkColumnSummary>? {
            val state = synchronized(states) { states[server] } ?: return null
            return state.cachedChunkSummary(dimension, chunkX, chunkZ)
        }

        @JvmStatic
        public fun submitWorkloadBatch(
            server: MinecraftServer,
            bindings: Collection<WorkloadExecutionBinding>,
        ): WorkloadExecutionQueue.Submission {
            val state = synchronized(states) { states[server] }
                ?: return WorkloadExecutionQueue.Submission.CLOSED
            return state.submitWorkloadBatch(bindings)
        }
        var nativeUnavailable: Boolean = false
    }
}
