package dev.chunkover.topology.loader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class WorkloadDefinitionTest {
    @Test
    fun preservesSnapshotAndResultTypesAcrossTheDefinition() {
        val descriptor = WorkloadDescriptor(
            id = "topology.integer-sum",
            requiredRevisionComponents = setOf(ChunkRevisionComponent.BLOCK_STATES),
            determinism = WorkloadDeterminism.BITWISE,
        )
        val definition = WorkloadDefinition(
            descriptor = descriptor,
            snapshotProvider = WorkloadSnapshotProvider<Int, List<Int>> {
                WorkloadCapture(
                    value = listOf(it, it + 1, it + 2),
                    revision = CompositeChunkRevision.of(
                        ChunkSnapshotRevision(generation = 1, blockStateIds = intArrayOf(1, 2, 3)),
                    ),
                )
            },
            computer = WorkloadComputer<List<Int>, Int> { values -> values.sum() },
        )

        val capture = definition.snapshotProvider.capture(4)
        assertEquals(WorkloadEligibility.ELIGIBLE, definition.evaluate(capture))
        assertEquals(15, definition.computer.compute(capture.value))
    }

    @Test
    fun definitionRejectsRevisionRequirementsNotCoveredByTheCapture() {
        val definition = WorkloadDefinition(
            descriptor = WorkloadDescriptor(
                id = "topology.requires-block-entities",
                requiredRevisionComponents = setOf(
                    ChunkRevisionComponent.BLOCK_STATES,
                    ChunkRevisionComponent.BLOCK_ENTITIES,
                ),
                determinism = WorkloadDeterminism.SEMANTIC,
            ),
            snapshotProvider = WorkloadSnapshotProvider<Unit, String> {
                WorkloadCapture(
                    value = "detached",
                    revision = CompositeChunkRevision.of(
                        ChunkSnapshotRevision(generation = 7, blockStateIds = intArrayOf(0)),
                    ),
                )
            },
            computer = WorkloadComputer<String, String> { it.uppercase() },
        )

        val result = definition.evaluate(definition.snapshotProvider.capture(Unit))
        assertIs<WorkloadEligibility.INSUFFICIENT_REVISION>(result)
        assertEquals(
            setOf(ChunkRevisionComponent.BLOCK_ENTITIES),
            result.missingComponents,
        )
    }
}
