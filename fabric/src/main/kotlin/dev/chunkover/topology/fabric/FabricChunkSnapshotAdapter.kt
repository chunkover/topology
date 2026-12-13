package dev.chunkover.topology.fabric

import dev.chunkover.topology.loader.NativeChunkColumnSummary
import dev.chunkover.topology.loader.NativeFfmRuntimeControl
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.chunk.LevelChunk

/**
 * Copies one real Minecraft chunk on the server thread, then transfers only
 * primitive state IDs to the native CPU kernel. No Minecraft object crosses FFM.
 */
internal object FabricChunkSnapshotAdapter {
    private const val CHUNK_WIDTH = 16
    private const val MAX_SNAPSHOT_CELLS = 131_072L

    fun captureAndSummarize(
        level: ServerLevel,
        chunk: LevelChunk,
        compute: NativeFfmRuntimeControl,
    ): List<NativeChunkColumnSummary> {
        check(level.server.isSameThread) {
            "Minecraft chunk snapshots must be captured on the server thread"
        }

        val minY = level.minY
        val height = level.height
        val cellCount = CHUNK_WIDTH.toLong() * CHUNK_WIDTH * height
        require(height > 0 && cellCount <= MAX_SNAPSHOT_CELLS) {
            "world height $height exceeds the native snapshot limit"
        }

        val blockStateIds = IntArray(cellCount.toInt())
        val originX = Math.multiplyExact(chunk.pos.x, CHUNK_WIDTH)
        val originZ = Math.multiplyExact(chunk.pos.z, CHUNK_WIDTH)
        val position = BlockPos.MutableBlockPos()

        // ABI layout: Y-major, then Z, then X. This loop runs on the owner
        // thread and copies raw block-state IDs; native workers see no LevelChunk.
        var index = 0
        for (yOffset in 0 until height) {
            val y = Math.addExact(minY, yOffset)
            for (z in 0 until CHUNK_WIDTH) {
                val worldZ = Math.addExact(originZ, z)
                for (x in 0 until CHUNK_WIDTH) {
                    val worldX = Math.addExact(originX, x)
                    position.set(worldX, y, worldZ)
                    blockStateIds[index++] = Block.getId(chunk.getBlockState(position))
                }
            }
        }

        check(index == blockStateIds.size)
        return compute.summarizeChunk(
            blockStateIds = blockStateIds,
            width = CHUNK_WIDTH,
            depth = CHUNK_WIDTH,
            height = height,
            minY = minY,
        )
    }
}
