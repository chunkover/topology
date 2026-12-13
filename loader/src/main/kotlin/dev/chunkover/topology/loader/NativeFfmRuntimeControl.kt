package dev.chunkover.topology.loader

import java.nio.file.Path

/**
 * Java 25 FFM implementation of the scalar Topology native control ABI.
 *
 * This intentionally implements only create/cancel/destroy. It does not claim
 * to forward Minecraft lifecycle events; those require a future Rust ABI
 * extension with explicit world/dimension/chunk lifecycle semantics.
 */
public class NativeFfmRuntimeControl(libraryPath: Path) : NativeRuntimeControlApi, AutoCloseable {
    private val bindings = NativeFfmBindings(libraryPath)
    private val handles = linkedSetOf<Long>()
    private var closed = false

    override val abiVersion: Int
        @Synchronized get() {
            checkOpen()
            return bindings.abiVersion()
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
    override fun cancel(handle: Long) {
        checkOwned(handle)
        checkStatus("cancel", bindings.cancel(handle))
    }

    @Synchronized
    override fun destroyRuntime(handle: Long) {
        checkOwned(handle)
        checkStatus("destroy", bindings.destroy(handle))
        handles.remove(handle)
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
            }.onFailure { failure = accumulate(failure, it) }
        }
        if (handles.isEmpty()) {
            runCatching { bindings.close() }
                .onFailure { failure = accumulate(failure, it) }
            if (handles.isEmpty() && failure !is IllegalStateException) closed = true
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

/** A stable ABI status returned by a native control operation. */
public class NativeRuntimeStatusException(
    public val operation: String,
    public val status: Int,
) : IllegalStateException("Topology native $operation failed with ABI status $status")
