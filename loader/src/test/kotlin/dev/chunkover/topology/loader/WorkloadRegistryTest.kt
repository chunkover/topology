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
