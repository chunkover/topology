package dev.chunkover.topology.fabric

import com.mojang.brigadier.Command
import dev.chunkover.topology.loader.BlockEntityLifecycleEpochTracker
import dev.chunkover.topology.loader.BlockEntityMembershipRevision
import dev.chunkover.topology.loader.ChunkSnapshotRevision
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
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
public class TopologyFabricEntrypoint : ModInitializer {
    override fun onInitialize() {
        ServerLevelEvents.LOAD.register(::onLevelLoad)
        ServerLevelEvents.UNLOAD.register(::onLevelUnload)
        ServerChunkEvents.CHUNK_LOAD.register(::onChunkLoad)
        ServerBlockEntityEvents.BLOCK_ENTITY_LOAD.register(::onBlockEntityLoad)
        ServerBlockEntityEvents.BLOCK_ENTITY_UNLOAD.register(::onBlockEntityUnload)
        ServerChunkEvents.CHUNK_UNLOAD.register(::onChunkUnload)
        ServerLifecycleEvents.SERVER_STOPPED.register(::onServerStopped)
        CommandRegistrationCallback.EVENT.register { dispatcher, _, _ ->
            dispatcher.register(
                Commands.literal("topology")
                    .then(Commands.literal("status").executes { context ->
                        val status = runtimeStatus(context.source.server)
                        context.source.sendSuccess({ Component.literal(status) }, false)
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
                        val chunkX = chunk.pos.x
                        val chunkZ = chunk.pos.z
                        val generation = state.chunkGeneration(dimension, chunkX, chunkZ)
                        if (generation == null) {
                            context.source.sendFailure(Component.literal("Topology has not registered this chunk's current lifecycle"))
                            return@executes 0
                        }
                        val minY = level.minY
                        val height = level.height
                        val snapshot = FabricChunkSnapshotAdapter.capture(level, chunk)
                        // The captured array is now owned by the revision token and is
                        // never mutated after submission.
                        val revision = ChunkSnapshotRevision(generation, snapshot)
                        val future = try {
                            state.submitChunkSummary(
                                dimension, chunkX, chunkZ, snapshot, minY, height,
                            )
                        } catch (rejected: java.util.concurrent.RejectedExecutionException) {
                            context.source.sendFailure(Component.literal("Topology compute queue is full; try again shortly"))
                            return@executes 0
                        }
                        future.whenComplete { summaries, failure ->
                            runCatching {
                                context.source.server.execute {
                                    if (failure != null) {
                                        LOGGER.log(Level.WARNING, "Topology chunk compute failed", failure)
                                        context.source.sendFailure(Component.literal("Topology chunk computation failed"))
                                    } else {
                                        runCatching {
                                            state.commitProtocol.commitIfCurrent(
                                                revision = revision,
                                                currentGeneration = { state.chunkGeneration(dimension, chunkX, chunkZ) },
                                                currentBlockStateIds = { FabricChunkSnapshotAdapter.capture(level, chunk) },
                                            ) {
                                                val nonAirBlocks = summaries.sumOf { it.nonAirBlocks }
                                                val highestBlockY = summaries.mapNotNull { it.topNonAirY }.maxOrNull()
                                                val highestText = highestBlockY?.toString() ?: "none"
                                                context.source.sendSuccess(
                                                    { Component.literal("Topology asynchronously processed chunk " + chunk.pos + ": " + nonAirBlocks + " non-air blocks; highest Y=" + highestText) },
                                                    false,
                                                )
                                            }
                                        }.onSuccess { result ->
                                            if (result == OwnerThreadCommitResult.STALE) {
                                                context.source.sendFailure(
                                                    Component.literal("Topology discarded a stale result because the chunk was unloaded, reloaded, or its block states changed"),
                                                )
                                            }
                                        }.onFailure {
                                            LOGGER.log(Level.WARNING, "Unable to validate or publish Topology chunk result", it)
                                            context.source.sendFailure(Component.literal("Topology could not safely publish the chunk result"))
                                        }
                                    }
                                }
                            }.onFailure { LOGGER.log(Level.FINE, "Unable to publish completed chunk summary", it) }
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
        state.levels[dimensionId] = linkedSetOf()
    }

    private fun onLevelUnload(server: MinecraftServer, level: ServerLevel) {
        val dimensionId = dimensionId(level)
        blockEntityEpochTracker(server).dimensionUnloaded(dimensionId)
        val state = synchronized(states) { states[server] } ?: return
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
        val state = synchronized(states) { states[level.server] } ?: return
        val chunks = state.levels[dimensionId] ?: return
        val coordinate = chunk.pos.x to chunk.pos.z
        if (chunks.add(coordinate)) {
            state.lifecycle.chunkLoaded(SERVER_WORLD_ID, dimensionId, coordinate.first, coordinate.second)
            state.markChunkLoaded(dimensionId, coordinate.first, coordinate.second)
        }
    }

    private fun onChunkUnload(level: ServerLevel, chunk: LevelChunk) {
        val dimensionId = dimensionId(level)
        blockEntityEpochTracker(level.server).chunkUnloaded(dimensionId, chunk.pos.x, chunk.pos.z)
        val state = synchronized(states) { states[level.server] } ?: return
        val chunks = state.levels[dimensionId] ?: return
        val coordinate = chunk.pos.x to chunk.pos.z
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

    private fun onServerStopped(server: MinecraftServer) {
        synchronized(blockEntityEpochTrackers) {
            blockEntityEpochTrackers.remove(server)?.clear()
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
            val state = ServerState(lifecycle, nativeApi, workerCount, blockEntityEpochTracker(server))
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
        val lifecycle: RuntimeLifecycle,
        val compute: NativeFfmRuntimeControl,
        workerCount: Int,
        val blockEntityLifecycleEpochs: BlockEntityLifecycleEpochTracker,
        val levels: MutableMap<String, MutableSet<Pair<Int, Int>>> = linkedMapOf(),
    ) : AutoCloseable {
        private val generations = ConcurrentHashMap<Triple<String, Int, Int>, Long>()
        private val generationSequence = AtomicLong()
        // ServerState is created by the Fabric lifecycle callback on the
        // Minecraft server thread; all commit-gate calls are marshalled there.
        val commitProtocol = OwnerThreadCommitProtocol(Thread.currentThread())
        private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
        private val threadIds = AtomicInteger()
        private val bridgeThreads = minOf(workerCount, 4).coerceAtLeast(1)
        private val executor = ThreadPoolExecutor(
            bridgeThreads,
            bridgeThreads,
            0L,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(16),
            ThreadFactory { task ->
                Thread(task, "topology-ffm-${threadIds.incrementAndGet()}").apply { isDaemon = true }
            },
            ThreadPoolExecutor.AbortPolicy(),
        )

        fun markChunkLoaded(dimension: String, x: Int, z: Int) {
            generations[Triple(dimension, x, z)] = generationSequence.incrementAndGet()
        }

        fun invalidateChunkGeneration(dimension: String, x: Int, z: Int) {
            generations.remove(Triple(dimension, x, z))
        }

        fun chunkGeneration(dimension: String, x: Int, z: Int): Long? =
            generations[Triple(dimension, x, z)]

        /** Called on the server thread by /topology status. */
        fun statusSummary(): String {
            val loadedChunkCount = levels.values.sumOf { it.size }
            val loadedDimensionCount = levels.size
            return "Topology runtime: active; native scheduler workers=$workerCount; " +
                "loaded dimensions=$loadedDimensionCount; tracked chunks=$loadedChunkCount; " +
                "bridge tasks active=${executor.activeCount}, queued=${executor.queue.size}"
        }

        fun isCurrentChunkGeneration(dimension: String, x: Int, z: Int, expected: Long): Boolean =
            !closed.get() && chunkGeneration(dimension, x, z) == expected

        fun submitChunkSummary(
            dimension: String,
            x: Int,
            z: Int,
            snapshot: IntArray,
            minY: Int,
            height: Int,
        ): CompletableFuture<List<dev.chunkover.topology.loader.NativeChunkColumnSummary>> {
            check(!closed.get()) { "Topology server runtime is closing" }
            return CompletableFuture.supplyAsync({
                check(!closed.get()) { "Topology server runtime is closing" }
                compute.summarizeChunkScheduled(
                    SERVER_WORLD_ID, dimension, x, z, snapshot, 16, 16, height, minY,
                )
            }, executor)
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            executor.shutdownNow()
            var failure: Throwable? = null
            runCatching { lifecycle.close() }.onFailure { failure = it }
            generations.clear()
            blockEntityLifecycleEpochs.clear()
            runCatching {
                if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                    error("Topology FFM submission executor did not terminate")
                }
            }.onFailure { next ->
                if (failure == null) failure = next else failure?.addSuppressed(next)
            }
            failure?.let { throw IllegalStateException("failed to close Topology server state", it) }
        }
    }

    private companion object {
        const val EXPECTED_ABI_VERSION = 4
        const val SERVER_WORLD_ID = "minecraft-server"
        const val NATIVE_LIBRARY_PROPERTY = "topology.native.library"
        const val WORKER_COUNT_PROPERTY = "topology.worker-count"

        val LOGGER: Logger = Logger.getLogger("Topology")

        /**
         * Called by the BlockEntity#setChanged mixin. This advances an
         * invalidation epoch only; it is not proof of complete data coverage.
         */
        private val blockEntityEpochTrackers: MutableMap<MinecraftServer, BlockEntityLifecycleEpochTracker> =
            IdentityHashMap()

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
        val states: MutableMap<MinecraftServer, ServerState> = IdentityHashMap()
        var nativeUnavailable: Boolean = false
    }
}
