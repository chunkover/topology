package dev.chunkover.topology.loader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChunkRevisionCoverageTest {
    @Test
    fun blockStateSnapshotDoesNotClaimCoverageOfOtherStateDomains() {
        val coverage = ChunkRevisionCoverage.BLOCK_STATES_ONLY
        assertTrue(coverage.supports(setOf(ChunkRevisionComponent.BLOCK_STATES)))
        assertFalse(coverage.supports(setOf(ChunkRevisionComponent.BLOCK_STATES, ChunkRevisionComponent.BLOCK_ENTITIES)))
        assertEquals(
            setOf(ChunkRevisionComponent.BLOCK_ENTITIES, ChunkRevisionComponent.LIGHTING),
            coverage.missingFor(setOf(ChunkRevisionComponent.BLOCK_STATES, ChunkRevisionComponent.BLOCK_ENTITIES, ChunkRevisionComponent.LIGHTING)),
        )
    }

    @Test
    fun emptyRequirementsAreSatisfied() {
        assertTrue(ChunkRevisionCoverage.BLOCK_STATES_ONLY.supports(emptySet()))
    }
}
