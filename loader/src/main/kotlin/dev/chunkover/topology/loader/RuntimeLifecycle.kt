package dev.chunkover.topology.loader

/**
 * Boundary between Minecraft-facing lifecycle hooks and the native runtime.
 *
 * Implementations must not retain Minecraft objects. Events carry stable
 * identifiers and coordinates only; native work must resolve data through a
 * separately validated adapter rather than treating these notifications as
 * permission to mutate game state.
 */
public interface RuntimeBridge : AutoCloseable {
    public fun worldLoaded(worldId: String)
    public fun dimensionLoaded(worldId: String, dimensionId: String)
    public fun chunkLoaded(worldId: String, dimensionId: String, chunkX: Int, chunkZ: Int)
    public fun chunkUnloaded(worldId: String, dimensionId: String, chunkX: Int, chunkZ: Int)
    public fun dimensionUnloaded(worldId: String, dimensionId: String)
    public fun worldUnloaded(worldId: String)
}

/**
 * Validates and forwards lifecycle events in parent-before-child order.
 *
 * This coordinator is deliberately independent of Minecraft classes so that
 * version-specific adapters can be tested without launching the game.
 */
public class RuntimeLifecycle(private val bridge: RuntimeBridge) : AutoCloseable {
    private data class WorldState(
        val dimensions: MutableMap<String, MutableSet<Pair<Int, Int>>> = linkedMapOf(),
    )

    private val worlds = linkedMapOf<String, WorldState>()
    private var closed: Boolean = false

    @Synchronized
    public fun worldLoaded(worldId: String) {
        checkOpen()
        require(worldId.isNotBlank()) { "worldId must not be blank" }
        require(worldId !in worlds) { "world is already loaded: $worldId" }
        bridge.worldLoaded(worldId)
        worlds[worldId] = WorldState()
    }

    @Synchronized
    public fun dimensionLoaded(worldId: String, dimensionId: String) {
        checkOpen()
        val world = requireWorld(worldId)
        require(dimensionId.isNotBlank()) { "dimensionId must not be blank" }
        require(dimensionId !in world.dimensions) { "dimension is already loaded: $dimensionId" }
        bridge.dimensionLoaded(worldId, dimensionId)
        world.dimensions[dimensionId] = linkedSetOf()
    }

    @Synchronized
    public fun chunkLoaded(worldId: String, dimensionId: String, chunkX: Int, chunkZ: Int) {
        checkOpen()
        val chunks = requireDimension(worldId, dimensionId)
        val coordinate = chunkX to chunkZ
        require(coordinate !in chunks) { "chunk is already loaded: $chunkX,$chunkZ" }
        bridge.chunkLoaded(worldId, dimensionId, chunkX, chunkZ)
        chunks.add(coordinate)
    }

    @Synchronized
    public fun chunkUnloaded(worldId: String, dimensionId: String, chunkX: Int, chunkZ: Int) {
        checkOpen()
        val chunks = requireDimension(worldId, dimensionId)
        val coordinate = chunkX to chunkZ
        require(coordinate in chunks) { "chunk is not loaded: $chunkX,$chunkZ" }
        bridge.chunkUnloaded(worldId, dimensionId, chunkX, chunkZ)
        chunks.remove(coordinate)
    }

    @Synchronized
    public fun dimensionUnloaded(worldId: String, dimensionId: String) {
        checkOpen()
        val world = requireWorld(worldId)
        val chunks = world.dimensions[dimensionId]
            ?: error("dimension is not loaded: $dimensionId")
        require(chunks.isEmpty()) { "dimension still has loaded chunks: $dimensionId" }
        bridge.dimensionUnloaded(worldId, dimensionId)
        world.dimensions.remove(dimensionId)
    }

    @Synchronized
    public fun worldUnloaded(worldId: String) {
        checkOpen()
        val world = requireWorld(worldId)
        require(world.dimensions.isEmpty()) { "world still has loaded dimensions: $worldId" }
        bridge.worldUnloaded(worldId)
        worlds.remove(worldId)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        var failure: Throwable? = null
        for ((worldId, world) in worlds.toList().asReversed()) {
            for ((dimensionId, chunks) in world.dimensions.toList().asReversed()) {
                for ((chunkX, chunkZ) in chunks.toList().asReversed()) {
                    runCatching { bridge.chunkUnloaded(worldId, dimensionId, chunkX, chunkZ) }
                        .onFailure { failure = accumulate(failure, it) }
                }
                runCatching { bridge.dimensionUnloaded(worldId, dimensionId) }
                    .onFailure { failure = accumulate(failure, it) }
            }
            runCatching { bridge.worldUnloaded(worldId) }
                .onFailure { failure = accumulate(failure, it) }
        }
        worlds.clear()
        runCatching { bridge.close() }.onFailure { failure = accumulate(failure, it) }
        closed = true
        failure?.let { throw IllegalStateException("failed to close Topology runtime cleanly", it) }
    }

    private fun requireWorld(worldId: String): WorldState =
        worlds[worldId] ?: error("world is not loaded: $worldId")

    private fun requireDimension(worldId: String, dimensionId: String): MutableSet<Pair<Int, Int>> =
        requireWorld(worldId).dimensions[dimensionId]
            ?: error("dimension is not loaded: $dimensionId")

    private fun checkOpen() {
        check(!closed) { "Topology runtime lifecycle is closed" }
    }

    private fun accumulate(previous: Throwable?, next: Throwable): Throwable {
        if (previous == null) return next
        previous.addSuppressed(next)
        return previous
    }
}
