package dev.chunkover.topology.loader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

class WorkloadRegistryTest {
    private fun descriptor(
        id: String = "topology.chunk-summary",
        required: Set<ChunkRevisionComponent> = setOf(ChunkRevisionComponent.BLOCK_STATES),
    ) = WorkloadDescriptor(
        id = id,
        requiredRevisionComponents = required,
        determinism = WorkloadDeterminism.BITWISE,
    )

    @Test
    fun registersAndEvaluatesAWorkloadAgainstTrustedCoverage() {
        val registry = WorkloadRegistry()
        registry.register(descriptor()).use {
            assertEquals("topology.chunk-summary", registry.find("topology.chunk-summary")?.id)
            assertSame(WorkloadEligibility.ELIGIBLE, registry.evaluate(
                "topology.chunk-summary",
                ChunkRevisionCoverage.BLOCK_STATES_ONLY,
            ))
        }
        assertNull(registry.find("topology.chunk-summary"))
        registry.close()
    }

    @Test
    fun registersTypedDefinitionWithoutExecutingItsCallbacks() {
        var providerCalls = 0
        var computerCalls = 0
        val definition = WorkloadDefinition(
            descriptor = descriptor(id = "example.detached-sum"),
            snapshotProvider = WorkloadSnapshotProvider<Int, List<Int>> {
                providerCalls++
                WorkloadCapture(
                    listOf(it),
                    CompositeChunkRevision.of(ChunkSnapshotRevision(1, intArrayOf(it))),
                )
            },
            computer = WorkloadComputer<List<Int>, Int> {
                computerCalls++
                it.sum()
            },
        )
        val registry = WorkloadRegistry()
        val registration = registry.register(definition)

        assertSame(definition, registration.definition)
        assertSame(definition.descriptor, registration.descriptor)
        assertSame(definition.descriptor, registry.find("example.detached-sum"))
        assertSame(definition, registry.findDefinition("example.detached-sum"))
        assertEquals(listOf(definition), registry.definitionsSnapshot())
        assertEquals(0, providerCalls)
        assertEquals(0, computerCalls)

        registration.close()
        assertNull(registry.find("example.detached-sum"))
        assertNull(registry.findDefinition("example.detached-sum"))
        assertEquals(emptyList(), registry.definitionsSnapshot())
        registry.close()
    }

    @Test
    fun typedRegistrationRejectsDuplicateIdentifiers() {
        val registry = WorkloadRegistry()
        val definition = WorkloadDefinition(
            descriptor = descriptor(id = "example.unique"),
            snapshotProvider = WorkloadSnapshotProvider<Unit, String> {
                WorkloadCapture(
                    "snapshot",
                    CompositeChunkRevision.of(ChunkSnapshotRevision(1, intArrayOf(0))),
                )
            },
            computer = WorkloadComputer<String, String> { it },
        )
        registry.register(definition).use {
            assertFailsWith<IllegalArgumentException> { registry.register(definition) }
        }
        assertNull(registry.find("example.unique"))
        registry.close()
    }

    @Test
    fun reportsUnsupportedRevisionRequirementsAsIneligible() {
        val registry = WorkloadRegistry()
        registry.register(descriptor(required = setOf(
            ChunkRevisionComponent.BLOCK_STATES,
            ChunkRevisionComponent.BLOCK_ENTITIES,
        ))).use {
            assertEquals(
                WorkloadEligibility.INSUFFICIENT_REVISION(setOf(ChunkRevisionComponent.BLOCK_ENTITIES)),
                registry.evaluate("topology.chunk-summary", ChunkRevisionCoverage.BLOCK_STATES_ONLY),
            )
        }
        assertEquals(emptyList(), registry.snapshot())
        registry.close()
    }

    @Test
    fun rejectsNonDeterministicAndDuplicateWorkloads() {
        val registry = WorkloadRegistry()
        assertFailsWith<IllegalArgumentException> {
            registry.register(descriptor()).close()
            registry.register(WorkloadDescriptor(
                id = "topology.random",
                requiredRevisionComponents = setOf(ChunkRevisionComponent.BLOCK_STATES),
                determinism = WorkloadDeterminism.NON_DETERMINISTIC,
            ))
        }
        registry.register(descriptor()).use {
            assertFailsWith<IllegalArgumentException> { registry.register(descriptor()) }
        }
        registry.close()
    }

    @Test
    fun registrationAndRegistryCloseAreIdempotentAndTerminal() {
        val registry = WorkloadRegistry()
        val registration = registry.register(descriptor())
        registration.close()
        registration.close()
        registry.close()
        registry.close()
        assertFailsWith<IllegalStateException> { registry.register(descriptor("topology.other")) }
    }

    @Test
    fun descriptorCopiesAndProtectsRequiredRevisionComponents() {
        val mutableRequirements = mutableSetOf(ChunkRevisionComponent.BLOCK_STATES)
        val descriptor = descriptor(required = mutableRequirements)
        mutableRequirements += ChunkRevisionComponent.BLOCK_ENTITIES

        assertEquals(setOf(ChunkRevisionComponent.BLOCK_STATES), descriptor.requiredRevisionComponents)
        assertFailsWith<UnsupportedOperationException> {
            (descriptor.requiredRevisionComponents as MutableSet).add(ChunkRevisionComponent.FLUIDS)
        }
    }

    @Test
    fun descriptorCannotRequestMutationExecutionMode() {
        assertFailsWith<IllegalArgumentException> {
            WorkloadDescriptor(
                id = "topology.mutator",
                requiredRevisionComponents = setOf(ChunkRevisionComponent.BLOCK_STATES),
                determinism = WorkloadDeterminism.BITWISE,
                executionMode = WorkloadExecutionMode.values().first { it != WorkloadExecutionMode.DETACHED_READ_ONLY },
            )
        }
    }
}
