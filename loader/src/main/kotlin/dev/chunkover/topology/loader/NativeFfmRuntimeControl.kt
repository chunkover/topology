package dev.chunkover.topology.loader

import java.nio.file.Path

/**
 * Java 25 FFM implementation of the experimental Topology ABI v4.
 *
 * Runtime, world, dimension, and chunk lifecycle calls cross the ABI using
 * opaque integer handles and signed chunk coordinates. Minecraft string IDs
 * remain on the JVM side and are mapped to native handles here.
 */
public class NativeFfmRuntimeControl(libraryPath: Path) : NativeRuntimeApi, AutoCloseable {
    private val bindings = NativeFfmBindings(libraryPath)
    private val handles = linkedSetOf<Long>()
    private val worlds = linkedMapOf<Pair<Long, String>, Long>()
    private val dimensions = linkedMapOf<Triple<Long, String, String>, Long>()
    private var closed = false

    override val abiVersion: Int
        @Synchronized get() {
            checkOpen()
            return bindings.abiVersion()
        }


    /**
     * Runs the native bounded column-summary kernel directly. Intended for
     * isolated ABI tests; live Fabric work uses the scheduler-backed operation.
     */
    @Synchronized
    public fun summarizeChunk(
        blockStateIds: IntArray,
        width: Int,
        depth: Int,
        height: Int,
        minY: Int,
    ): List<NativeChunkColumnSummary> {
        checkOpen()
        val summaries = bindings.summarizeChunk(blockStateIds, width, depth, height, minY)
        return summaries.map {
            NativeChunkColumnSummary(
                x = it.x,
                z = it.z,
                topNonAirY = if (it.hasTop) it.topY else null,
                nonAirBlocks = it.nonAirBlocks,
            )
        }
    }

    /**
     * Submits copied snapshot data to the persistent native scheduler for a
     * currently loaded chunk. The native chunk epoch/cancellation token rejects
     * work invalidated by unload while the computation is running.
     *
     * The FFM downcall is synchronous; callers must invoke it from a bounded
     * background executor, never from the Minecraft server thread.
     */
    public fun summarizeChunkScheduled(
        worldId: String,
        dimensionId: String,
        chunkX: Int,
        chunkZ: Int,
        blockStateIds: IntArray,
        width: Int,
        depth: Int,
        height: Int,
        minY: Int,
    ): List<NativeChunkColumnSummary> {
        val handles = synchronized(this) {
            checkOpen()
            val entry = dimensions.entries.singleOrNull {
                it.key.second == worldId && it.key.third == dimensionId
            } ?: error("native dimension is not loaded: $dimensionId")
            entry.key.first to entry.value
        }
        val summaries = bindings.summarizeChunkScheduled(
            handles.first,
            handles.second,
            chunkX,
            chunkZ,
            blockStateIds,
            width,
            depth,
            height,
            minY,
        )
        return summaries.map {
            NativeChunkColumnSummary(
                x = it.x,
                z = it.z,
                topNonAirY = if (it.hasTop) it.topY else null,
                nonAirBlocks = it.nonAirBlocks,
            )
        }
    }

    /**
     * Submits a bounded collection of detached chunk snapshots as one native
     * region workload. The native runtime verifies that every chunk is loaded
     * and links cancellation to every contributing chunk lifecycle.
     *
     * The synchronous FFM downcall must run on the workload coordinator's
     * background executor, never on the Minecraft owner thread.
     */
    public fun summarizeRegionScheduled(
        worldId: String,
        dimensionId: String,
        regionX: Int,
        regionZ: Int,
        chunkCoordinates: IntArray,
        blockStateIds: IntArray,
        width: Int,
        depth: Int,
        height: Int,
        minY: Int,
    ): List<NativeRegionColumnSummary> {
        val handles = synchronized(this) {
            checkOpen()
            val entry = dimensions.entries.singleOrNull {
                it.key.second == worldId && it.key.third == dimensionId
            } ?: error("native dimension is not loaded: $dimensionId")
            entry.key.first to entry.value
        }
        return bindings.summarizeRegionScheduled(
            handles.first,
            handles.second,
            regionX,
            regionZ,
            chunkCoordinates,
            blockStateIds,
            width,
            depth,
            height,
            minY,
        ).map {
            NativeRegionColumnSummary(
                chunkX = it.chunkX,
                chunkZ = it.chunkZ,
                x = it.x,
                z = it.z,
                topNonAirY = it.topNonAirY,
                nonAirBlocks = it.nonAirBlocks,
            )
        }
    }

    @Synchronized
    override fun createRuntime(workerCount: Int): Long {
        checkOpen()
        require(workerCount > 0) { "workerCount must be positive" }
        val encoded = bindings.createRuntime(workerCount)
        val status = (encoded ushr 56).toInt()
        val handle = encoded and HANDLE_MASK
        checkStatus("create", status)
        check(handle != 0L) { "native ABI returned success with a zero runtime handle" }
        check(handles.add(handle)) { "native ABI returned a duplicate runtime handle" }
        return handle
    }

    @Synchronized
    override fun worldLoaded(handle: Long, worldId: String) {
        checkOwned(handle)
        require(worldId.isNotBlank())
        val key = handle to worldId
        require(key !in worlds) { "world is already loaded: $worldId" }
        worlds[key] = decodeHandle("world create", bindings.createWorld(handle))
    }

    @Synchronized
    override fun dimensionLoaded(handle: Long, worldId: String, dimensionId: String) {
        checkOwned(handle)
        require(dimensionId.isNotBlank())
        val world = worlds[handle to worldId] ?: error("world is not loaded: $worldId")
        val key = Triple(handle, worldId, dimensionId)
        require(key !in dimensions) { "dimension is already loaded: $dimensionId" }
        dimensions[key] = decodeHandle("dimension create", bindings.createDimension(handle, world))
    }

    @Synchronized
    override fun chunkLoaded(handle: Long, worldId: String, dimensionId: String, chunkX: Int, chunkZ: Int) {
        checkOwned(handle)
        val dimension = dimensions[Triple(handle, worldId, dimensionId)] ?: error("dimension is not loaded: $dimensionId")
        checkStatus("chunk load", bindings.loadChunk(handle, dimension, chunkX, chunkZ))
    }

    @Synchronized
    override fun chunkUnloaded(handle: Long, worldId: String, dimensionId: String, chunkX: Int, chunkZ: Int) {
        checkOwned(handle)
        val dimension = dimensions[Triple(handle, worldId, dimensionId)] ?: error("dimension is not loaded: $dimensionId")
        checkStatus("chunk unload", bindings.unloadChunk(handle, dimension, chunkX, chunkZ))
    }

    @Synchronized
    override fun dimensionUnloaded(handle: Long, worldId: String, dimensionId: String) {
        checkOwned(handle)
        val key = Triple(handle, worldId, dimensionId)
        val dimension = dimensions[key] ?: error("dimension is not loaded: $dimensionId")
        val world = worlds[handle to worldId] ?: error("world is not loaded: $worldId")
        checkStatus("dimension destroy", bindings.destroyDimension(handle, world, dimension))
        dimensions.remove(key)
    }

    @Synchronized
    override fun worldUnloaded(handle: Long, worldId: String) {
        checkOwned(handle)
        require(dimensions.keys.none { it.first == handle && it.second == worldId }) {
            "world still has loaded dimensions: $worldId"
        }
        val world = worlds[handle to worldId] ?: error("world is not loaded: $worldId")
        checkStatus("world destroy", bindings.destroyWorld(handle, world))
        worlds.remove(handle to worldId)
    }

    private fun decodeHandle(operation: String, encoded: Long): Long {
        val status = (encoded ushr 56).toInt()
        val handle = encoded and HANDLE_MASK
        checkStatus(operation, status)
        check(handle != 0L) { "native ABI returned success with a zero $operation handle" }
        return handle
    }

    @Synchronized
    override fun cancel(handle: Long) {
        checkOwned(handle)
        checkStatus("cancel", bindings.cancel(handle))
    }

    @Synchronized
    override fun destroyRuntime(handle: Long) {
        checkOwned(handle)
        checkStatus("destroy", bindings.destroy(handle))
        handles.remove(handle)
        worlds.keys.removeIf { it.first == handle }
        dimensions.keys.removeIf { it.first == handle }
    }

    /**
     * Cancels and destroys every runtime owned by this binding before closing
     * the shared FFM arena (and therefore the native library lookup lifetime).
     */
    @Synchronized
    override fun close() {
        if (closed) return
        var failure: Throwable? = null
        for (handle in handles.toList()) {
            runCatching { checkStatus("cancel during close", bindings.cancel(handle)) }
                .onFailure { failure = accumulate(failure, it) }
            runCatching {
                val status = bindings.destroy(handle)
                checkStatus("destroy during close", status)
                handles.remove(handle)
                worlds.keys.removeIf { it.first == handle }
                dimensions.keys.removeIf { it.first == handle }
            }.onFailure { failure = accumulate(failure, it) }
        }
        if (handles.isEmpty()) {
            runCatching {
                bindings.close()
                closed = true
            }.onFailure { failure = accumulate(failure, it) }
        }
        failure?.let { throw IllegalStateException("failed to close FFM native runtime control", it) }
        check(closed) { "native runtimes remain registered; refusing to unload the library" }
    }

    private fun checkOwned(handle: Long) {
        checkOpen()
        require(handle in handles) { "runtime handle is not owned by this FFM binding: $handle" }
    }

    private fun checkOpen() {
        check(!closed) { "FFM native runtime control is closed" }
    }

    private fun checkStatus(operation: String, status: Int) {
        if (status != STATUS_OK) throw NativeRuntimeStatusException(operation, status)
    }

    private fun accumulate(previous: Throwable?, next: Throwable): Throwable {
        if (previous == null) return next
        previous.addSuppressed(next)
        return previous
    }

    private companion object {
        const val HANDLE_MASK: Long = 0x00ff_ffff_ffff_ffffL
        const val STATUS_OK: Int = 0
    }
}

/** One native region column summary, keyed by its signed chunk coordinates. */
public data class NativeRegionColumnSummary(
    public val chunkX: Int,
    public val chunkZ: Int,
    public val x: Int,
    public val z: Int,
    public val topNonAirY: Int?,
    public val nonAirBlocks: Long,
)

/** A stable ABI status returned by a native control operation. */
public data class NativeChunkColumnSummary(
    public val x: Int,
    public val z: Int,
    public val topNonAirY: Int?,
    public val nonAirBlocks: Long,
)

public class NativeRuntimeStatusException(
    public val operation: String,
    public val status: Int,
) : IllegalStateException("Topology native $operation failed with ABI status $status")
