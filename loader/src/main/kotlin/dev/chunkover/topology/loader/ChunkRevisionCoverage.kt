package dev.chunkover.topology.loader

/** State domains that a chunk workload may depend on. */
public enum class ChunkRevisionComponent {
    BLOCK_STATES,
    BLOCK_ENTITIES,
    FLUIDS,
    BIOMES,
    LIGHTING,
    SCHEDULED_TICKS,
    ENTITIES,
    MOD_OWNED_STATE,
}

/**
 * Immutable declaration of state domains actually captured by a revision.
 * Construction is module-restricted: new coverage requires a concrete capture
 * and validation implementation in this module.
 */
public class ChunkRevisionCoverage internal constructor(
    captured: Set<ChunkRevisionComponent>,
) {
    private val capturedComponents: Set<ChunkRevisionComponent> = captured.toSet()

    public fun missingFor(required: Set<ChunkRevisionComponent>): Set<ChunkRevisionComponent> =
        required - capturedComponents

    public fun supports(required: Set<ChunkRevisionComponent>): Boolean =
        missingFor(required).isEmpty()

    public companion object {
        /** The current Fabric adapter captures and revalidates block-state IDs only. */
        public val BLOCK_STATES_ONLY: ChunkRevisionCoverage =
            ChunkRevisionCoverage(setOf(ChunkRevisionComponent.BLOCK_STATES))
    }
}
