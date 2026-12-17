package dev.chunkover.topology.loader

/**
 * Process-scoped owner for one native library binding shared by logical sides.
 *
 * Each logical side receives a lease and creates its own native runtime handle
 * through that lease's API. Releasing one side never closes the binding while
 * another side still owns a lease. The underlying binding is closed only after
 * the final lease is released.
 *
 * This class does not share runtime handles, world state, workload registries,
 * or authority between sides.
 */
public class SharedNativeRuntimePool(
    private val factory: () -> NativeRuntimeApi,
) {
    private var api: NativeRuntimeApi? = null
    private var leases: Int = 0

    @Synchronized
    public fun acquire(): Lease {
        val shared = api ?: factory().also { api = it }
        leases += 1
        return Lease(this, shared)
    }

    @Synchronized
    public fun activeLeases(): Int = leases

    @Synchronized
    private fun release(expected: NativeRuntimeApi) {
        check(leases > 0) { "native runtime pool lease underflow" }
        check(api === expected) { "native runtime pool lease belongs to a replaced API" }
        leases -= 1
        if (leases == 0) {
            // If close fails (for example, a native handle is still alive),
            // retain the API reference so a later cleanup can safely retry.
            (expected as? AutoCloseable)?.close()
            api = null
        }
    }

    public class Lease internal constructor(
        private val pool: SharedNativeRuntimePool,
        public val api: NativeRuntimeApi,
    ) : AutoCloseable {
        private var closed = false

        @Synchronized
        override fun close() {
            if (closed) return
            pool.release(api)
            closed = true
        }
    }
}
