package dev.chunkover.topology.loader

/**
 * Tracks the currently active logical client level and mirrors its loaded-chunk
 * lifecycle into a side-local [RuntimeLifecycle].
 *
 * The tracker stores only dimension identifiers and chunk coordinates. It
 * never retains a Minecraft level or chunk object, and it must be called from
 * the client owner thread.
 */
public class ClientRuntimeLevelTracker(
    private val lifecycle: RuntimeLifecycle,
    private val ownerThread: Thread = Thread.currentThread(),
    private val worldIdPrefix: String = "minecraft-client",
) : AutoCloseable {
    private data class ActiveLevel(
        val worldId: String,
        val dimensionId: String,
        val chunks: MutableSet<Pair<Int, Int>> = linkedSetOf(),
    )

    private var generation = 0L
    private var active: ActiveLevel? = null
    private var closed = false

    /**
     * Replaces the active client level. Calling this for a new level in the
     * same dimension still creates a new world generation, preventing stale
     * chunk notifications from being associated with the replacement level.
     * A null dimension means the client has left the world.
     */
    public fun levelChanged(dimensionId: String?) {
        checkOwner()
        check(!closed) { "client level tracker is closed" }
        closeActiveLevel()
        if (dimensionId == null) return
        require(dimensionId.isNotBlank()) { "dimensionId must not be blank" }

        generation = incrementSaturated(generation)
        check(generation > 0L) { "client world generation exhausted" }
        val worldId = "$worldIdPrefix-$generation"
        lifecycle.worldLoaded(worldId)
        try {
            lifecycle.dimensionLoaded(worldId, dimensionId)
            active = ActiveLevel(worldId, dimensionId)
        } catch (failure: Throwable) {
            runCatching { lifecycle.worldUnloaded(worldId) }.onFailure(failure::addSuppressed)
            throw failure
        }
    }

    /** Mirrors a chunk load; duplicate notifications are harmless. */
    public fun chunkLoaded(dimensionId: String, chunkX: Int, chunkZ: Int) {
        checkOwner()
        check(!closed) { "client level tracker is closed" }
        val current = active ?: run {
            levelChanged(dimensionId)
            active ?: error("client level could not be initialized")
        }
        if (current.dimensionId != dimensionId) return
        val coordinate = chunkX to chunkZ
        if (current.chunks.add(coordinate)) {
            try {
                lifecycle.chunkLoaded(current.worldId, current.dimensionId, chunkX, chunkZ)
            } catch (failure: Throwable) {
                current.chunks.remove(coordinate)
                throw failure
            }
        }
    }

    /** Mirrors a chunk unload; late or duplicate notifications are ignored. */
    public fun chunkUnloaded(dimensionId: String, chunkX: Int, chunkZ: Int) {
        checkOwner()
        check(!closed) { "client level tracker is closed" }
        val current = active ?: return
        if (current.dimensionId != dimensionId) return
        val coordinate = chunkX to chunkZ
        if (current.chunks.remove(coordinate)) {
            lifecycle.chunkUnloaded(current.worldId, current.dimensionId, chunkX, chunkZ)
        }
    }

    /** Current native lifecycle world ID, or null while no client level is active. */
    public fun activeWorldId(): String? {
        checkOwner()
        return active?.worldId
    }

    public fun loadedChunkCount(): Int {
        checkOwner()
        return active?.chunks?.size ?: 0
    }

    override fun close() {
        checkOwner()
        if (closed) return
        var failure: Throwable? = null
        runCatching { closeActiveLevel() }.onFailure { failure = it }
        closed = true
        failure?.let { throw IllegalStateException("failed to close client level tracker", it) }
    }

    private fun closeActiveLevel() {
        val current = active ?: return
        active = null
        var failure: Throwable? = null
        for ((chunkX, chunkZ) in current.chunks.toList().asReversed()) {
            runCatching {
                lifecycle.chunkUnloaded(current.worldId, current.dimensionId, chunkX, chunkZ)
            }.onFailure { failure = accumulate(failure, it) }
        }
        current.chunks.clear()
        runCatching { lifecycle.dimensionUnloaded(current.worldId, current.dimensionId) }
            .onFailure { failure = accumulate(failure, it) }
        runCatching { lifecycle.worldUnloaded(current.worldId) }
            .onFailure { failure = accumulate(failure, it) }
        failure?.let { throw IllegalStateException("failed to unload client level ${current.worldId}", it) }
    }

    private fun checkOwner() {
        check(Thread.currentThread() === ownerThread) {
            "client level lifecycle must be updated on the client owner thread"
        }
    }

    private fun incrementSaturated(value: Long): Long =
        if (value == Long.MAX_VALUE) value else value + 1L

    private fun accumulate(previous: Throwable?, next: Throwable): Throwable {
        if (previous == null) return next
        previous.addSuppressed(next)
        return previous
    }
}
