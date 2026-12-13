package dev.chunkover.topology.loader

/**
 * A platform adapter's immutable representation of one block-entity membership entry.
 * Implementations must compare snapshots without reading mutable live world state.
 */
public interface BlockEntityMembershipValue {
    public fun sameAs(other: BlockEntityMembershipValue): Boolean
}

/** Compares a live BlockEntity by reference identity, never by user-defined equals(). */
public class IdentityBlockEntityMembershipValue(
    private val instance: Any,
) : BlockEntityMembershipValue {
    override fun sameAs(other: BlockEntityMembershipValue): Boolean =
        other is IdentityBlockEntityMembershipValue && instance === other.instance
}

/**
 * Exact revision token for block-entity membership within one loaded chunk.
 *
 * The adapter supplies values for both instantiated entities and pending packed
 * data. The token copies the map structure; each value is responsible for holding
 * an immutable identity or content snapshot. A Fabric adapter may use persisted
 * NBT for live entities and pending entries, but this does not claim coverage of
 * transient in-memory fields omitted by serialization.
 */
public class BlockEntityMembershipRevision(
    public val generation: Long,
    members: Map<BlockEntityPosition, BlockEntityMembershipValue>,
) {
    private val members: Map<BlockEntityPosition, BlockEntityMembershipValue> = members.toMap()

    public val size: Int
        get() = members.size

    init {
        require(generation > 0) { "chunk generation must be positive" }
    }

    /**
     * Returns true only when generation, positions, and adapter-defined membership
     * values match the captured snapshot.
     */
    public fun matches(
        currentGeneration: Long?,
        currentMembers: Map<BlockEntityPosition, BlockEntityMembershipValue>,
    ): Boolean {
        if (currentGeneration != generation || currentMembers.size != members.size) {
            return false
        }

        return members.all { (position, value) ->
            currentMembers[position]?.let(value::sameAs) == true
        }
    }
}

/** Stable, platform-neutral block position used by membership revision tokens. */
public data class BlockEntityPosition(
    public val x: Int,
    public val y: Int,
    public val z: Int,
)
