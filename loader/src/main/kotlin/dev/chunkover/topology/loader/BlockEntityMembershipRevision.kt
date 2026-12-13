package dev.chunkover.topology.loader

/**
 * Exact revision token for block-entity membership within one loaded chunk.
 *
 * This records only which object is present at each block position. It retains
 * object references on the JVM side and compares them by identity; it does not
 * inspect, serialize, or validate any block entity's internal data.
 *
 * The caller transfers ownership of [members] as a membership snapshot. The
 * constructor copies the map structure so later map mutations cannot alter it.
 * BlockEntity instances themselves remain live objects and are never sent to
 * native code through this token.
 */
public class BlockEntityMembershipRevision internal constructor(
    public val generation: Long,
    members: Map<BlockEntityPosition, Any>,
) {
    private val members: Map<BlockEntityPosition, Any> = members.toMap()

    public val size: Int
        get() = members.size

    init {
        require(generation > 0) { "chunk generation must be positive" }
    }

    /**
     * Returns true only when the chunk generation, membership positions, and
     * exact object identity at every position still match the captured map.
     */
    public fun matches(
        currentGeneration: Long?,
        currentMembers: Map<BlockEntityPosition, Any>,
    ): Boolean {
        if (currentGeneration != generation || currentMembers.size != members.size) {
            return false
        }

        return members.all { (position, blockEntity) ->
            currentMembers[position] === blockEntity
        }
    }
}

/** Stable, platform-neutral block position used by membership revision tokens. */
public data class BlockEntityPosition(
    public val x: Int,
    public val y: Int,
    public val z: Int,
)
