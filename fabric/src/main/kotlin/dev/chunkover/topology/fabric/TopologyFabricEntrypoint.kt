package dev.chunkover.topology.fabric

import com.mojang.brigadier.Command
import dev.chunkover.topology.loader.NativeFfmRuntimeControl
import dev.chunkover.topology.loader.NativeRuntimeBridge
import dev.chunkover.topology.loader.RuntimeLifecycle
import net.fabricmc.api.ModInitializer
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLevelEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.chunk.LevelChunk
import java.nio.file.Path
import java.util.IdentityHashMap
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
        ServerChunkEvents.CHUNK_UNLOAD.register(::onChunkUnload)
        ServerLifecycleEvents.SERVER_STOPPED.register(::onServerStopped)
        CommandRegistrationCallback.EVENT.register { dispatcher, _, _ ->
            dispatcher.register(
                Commands.literal("topology")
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
                        val summaries = FabricChunkSnapshotAdapter.captureAndSummarize(level, chunk, state.compute)
                        val nonAirBlocks = summaries.sumOf { it.nonAirBlocks }
                        val highestBlockY = summaries.mapNotNull { it.topNonAirY }.maxOrNull()
                        val highestText = highestBlockY?.toString() ?: "none"
                        context.source.sendSuccess(
                            { Component.literal("Topology processed chunk " + chunk.pos + ": " + nonAirBlocks + " non-air blocks; highest Y=" + highestText) },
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
        val state = synchronized(states) { states[server] } ?: return
        val dimensionId = dimensionId(level)
        val chunks = state.levels.remove(dimensionId) ?: return

        // Some shutdown paths may not deliver a separate unload callback for
        // every remaining chunk. Drain our tracked coordinates before closing
        // the dimension so the native registry sees a valid parent-child order.
        var failure: Throwable? = null
        for ((x, z) in chunks.toList()) {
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
        val state = synchronized(states) { states[level.server] } ?: return
        val dimensionId = dimensionId(level)
        val chunks = state.levels[dimensionId] ?: return
        val coordinate = chunk.pos.x to chunk.pos.z
        if (chunks.add(coordinate)) {
            state.lifecycle.chunkLoaded(SERVER_WORLD_ID, dimensionId, coordinate.first, coordinate.second)
        }
    }

    private fun onChunkUnload(level: ServerLevel, chunk: LevelChunk) {
        val state = synchronized(states) { states[level.server] } ?: return
        val dimensionId = dimensionId(level)
        val chunks = state.levels[dimensionId] ?: return
        val coordinate = chunk.pos.x to chunk.pos.z
        if (chunks.remove(coordinate)) {
            state.lifecycle.chunkUnloaded(SERVER_WORLD_ID, dimensionId, coordinate.first, coordinate.second)
        }
    }

    private fun onServerStopped(server: MinecraftServer) {
        val state = synchronized(states) { states.remove(server) } ?: return
        runCatching { state.lifecycle.close() }
            .onFailure { LOGGER.log(Level.WARNING, "Failed to shut down Topology native runtime", it) }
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
            val state = ServerState(lifecycle, nativeApi)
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
        val levels: MutableMap<String, MutableSet<Pair<Int, Int>>> = linkedMapOf(),
    )

    private companion object {
        const val EXPECTED_ABI_VERSION = 4
        const val SERVER_WORLD_ID = "minecraft-server"
        const val NATIVE_LIBRARY_PROPERTY = "topology.native.library"
        const val WORKER_COUNT_PROPERTY = "topology.worker-count"

        val LOGGER: Logger = Logger.getLogger("Topology")
        val states: MutableMap<MinecraftServer, ServerState> = IdentityHashMap()
        var nativeUnavailable: Boolean = false
    }
}
