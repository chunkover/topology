package dev.chunkover.topology.paper

import dev.chunkover.topology.loader.NativeArtifactResolver
import dev.chunkover.topology.loader.NativeFfmRuntimeControl
import dev.chunkover.topology.loader.NativeRuntimeBridge
import dev.chunkover.topology.loader.RuntimeLifecycle
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.world.ChunkLoadEvent
import org.bukkit.event.world.ChunkUnloadEvent
import org.bukkit.event.world.WorldLoadEvent
import org.bukkit.event.world.WorldUnloadEvent
import org.bukkit.plugin.java.JavaPlugin
import java.util.logging.Level

/**
 * Paper-specific server adapter using the shared, SHA-512-verified native
 * artifact resolver. It never queries Modrinth's API at runtime.
 */
public class TopologyPaperPlugin : JavaPlugin(), Listener {
    private var worldLifecycle: PaperWorldLifecycleAdapter? = null
    private var workloads: TopologyPaperWorkloads? = null

    override fun onEnable() {
        try {
            saveDefaultConfig()
            val libraryPath = NativeArtifactResolver.resolve(
                cacheRoot = dataFolder.toPath().resolve("native"),
                expectedAbiVersion = EXPECTED_ABI_VERSION,
                overrideProperty = NATIVE_LIBRARY_PROPERTY,
                overridePath = config.getString("native-library"),
            )
            val api = NativeFfmRuntimeControl(libraryPath)
            val maximumWorkers = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            val workerCount = System.getProperty("topology.worker-count")
                ?.toIntOrNull()
                ?.coerceIn(1, maximumWorkers)
                ?: maximumWorkers
            val bridge = NativeRuntimeBridge(
                api = api,
                workerCount = workerCount,
                expectedAbiVersion = EXPECTED_ABI_VERSION,
            )
            val lifecycle = RuntimeLifecycle(bridge)
            val adapter = PaperWorldLifecycleAdapter(lifecycle)
            worldLifecycle = adapter
            workloads = TopologyPaperWorkloads(this, api, workerCount, adapter)

            server.pluginManager.registerEvents(this, this)
            server.worlds.forEach(adapter::worldLoaded)
            logger.info(
                "Topology Paper adapter initialized (ABI $EXPECTED_ABI_VERSION, " +
                    "$workerCount native workers, ${server.worlds.size} worlds).",
            )
        } catch (failure: Throwable) {
            logger.log(Level.SEVERE, "Topology failed to initialize its Paper runtime; disabling plugin.", failure)
            runCatching { workloads?.close() }
                .onFailure { logger.log(Level.SEVERE, "Topology workload cleanup after failed initialization also failed.", it) }
            workloads = null
            runCatching { worldLifecycle?.close() }
                .onFailure { logger.log(Level.SEVERE, "Topology cleanup after failed initialization also failed.", it) }
            worldLifecycle = null
            server.pluginManager.disablePlugin(this)
        }
    }

    override fun onDisable() {
        val workloadRuntime = workloads
        workloads = null
        runCatching { workloadRuntime?.close() }
            .onFailure { logger.log(Level.SEVERE, "Topology Paper workload shutdown failed.", it) }
        val adapter = worldLifecycle
        worldLifecycle = null
        runCatching { adapter?.close() }
            .onFailure { logger.log(Level.SEVERE, "Topology Paper runtime shutdown failed.", it) }
    }

    /** Returns the opt-in Paper workload API after native initialization. */
    public fun workloads(): TopologyPaperWorkloads =
        checkNotNull(workloads) { "Topology Paper workload runtime is not initialized" }

    @EventHandler
    public fun onWorldLoad(event: WorldLoadEvent) {
        worldLifecycle?.worldLoaded(event.world)
    }

    @EventHandler
    public fun onWorldUnload(event: WorldUnloadEvent) {
        worldLifecycle?.worldUnloaded(event.world)
    }

    @EventHandler
    public fun onChunkLoad(event: ChunkLoadEvent) {
        worldLifecycle?.chunkLoaded(event)
    }

    @EventHandler
    public fun onChunkUnload(event: ChunkUnloadEvent) {
        worldLifecycle?.chunkUnloaded(event)
    }

    private companion object {
        const val EXPECTED_ABI_VERSION = 5
        const val NATIVE_LIBRARY_PROPERTY = "topology.native.library"
    }
}
