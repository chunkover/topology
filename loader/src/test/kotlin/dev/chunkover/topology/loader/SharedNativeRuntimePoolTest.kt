package dev.chunkover.topology.loader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class SharedNativeRuntimePoolTest {
    @Test
    fun keepsBindingAliveUntilLastLogicalSideReleasesItsLease() {
        val created = mutableListOf<FakeNativeRuntimeApi>()
        val pool = SharedNativeRuntimePool {
            FakeNativeRuntimeApi().also { created.add(it) }
        }

        val client = pool.acquire()
        val server = pool.acquire()
        assertSame(client.api, server.api)
        assertEquals(2, pool.activeLeases())
        assertEquals(0, created.single().closeCount)

        server.close()
        assertEquals(1, pool.activeLeases())
        assertEquals(0, created.single().closeCount)

        client.close()
        assertEquals(0, pool.activeLeases())
        assertEquals(1, created.single().closeCount)

        val nextProcessBinding = pool.acquire()
        assertEquals(2, created.size)
        nextProcessBinding.close()
        assertEquals(1, created.last().closeCount)
    }

    @Test
    fun leaseCloseIsIdempotent() {
        val api = FakeNativeRuntimeApi()
        val pool = SharedNativeRuntimePool { api }
        val lease = pool.acquire()

        lease.close()
        lease.close()

        assertEquals(0, pool.activeLeases())
        assertEquals(1, api.closeCount)
    }

    private class FakeNativeRuntimeApi : NativeRuntimeApi, AutoCloseable {
        var closeCount: Int = 0
            private set
        private var nextHandle = 1L

        override val abiVersion: Int = 5
        override fun createRuntime(workerCount: Int): Long {
            require(workerCount > 0)
            return nextHandle++
        }
        override fun cancel(handle: Long) = Unit
        override fun destroyRuntime(handle: Long) = Unit
        override fun worldLoaded(handle: Long, worldId: String) = Unit
        override fun dimensionLoaded(handle: Long, worldId: String, dimensionId: String) = Unit
        override fun chunkLoaded(handle: Long, worldId: String, dimensionId: String, chunkX: Int, chunkZ: Int) = Unit
        override fun chunkUnloaded(handle: Long, worldId: String, dimensionId: String, chunkX: Int, chunkZ: Int) = Unit
        override fun dimensionUnloaded(handle: Long, worldId: String, dimensionId: String) = Unit
        override fun worldUnloaded(handle: Long, worldId: String) = Unit
        override fun close() {
            closeCount += 1
        }
    }
}
