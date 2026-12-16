package dev.chunkover.topology.fabric

import dev.chunkover.topology.loader.ChunkRevisionComponent
import dev.chunkover.topology.loader.ChunkSnapshotRevision
import dev.chunkover.topology.loader.CompositeChunkRevision
import dev.chunkover.topology.loader.WorkloadCapture
import dev.chunkover.topology.loader.WorkloadComputer
import dev.chunkover.topology.loader.WorkloadDefinition
import dev.chunkover.topology.loader.WorkloadDeterminism
import dev.chunkover.topology.loader.WorkloadDescriptor
import dev.chunkover.topology.loader.WorkloadExecutionBinding
import dev.chunkover.topology.loader.WorkloadRegistry
import dev.chunkover.topology.loader.WorkloadSnapshotProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TopologyWorkloadExecutionEventsTest {
    @Test
    fun registrationRejectsDuplicatesAndCanBeRemoved() {
        val factory = TopologyWorkloadExecutionFactory { _, _ -> emptyList() }
        val registration = TopologyWorkloadExecutionEvents.register(factory)

        assertFailsWith<IllegalArgumentException> {
            TopologyWorkloadExecutionEvents.register(factory)
        }

        registration.close()
        registration.close()
        TopologyWorkloadExecutionEvents.register(factory).use { }
    }

    @Test
    fun factoryBatchesAreAtomicAndRequireRegisteredMetadata() {
        val descriptor = WorkloadDescriptor(
            id = "example.executable",
            requiredRevisionComponents = setOf(ChunkRevisionComponent.BLOCK_STATES),
            determinism = WorkloadDeterminism.BITWISE,
        )
        val registry = WorkloadRegistry()
        registry.register(descriptor)
        val definition = WorkloadDefinition(
            descriptor = descriptor,
            snapshotProvider = WorkloadSnapshotProvider<Unit, String> {
                WorkloadCapture("snapshot", CompositeChunkRevision.of(ChunkSnapshotRevision(1L, intArrayOf(1))))
            },
            computer = WorkloadComputer<String, String> { it },
        )
        val binding = WorkloadExecutionBinding.create(
            definition = definition,
            context = Unit,
            isCurrent = { true },
            publish = {},
        )
        val brokenBatch = TopologyWorkloadExecutionFactory { _, _ -> emptyList() }
        val goodBatch = TopologyWorkloadExecutionFactory { _, _ -> listOf(binding) }
        val failures = mutableListOf<Throwable>()

        val accepted = TopologyWorkloadExecutionEvents.collectBindings(
            registry = registry,
            factories = listOf(brokenBatch, goodBatch),
            create = { factory ->
                if (factory === brokenBatch) listOf(binding, binding) else listOf(binding)
            },
            onFailure = failures::add,
        )

        assertEquals(1, failures.size)
        assertTrue(failures.single().message.orEmpty().contains("duplicate executable workload"))
        assertEquals(listOf(descriptor.id), accepted.map { it.descriptor.id })
        registry.close()
    }

    @Test
    fun unregisteredDescriptorIsRejectedWithoutBlockingLaterFactories() {
        val registered = WorkloadDescriptor(
            id = "example.registered",
            requiredRevisionComponents = setOf(ChunkRevisionComponent.BLOCK_STATES),
            determinism = WorkloadDeterminism.BITWISE,
        )
        val unregistered = WorkloadDescriptor(
            id = "example.unregistered",
            requiredRevisionComponents = setOf(ChunkRevisionComponent.BLOCK_STATES),
            determinism = WorkloadDeterminism.BITWISE,
        )
        val registry = WorkloadRegistry()
        registry.register(registered)
        fun binding(descriptor: WorkloadDescriptor): WorkloadExecutionBinding {
            val definition = WorkloadDefinition(
                descriptor,
                WorkloadSnapshotProvider<Unit, String> {
                    WorkloadCapture("snapshot", CompositeChunkRevision.of(ChunkSnapshotRevision(1L, intArrayOf(1))))
                },
                WorkloadComputer<String, String> { it },
            )
            return WorkloadExecutionBinding.create(definition, Unit, { true }, {})
        }
        val invalid = binding(unregistered)
        val valid = binding(registered)
        val factories = listOf(
            TopologyWorkloadExecutionFactory { _, _ -> listOf(invalid) },
            TopologyWorkloadExecutionFactory { _, _ -> listOf(valid) },
        )
        val failures = mutableListOf<Throwable>()

        val accepted = TopologyWorkloadExecutionEvents.collectBindings(
            registry,
            factories,
            create = { if (it === factories.first()) listOf(invalid) else listOf(valid) },
            onFailure = failures::add,
        )

        assertEquals(1, failures.size)
        assertTrue(failures.single().message.orEmpty().contains("matching registered metadata"))
        assertEquals(listOf(registered.id), accepted.map { it.descriptor.id })
        registry.close()
    }

    @Test
    fun dynamicBatchesRequireRegisteredUniqueDescriptors() {
        val registered = WorkloadDescriptor(
            id = "example.dynamic",
            requiredRevisionComponents = setOf(ChunkRevisionComponent.BLOCK_STATES),
            determinism = WorkloadDeterminism.BITWISE,
        )
        val unregistered = WorkloadDescriptor(
            id = "example.unregistered.dynamic",
            requiredRevisionComponents = setOf(ChunkRevisionComponent.BLOCK_STATES),
            determinism = WorkloadDeterminism.BITWISE,
        )
        val registry = WorkloadRegistry()
        registry.register(registered)

        fun binding(descriptor: WorkloadDescriptor): WorkloadExecutionBinding {
            val definition = WorkloadDefinition(
                descriptor = descriptor,
                snapshotProvider = WorkloadSnapshotProvider<Unit, Int> {
                    WorkloadCapture(1, CompositeChunkRevision.of(ChunkSnapshotRevision(1L, intArrayOf(1))))
                },
                computer = WorkloadComputer<Int, Int> { it },
            )
            return WorkloadExecutionBinding.create(
                definition = definition,
                context = Unit,
                isCurrent = { true },
                publish = {},
            )
        }

        val valid = binding(registered)
        val invalid = binding(unregistered)
        try {
            assertTrue(TopologyWorkloadExecutionEvents.validateBindings(registry, listOf(valid)))
            assertTrue(!TopologyWorkloadExecutionEvents.validateBindings(registry, listOf(valid, valid)))
            assertTrue(!TopologyWorkloadExecutionEvents.validateBindings(registry, listOf(invalid)))
            assertTrue(TopologyWorkloadExecutionEvents.validateBindings(registry, emptyList()))
        } finally {
            registry.close()
        }
    }

}
