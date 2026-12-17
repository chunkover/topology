package dev.chunkover.topology.fabric

import dev.chunkover.topology.loader.ChunkRevisionComponent
import dev.chunkover.topology.loader.ChunkSnapshotRevision
import dev.chunkover.topology.loader.CompositeChunkRevision
import dev.chunkover.topology.loader.WorkloadCapture
import dev.chunkover.topology.loader.WorkloadComputer
import dev.chunkover.topology.loader.WorkloadDefinition
import dev.chunkover.topology.loader.WorkloadDescriptor
import dev.chunkover.topology.loader.WorkloadDeterminism
import dev.chunkover.topology.loader.WorkloadExecutionDomain
import dev.chunkover.topology.loader.WorkloadRegistry
import dev.chunkover.topology.loader.WorkloadSnapshotProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TopologyClientWorkloadRegistryTest {
    private fun definition(
        id: String,
        domain: WorkloadExecutionDomain,
    ) = WorkloadDefinition(
        descriptor = WorkloadDescriptor(
            id = id,
            requiredRevisionComponents = setOf(ChunkRevisionComponent.BLOCK_STATES),
            determinism = WorkloadDeterminism.BITWISE,
            executionDomain = domain,
        ),
        snapshotProvider = WorkloadSnapshotProvider<Unit, String> {
            WorkloadCapture(
                "detached",
                CompositeChunkRevision.of(ChunkSnapshotRevision(1, intArrayOf(0))),
            )
        },
        computer = WorkloadComputer<String, String> { it },
    )

    @Test
    fun acceptsOnlyClientLocalDefinitions() {
        val delegate = WorkloadRegistry()
        val registry = TopologyClientWorkloadRegistry(delegate)

        registry.register(definition("example.client", WorkloadExecutionDomain.CLIENT_LOCAL))
        assertEquals(listOf("example.client"), registry.snapshot().map { it.id })

        assertFailsWith<IllegalArgumentException> {
            registry.register(definition("example.server", WorkloadExecutionDomain.SERVER_AUTHORITATIVE))
        }
        assertEquals(listOf("example.client"), registry.snapshot().map { it.id })
        delegate.close()
    }

    @Test
    fun clientRegistrationCallbacksAreIsolatedAndRemovable() {
        val delegate = WorkloadRegistry()
        val registry = TopologyClientWorkloadRegistry(delegate)
        var invocations = 0
        val callback = TopologyClientWorkloadRegistrationCallback {
            invocations++
            it.register(definition("example.client-callback", WorkloadExecutionDomain.CLIENT_LOCAL))
        }
        val registration = TopologyClientWorkloadEvents.register(callback)

        try {
            TopologyClientWorkloadEvents.registerInto(registry) { throw AssertionError(it) }
            assertEquals(1, invocations)
            assertEquals(listOf("example.client-callback"), registry.snapshot().map { it.id })
        } finally {
            registration.close()
            delegate.close()
        }
    }
}
