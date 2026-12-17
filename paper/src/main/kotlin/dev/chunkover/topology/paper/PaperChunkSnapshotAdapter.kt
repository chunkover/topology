package dev.chunkover.topology.paper

import org.bukkit.Chunk
import org.bukkit.Material
import org.bukkit.World

/**
 * Owned block-Material snapshot captured on the Paper server thread.
 *
 * IDs are Topology-local: AIR is zero and other block Materials are assigned
 * deterministically by Material name for the running Paper API version. They
 * are not Minecraft's internal BlockState registry IDs.
 */
public class PaperChunkSnapshot internal constructor(
    public val worldId: String,
    public val dimensionId: String,
    public val chunkX: Int,
    public val chunkZ: Int,
    public val minY: Int,
    public val height: Int,
    public val generation: Long,
    public val width: Int = 16,
    public val depth: Int = 16,
    internal val materialIds: IntArray,
) {
    /** Returns a defensive copy suitable for detached worker computation. */
    public fun copyMaterialIds(): IntArray = materialIds.copyOf()
}

/**
 * Conservative Paper capture and exact block-Material revalidation.
 * Coverage is block Material identity only, not block-state properties,
 * block entities, entities, biomes, lighting, scheduled ticks, or plugin data.
 */
internal object PaperChunkSnapshotAdapter {
    private const val CHUNK_WIDTH = 16
    private const val MAX_SNAPSHOT_CELLS = 131_072L

    private val materialIds: Map<Material, Int> by lazy {
        val materials = Material.values()
        val airMaterials = materials.filter { it.isAir }
        val blocks = materials
            .filter { it.isBlock && !it.isAir }
            .sortedBy { it.name }
        buildMap(blocks.size + airMaterials.size) {
            airMaterials.forEach { put(it, 0) }
            blocks.forEachIndexed { index, material -> put(material, index + 1) }
        }
    }

    fun capture(
        world: World,
        chunk: Chunk,
        generation: Long,
        ownerThread: Thread,
    ): PaperChunkSnapshot {
        check(Thread.currentThread() === ownerThread) {
            "Paper chunk snapshots must be captured on the Paper server thread"
        }
        require(chunk.world.uid == world.uid) { "chunk belongs to a different world" }
        require(world.isChunkLoaded(chunk.x, chunk.z)) { "chunk is no longer loaded" }
        require(generation > 0L)

        val minY = world.minHeight
        val height = Math.subtractExact(world.maxHeight, minY)
        val cellCount = CHUNK_WIDTH.toLong() * CHUNK_WIDTH * height
        require(height > 0 && cellCount <= MAX_SNAPSHOT_CELLS) {
            "world height $height exceeds the native snapshot limit"
        }

        // Resolve the currently loaded chunk rather than trusting a potentially
        // stale Chunk handle retained across an unload/reload cycle.
        val liveChunk = world.getChunkAt(chunk.x, chunk.z)
        val ids = IntArray(cellCount.toInt())
        var index = 0
        for (yOffset in 0 until height) {
            val y = Math.addExact(minY, yOffset)
            for (z in 0 until CHUNK_WIDTH) {
                for (x in 0 until CHUNK_WIDTH) {
                    val material = liveChunk.getBlock(x, y, z).type
                    ids[index++] = materialIds[material]
                        ?: error("Paper returned an unregistered block Material: ${material.name}")
                }
            }
        }
        check(index == ids.size)
        return PaperChunkSnapshot(
            worldId = TopologyPaperWorkloads.NATIVE_WORLD_ID,
            dimensionId = world.uid.toString(),
            chunkX = chunk.x,
            chunkZ = chunk.z,
            minY = minY,
            height = height,
            generation = generation,
            materialIds = ids,
        )
    }

    fun matches(
        world: World,
        chunk: Chunk,
        snapshot: PaperChunkSnapshot,
        currentGeneration: Long?,
        ownerThread: Thread,
    ): Boolean {
        check(Thread.currentThread() === ownerThread) {
            "Paper chunk revisions must be checked on the Paper server thread"
        }
        if (currentGeneration != snapshot.generation) return false
        if (world.uid.toString() != snapshot.dimensionId) return false
        if (chunk.world.uid != world.uid || chunk.x != snapshot.chunkX || chunk.z != snapshot.chunkZ) return false
        if (!world.isChunkLoaded(chunk.x, chunk.z)) return false
        if (world.minHeight != snapshot.minY) return false
        if (Math.subtractExact(world.maxHeight, world.minHeight) != snapshot.height) return false
        return capture(world, chunk, snapshot.generation, ownerThread)
            .materialIds.contentEquals(snapshot.materialIds)
    }
}
