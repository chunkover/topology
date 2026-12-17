package dev.chunkover.topology.loader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class NativeRuntimeBridgeTest {
    private open class FakeApi(override val abiVersion: Int = 1) : NativeRuntimeApi {
        val events = mutableListOf<String>()
        override fun createRuntime(workerCount: Int): Long {
            events += "create:$workerCount"
            return 42L
        }
        override fun worldLoaded(handle: Long, worldId: String) { events += "world+:$handle:$worldId" }
        override fun dimensionLoaded(handle: Long, worldId: String, dimensionId: String) {
            events += "dimension+:$handle:$worldId/$dimensionId"
        }
        override fun chunkLoaded(handle: Long, worldId: String, dimensionId: String, chunkX: Int, chunkZ: Int) {
            events += "chunk+:$handle:$worldId/$dimensionId/$chunkX,$chunkZ"
        }
        override fun chunkUnloaded(handle: Long, worldId: String, dimensionId: String, chunkX: Int, chunkZ: Int) {
            events += "chunk-:$handle:$worldId/$dimensionId/$chunkX,$chunkZ"
        }
        override fun dimensionUnloaded(handle: Long, worldId: String, dimensionId: String) {
            events += "dimension-:$handle:$worldId/$dimensionId"
        }
        override fun worldUnloaded(handle: Long, worldId: String) { events += "world-:$handle:$worldId" }
        override fun cancel(handle: Long) { events += "cancel:$handle" }
        override fun destroyRuntime(handle: Long) { events += "destroy:$handle" }
    }

    @Test
    fun forwardsLifecycleAndDestroysNativeRuntimeAfterChildren() {
        val api = FakeApi()
        val bridge = NativeRuntimeBridge(api, workerCount = 2, expectedAbiVersion = 1)
        val lifecycle = RuntimeLifecycle(bridge)

        lifecycle.worldLoaded("world")
        lifecycle.dimensionLoaded("world", "minecraft:overworld")
        lifecycle.chunkLoaded("world", "minecraft:overworld", 1, -2)
        lifecycle.close()

        assertEquals(
            listOf(
                "create:2",
                "world+:42:world",
                "dimension+:42:world/minecraft:overworld",
                "chunk+:42:world/minecraft:overworld/1,-2",
                "chunk-:42:world/minecraft:overworld/1,-2",
                "dimension-:42:world/minecraft:overworld",
                "world-:42:world",
                "cancel:42",
                "destroy:42",
            ),
            api.events,
        )
    }

    private class CloseableFakeApi : FakeApi(), AutoCloseable {
        override fun close() {
            events += "api-close"
        }
    }

    @Test
    fun closesFfmApiAfterDestroyingRuntime() {
        val api = CloseableFakeApi()
        NativeRuntimeBridge(api, workerCount = 1, expectedAbiVersion = 1).close()

        assertEquals(
            listOf("create:1", "cancel:42", "destroy:42", "api-close"),
            api.events,
        )
    }

    @Test
    fun sharedLogicalSideBridgesDoNotCloseBindingUntilLastLease() {
        val api = CloseableFakeApi()
        val pool = SharedNativeRuntimePool { api }
        val clientLease = pool.acquire()
        val serverLease = pool.acquire()
        val clientBridge = NativeRuntimeBridge(
            clientLease.api,
            workerCount = 1,
            expectedAbiVersion = 1,
            closeApiOnClose = false,
        )
        val serverBridge = NativeRuntimeBridge(
            serverLease.api,
            workerCount = 1,
            expectedAbiVersion = 1,
            closeApiOnClose = false,
        )

        clientBridge.close()
        clientLease.close()
        assertEquals(0, api.events.count { it == "api-close" })

        serverBridge.close()
        serverLease.close()
        assertEquals(1, api.events.count { it == "api-close" })
    }

    @Test
    fun rejectsAbiMismatchBeforeCreatingRuntime() {
        val api = FakeApi(abiVersion = 2)
        assertFailsWith<IllegalArgumentException> {
            NativeRuntimeBridge(api, workerCount = 1, expectedAbiVersion = 1)
        }
        assertEquals(emptyList(), api.events)
    }

    @Test
    fun closeIsIdempotentAndRejectsFurtherLifecycleEvents() {
        val api = FakeApi()
        val bridge = NativeRuntimeBridge(api, workerCount = 1, expectedAbiVersion = 1)
        bridge.close()
        bridge.close()

        assertEquals(listOf("create:1", "cancel:42", "destroy:42"), api.events)
        assertFailsWith<IllegalStateException> { bridge.worldLoaded("late") }
    }
}
