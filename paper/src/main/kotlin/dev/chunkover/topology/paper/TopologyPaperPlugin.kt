package dev.chunkover.topology.paper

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
import java.nio.file.Files
import java.nio.file.Path
import java.util.logging.Level

/**
 * Paper-specific server adapter.
 *
 * Native artifact resolution is intentionally explicit for this first
 * integration milestone: configure -Dtopology.native.library=<absolute path>.
 * This avoids downloading an unverified artifact or querying a distribution
 * API at runtime. The release-manifest resolver will be shared with Fabric
 * before end-user Paper distribution is advertised.
 */
public class TopologyPaperPlugin : JavaPlugin(), Listener {
    private var worldLifecycle: PaperWorldLifecycleAdapter? = null

    override fun onEnable() {
        if (!Files.isRegularFile(nativeLibraryPath())) {
            logger.severe(
                "Topology native runtime is unavailable. Set -Dtopology.native.library " +
                    "to the verified native ABI library path; disabling plugin.",
            )
            server.pluginManager.disablePlugin(this)
            return
        }

        try {
            val api = NativeFfmRuntimeControl(nativeLibraryPath())
            val workerCount = System.getProperty("topology.worker-count")
                ?.toIntOrNull()
                ?.coerceIn(1, Runtime.getRuntime().availableProcessors().coerceAtLeast(1))
                ?: Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            val bridge = NativeRuntimeBridge(
                api = api,
                workerCount = workerCount,
                expectedAbiVersion = EXPECTED_ABI_VERSION,
            )
            val lifecycle = RuntimeLifecycle(bridge)
            val adapter = PaperWorldLifecycleAdapter(lifecycle)
            worldLifecycle = adapter

            server.pluginManager.registerEvents(this, this)
            server.worlds.forEach(adapter::worldLoaded)
            logger.info(
                "Topology Paper adapter initialized (ABI $EXPECTED_ABI_VERSION, " +
                    "$workerCount native workers, ${server.worlds.size} worlds).",
            )
        } catch (failure: Throwable) {
            logger.log(Level.SEVERE, "Topology failed to initialize its Paper runtime; disabling plugin.", failure)
            runCatching { worldLifecycle?.close() }
                .onFailure { logger.log(Level.SEVERE, "Topology cleanup after failed initialization also failed.", it) }
            worldLifecycle = null
            server.pluginManager.disablePlugin(this)
        }
    }

    override fun onDisable() {
        val adapter = worldLifecycle ?: return
        worldLifecycle = null
        runCatching { adapter.close() }
            .onFailure { logger.log(Level.SEVERE, "Topology Paper runtime shutdown failed.", it) }
    }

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

    private fun nativeLibraryPath(): Path {
        val configured = System.getProperty(NATIVE_LIBRARY_PROPERTY)
            ?.takeIf(String::isNotBlank)
            ?: config.getString("native-library")?.takeIf(String::isNotBlank)
            ?: throw IllegalStateException(
                "Set -D$NATIVE_LIBRARY_PROPERTY=<absolute path> or plugins/Topology/config.yml native-library.",
            )
        return Path.of(configured).toAbsolutePath().normalize()
    }

    private companion object {
        const val EXPECTED_ABI_VERSION = 5
        const val NATIVE_LIBRARY_PROPERTY = "topology.native.library"
    }
}
