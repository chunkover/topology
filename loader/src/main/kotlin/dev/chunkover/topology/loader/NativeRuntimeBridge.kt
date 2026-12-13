package dev.chunkover.topology.loader

/**
 * Injectable lifecycle-capable API used by the JVM lifecycle coordinator.
 *
 * Tests use a fake implementation. The current production FFM implementation
 * deliberately exposes only NativeRuntimeControlApi because Rust's v1 ABI
 * does not yet define world/dimension/chunk lifecycle operations.
 */
public interface NativeRuntimeControlApi {
    public val abiVersion: Int
    public fun createRuntime(workerCount: Int): Long
    public fun cancel(handle: Long)
    public fun destroyRuntime(handle: Long)
}

/**
 * Lifecycle-capable API used by the coordinator. The current scalar ABI only
 * implements NativeRuntimeControlApi; world/dimension/chunk ABI operations
 * will be added only when their Rust-side lifecycle semantics are implemented.
 */
public interface NativeRuntimeApi : NativeRuntimeControlApi {
    public fun worldLoaded(handle: Long, worldId: String)
    public fun dimensionLoaded(handle: Long, worldId: String, dimensionId: String)
    public fun chunkLoaded(handle: Long, worldId: String, dimensionId: String, chunkX: Int, chunkZ: Int)
    public fun chunkUnloaded(handle: Long, worldId: String, dimensionId: String, chunkX: Int, chunkZ: Int)
    public fun dimensionUnloaded(handle: Long, worldId: String, dimensionId: String)
    public fun worldUnloaded(handle: Long, worldId: String)
}

public class NativeRuntimeBridge(
    private val api: NativeRuntimeApi,
    workerCount: Int,
    expectedAbiVersion: Int,
) : RuntimeBridge {
    private val handle: Long
    private var closed: Boolean = false

    init {
        require(workerCount > 0) { "workerCount must be positive" }
        require(api.abiVersion == expectedAbiVersion) {
            "Topology native ABI mismatch: expected $expectedAbiVersion, found ${api.abiVersion}"
        }
        handle = api.createRuntime(workerCount)
        check(handle != 0L) { "native runtime returned an invalid handle" }
    }

    override fun worldLoaded(worldId: String) {
        checkOpen()
        api.worldLoaded(handle, worldId)
    }

    override fun dimensionLoaded(worldId: String, dimensionId: String) {
        checkOpen()
        api.dimensionLoaded(handle, worldId, dimensionId)
    }

    override fun chunkLoaded(worldId: String, dimensionId: String, chunkX: Int, chunkZ: Int) {
        checkOpen()
        api.chunkLoaded(handle, worldId, dimensionId, chunkX, chunkZ)
    }

    override fun chunkUnloaded(worldId: String, dimensionId: String, chunkX: Int, chunkZ: Int) {
        checkOpen()
        api.chunkUnloaded(handle, worldId, dimensionId, chunkX, chunkZ)
    }

    override fun dimensionUnloaded(worldId: String, dimensionId: String) {
        checkOpen()
        api.dimensionUnloaded(handle, worldId, dimensionId)
    }

    override fun worldUnloaded(worldId: String) {
        checkOpen()
        api.worldUnloaded(handle, worldId)
    }

    override fun close() {
        if (closed) return
        var failure: Throwable? = null
        runCatching { api.cancel(handle) }.onFailure { failure = it }
        runCatching { api.destroyRuntime(handle) }.onFailure {
            if (failure == null) failure = it else failure?.addSuppressed(it)
        }
        closed = true
        failure?.let { throw IllegalStateException("failed to close native Topology runtime", it) }
    }

    private fun checkOpen() {
        check(!closed) { "native Topology runtime is closed" }
    }
}
