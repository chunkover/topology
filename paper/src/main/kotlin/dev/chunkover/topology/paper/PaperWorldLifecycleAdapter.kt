package dev.chunkover.topology.paper

import dev.chunkover.topology.loader.RuntimeLifecycle
import org.bukkit.World
import org.bukkit.event.world.ChunkLoadEvent
import org.bukkit.event.world.ChunkUnloadEvent
import java.util.UUID

/**
 * Bridges Paper world/chunk events into the platform-neutral native lifecycle.
 *
 * All methods must be called on the Paper server thread. The adapter retains
 * only Bukkit references locally; the runtime receives stable IDs and integer
 * coordinates, never Bukkit objects.
 */
internal class PaperWorldLifecycleAdapter(
    private val lifecycle: RuntimeLifecycle,
    private val serverWorldId: String = "paper-server",
) {
    private data class LoadedWorld(
        val dimensionId: String,
        val chunks: MutableSet<Long> = linkedSetOf(),
    )

    private val worlds = linkedMapOf<UUID, LoadedWorld>()
    private var closed = false

    fun worldLoaded(world: World) {
        checkOpen()
        val dimensionId = world.uid.toString()
        check(world.uid !in worlds) { "Paper world is already tracked: ${world.name}" }
        lifecycle.worldLoaded(serverWorldId)
        // A server may host multiple Bukkit worlds. The runtime models each
        // loaded world as a distinct dimension beneath one Paper server world.
        if (worlds.isNotEmpty()) {
            // The server root is already present; only add the new dimension.
        }
        lifecycle.dimensionLoaded(serverWorldId, dimensionId)
        val state = LoadedWorld(dimensionId)
        worlds[world.uid] = state
        world.loadedChunks.forEach { chunk ->
            lifecycle.chunkLoaded(serverWorldId, dimensionId, chunk.x, chunk.z)
            state.chunks += key(chunk.x, chunk.z)
        }
    }

    fun worldUnloaded(world: World) {
        checkOpen()
        val state = worlds.remove(world.uid) ?: return
        state.chunks.toList().forEach { encoded ->
            val x = (encoded shr 32).toInt()
            val z = encoded.toInt()
            lifecycle.chunkUnloaded(serverWorldId, state.dimensionId, x, z)
        }
        state.chunks.clear()
        lifecycle.dimensionUnloaded(serverWorldId, state.dimensionId)
        if (worlds.isEmpty()) lifecycle.worldUnloaded(serverWorldId)
    }

    fun chunkLoaded(event: ChunkLoadEvent) {
        checkOpen()
        val state = worlds[event.world.uid] ?: return
        val coordinate = key(event.chunk.x, event.chunk.z)
        if (state.chunks.add(coordinate)) {
            lifecycle.chunkLoaded(serverWorldId, state.dimensionId, event.chunk.x, event.chunk.z)
        }
    }

    fun chunkUnloaded(event: ChunkUnloadEvent) {
        checkOpen()
        val state = worlds[event.world.uid] ?: return
        val coordinate = key(event.chunk.x, event.chunk.z)
        if (state.chunks.remove(coordinate)) {
            lifecycle.chunkUnloaded(serverWorldId, state.dimensionId, event.chunk.x, event.chunk.z)
        }
    }

    fun close() {
        if (closed) return
        // RuntimeLifecycle drains every remaining chunk/dimension/world in
        // reverse order and then closes the native bridge.
        worlds.clear()
        lifecycle.close()
        closed = true
    }

    private fun checkOpen() = check(!closed) { "Paper lifecycle adapter is closed" }

    private fun key(x: Int, z: Int): Long = (x.toLong() shl 32) or (z.toLong() and 0xffff_ffffL)
}
