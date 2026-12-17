package dev.chunkover.topology.fabric

import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.BlockPos
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.chunk.LevelChunk

/**
 * Copies client-owned block-state data into a detached primitive snapshot.
 * The resulting array is the only chunk input passed to native workers.
 */
internal object FabricClientChunkSnapshotAdapter {
    private const val CHUNK_WIDTH = 16
    private const val MAX_SNAPSHOT_CELLS = 131_072L

    fun capture(level: ClientLevel, chunk: LevelChunk, ownerThread: Thread): IntArray {
        check(Thread.currentThread() === ownerThread && Minecraft.getInstance().isSameThread) {
            "client chunk snapshots must be captured on the client owner thread"
        }
        check(Minecraft.getInstance().level === level) {
            "cannot capture a chunk from an inactive client level"
        }

        val minY = level.minY
        val height = level.height
        val cellCount = CHUNK_WIDTH.toLong() * CHUNK_WIDTH * height
        require(height > 0 && cellCount <= MAX_SNAPSHOT_CELLS) {
            "client world height $height exceeds the native snapshot limit"
        }

        val blockStateIds = IntArray(cellCount.toInt())
        val originX = Math.multiplyExact(chunk.pos.x, CHUNK_WIDTH)
        val originZ = Math.multiplyExact(chunk.pos.z, CHUNK_WIDTH)
        val position = BlockPos.MutableBlockPos()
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
        return blockStateIds
    }
}
