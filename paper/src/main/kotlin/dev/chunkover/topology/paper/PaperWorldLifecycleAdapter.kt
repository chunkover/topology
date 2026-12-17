package dev.chunkover.topology.paper

import dev.chunkover.topology.loader.RuntimeLifecycle
import org.bukkit.World
import org.bukkit.event.world.ChunkLoadEvent
import org.bukkit.event.world.ChunkUnloadEvent
import java.util.UUID

/**
 * Bridges Paper world/chunk events into the platform-neutral native lifecycle.
 * All methods must be called on the Paper server thread.
 */
internal class PaperWorldLifecycleAdapter(
    private val lifecycle: RuntimeLifecycle,
    private val serverWorldId: String = "paper-server",
) {
    private data class LoadedWorld(
        val dimensionId: String,
        val chunks: MutableSet<Long> = linkedSetOf(),
        val generations: MutableMap<Long, Long> = linkedMapOf(),
    )

    private val worlds = linkedMapOf<UUID, LoadedWorld>()
    private var nextChunkGeneration = 1L
    private var closed = false

    fun worldLoaded(world: World) {
        checkOpen()
        val dimensionId = world.uid.toString()
        check(world.uid !in worlds) { "Paper world is already tracked: ${world.name}" }
        if (worlds.isEmpty()) lifecycle.worldLoaded(serverWorldId)
        lifecycle.dimensionLoaded(serverWorldId, dimensionId)
        val state = LoadedWorld(dimensionId)
        worlds[world.uid] = state
        world.loadedChunks.forEach { chunk ->
            val coordinate = key(chunk.x, chunk.z)
            lifecycle.chunkLoaded(serverWorldId, dimensionId, chunk.x, chunk.z)
            state.chunks += coordinate
            state.generations[coordinate] = allocateGeneration()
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
        state.generations.clear()
        lifecycle.dimensionUnloaded(serverWorldId, state.dimensionId)
        if (worlds.isEmpty()) lifecycle.worldUnloaded(serverWorldId)
    }

    fun chunkLoaded(event: ChunkLoadEvent) {
        checkOpen()
        val state = worlds[event.world.uid] ?: return
        val coordinate = key(event.chunk.x, event.chunk.z)
        if (state.chunks.add(coordinate)) {
            lifecycle.chunkLoaded(serverWorldId, state.dimensionId, event.chunk.x, event.chunk.z)
            state.generations[coordinate] = allocateGeneration()
        }
    }

    fun chunkUnloaded(event: ChunkUnloadEvent) {
        checkOpen()
        val state = worlds[event.world.uid] ?: return
        val coordinate = key(event.chunk.x, event.chunk.z)
        if (state.chunks.remove(coordinate)) {
            state.generations.remove(coordinate)
            lifecycle.chunkUnloaded(serverWorldId, state.dimensionId, event.chunk.x, event.chunk.z)
        }
    }

    /** Current load generation, or null when the chunk is not tracked as loaded. */
    fun chunkGeneration(world: World, chunkX: Int, chunkZ: Int): Long? {
        checkOpen()
        return worlds[world.uid]?.generations?.get(key(chunkX, chunkZ))
    }

    fun close() {
        if (closed) return
        worlds.clear()
        lifecycle.close()
        closed = true
    }

    private fun allocateGeneration(): Long {
        val generation = nextChunkGeneration
        nextChunkGeneration = Math.incrementExact(nextChunkGeneration)
        return generation
    }

    private fun checkOpen() = check(!closed) { "Paper lifecycle adapter is closed" }

    private fun key(x: Int, z: Int): Long = (x.toLong() shl 32) or (z.toLong() and 0xffff_ffffL)
}
