package dev.chunkover.topology.fabric

import dev.chunkover.topology.loader.ChunkRevisionComponent
import dev.chunkover.topology.loader.WorkloadDeterminism
import dev.chunkover.topology.loader.WorkloadDescriptor
import dev.chunkover.topology.loader.WorkloadRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TopologyWorkloadEventsTest {
    @Test
    fun invokesRegisteredCallbacksForEachServerRegistry() {
        val callback = TopologyWorkloadRegistrationCallback { registry ->
            registry.register(
                WorkloadDescriptor(
                    id = "example.mod-workload",
                    requiredRevisionComponents = setOf(ChunkRevisionComponent.BLOCK_STATES),
                    determinism = WorkloadDeterminism.BITWISE,
                ),
            )
        }
        val failures = mutableListOf<Throwable>()
        val first = WorkloadRegistry()
        val second = WorkloadRegistry()

        TopologyWorkloadEvents.register(callback).use {
            TopologyWorkloadEvents.registerInto(first) { failures.add(it); Unit }
            TopologyWorkloadEvents.registerInto(second) { failures.add(it); Unit }
        }

        assertTrue(failures.isEmpty())
        assertEquals(listOf("example.mod-workload"), first.snapshot().map { it.id })
        assertEquals(listOf("example.mod-workload"), second.snapshot().map { it.id })

        val afterRemoval = WorkloadRegistry()
        TopologyWorkloadEvents.registerInto(afterRemoval) { failures.add(it); Unit }
        assertTrue(afterRemoval.snapshot().isEmpty())

        first.close()
        second.close()
        afterRemoval.close()
    }

    @Test
    fun isolatesCallbackFailuresAndContinuesRegistration() {
        val failures = mutableListOf<Throwable>()
        val registry = WorkloadRegistry()
        val failing = TopologyWorkloadRegistrationCallback {
            error("broken MOD registration")
        }
        val succeeding = TopologyWorkloadRegistrationCallback {
            it.register(
                WorkloadDescriptor(
                    id = "example.after-failure",
                    requiredRevisionComponents = setOf(ChunkRevisionComponent.BLOCK_STATES),
                    determinism = WorkloadDeterminism.SEMANTIC,
                ),
            )
        }

        TopologyWorkloadEvents.register(failing).use {
            TopologyWorkloadEvents.register(succeeding).use {
                TopologyWorkloadEvents.registerInto(registry) { failures.add(it); Unit }
            }
        }

        assertEquals(1, failures.size)
        assertEquals("broken MOD registration", failures.single().message)
        assertEquals(listOf("example.after-failure"), registry.snapshot().map { it.id })
        registry.close()
    }
}
