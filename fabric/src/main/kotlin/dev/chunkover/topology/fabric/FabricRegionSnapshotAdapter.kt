package dev.chunkover.topology.fabric

import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.chunk.LevelChunk

/**
 * Detached primitive data for one loaded chunk in a region capture.
 *
 * The block-state array is owned by this capture and must be treated as
 * immutable after construction. No LevelChunk or other Minecraft object is
 * retained here.
 */
internal class FabricRegionChunkCapture(
    val chunkX: Int,
    val chunkZ: Int,
    val generation: Long,
    internal val blockStateIds: IntArray,
)

/**
 * A bounded, deterministic capture of the currently loaded chunks in one
 * region. This is a JVM-side transfer object; the native RegionSnapshot
 * constructor performs its own independent bounds and geometry validation.
 */
internal class FabricRegionCapture(
    val regionX: Int,
    val regionZ: Int,
    val regionSizeChunks: Int,
    val minY: Int,
    val height: Int,
    chunks: List<FabricRegionChunkCapture>,
) {
    val chunks: List<FabricRegionChunkCapture> = chunks.toList()
}

internal object FabricRegionSnapshotAdapter {
    const val MAX_REGION_CHUNKS = 256
    const val MAX_REGION_CELLS = 4_194_304L

    /**
     * Captures only the supplied already-loaded chunks. This method never
     * requests or loads a chunk. Callers must pass chunks from one level and
     * invoke it on that level's server thread.
     */
    fun capture(
        level: ServerLevel,
        chunks: Collection<LevelChunk>,
        regionSizeChunks: Int,
        regionX: Int,
        regionZ: Int,
        generationFor: (chunkX: Int, chunkZ: Int) -> Long?,
    ): FabricRegionCapture {
        check(level.server.isSameThread) {
            "region snapshots must be captured on the server thread"
        }
        require(regionSizeChunks > 0) { "region size must be positive" }
        require(chunks.isNotEmpty()) { "region capture must contain at least one loaded chunk" }
        require(chunks.size <= MAX_REGION_CHUNKS) {
            "region capture exceeds $MAX_REGION_CHUNKS chunks"
        }

        val minY = level.minY
        val height = level.height
        require(height > 0) { "world height must be positive" }
        val cellsPerChunk = 16L * 16L * height
        require(cellsPerChunk * chunks.size <= MAX_REGION_CELLS) {
            "region capture exceeds $MAX_REGION_CELLS block-state cells"
        }

        val ordered = chunks.sortedWith(
            compareBy<LevelChunk>({ it.pos.z }, { it.pos.x }),
        )
        val seen = HashSet<Pair<Int, Int>>(ordered.size)
        val captured = ArrayList<FabricRegionChunkCapture>(ordered.size)

        for (chunk in ordered) {
            require(chunk.level === level) {
                "all region chunks must belong to the supplied server level"
            }
            val chunkX = chunk.pos.x
            val chunkZ = chunk.pos.z
            require(Math.floorDiv(chunkX, regionSizeChunks) == regionX &&
                Math.floorDiv(chunkZ, regionSizeChunks) == regionZ) {
                "chunk ($chunkX, $chunkZ) is outside region ($regionX, $regionZ)"
            }
            require(seen.add(chunkX to chunkZ)) {
                "region capture contains duplicate chunk ($chunkX, $chunkZ)"
            }
            val generation = generationFor(chunkX, chunkZ)
                ?: error("Topology has no active generation for chunk ($chunkX, $chunkZ)")
            require(generation > 0L) { "chunk generation must be positive" }

            // Existing adapter enforces the owner-thread boundary and copies
            // exactly the Y-major primitive block-state representation.
            val blockStateIds = FabricChunkSnapshotAdapter.capture(level, chunk)
            check(blockStateIds.size.toLong() == cellsPerChunk) {
                "captured chunk dimensions changed during region capture"
            }
            captured += FabricRegionChunkCapture(chunkX, chunkZ, generation, blockStateIds)
        }

        return FabricRegionCapture(
            regionX = regionX,
            regionZ = regionZ,
            regionSizeChunks = regionSizeChunks,
            minY = minY,
            height = height,
            chunks = captured,
        )
    }

    /**
     * Re-captures every contributing chunk and compares its exact block-state
     * IDs and load generation. Any missing, replaced, or changed chunk makes
     * the entire region result stale.
     */
    fun matches(
        level: ServerLevel,
        capture: FabricRegionCapture,
        currentChunk: (chunkX: Int, chunkZ: Int) -> LevelChunk?,
        generationFor: (chunkX: Int, chunkZ: Int) -> Long?,
    ): Boolean {
        check(level.server.isSameThread) {
            "region revisions must be checked on the server thread"
        }
        if (level.minY != capture.minY || level.height != capture.height) return false

        for (source in capture.chunks) {
            val chunk = currentChunk(source.chunkX, source.chunkZ) ?: return false
            if (chunk.level !== level) return false
            if (chunk.pos.x != source.chunkX || chunk.pos.z != source.chunkZ) return false
            if (generationFor(source.chunkX, source.chunkZ) != source.generation) return false
            val current = FabricChunkSnapshotAdapter.capture(level, chunk)
            if (!source.blockStateIds.contentEquals(current)) return false
        }
        return true
    }
}
