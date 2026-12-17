package dev.chunkover.topology.paper

import dev.chunkover.topology.loader.NativeChunkColumnSummary
import dev.chunkover.topology.loader.NativeFfmRuntimeControl
import dev.chunkover.topology.loader.NativeRegionColumnSummary

/**
 * Restricted view of Topology's native kernels.
 *
 * This facade intentionally does not expose runtime lifecycle or close
 * operations. Calls are synchronous FFM downcalls and should be made only
 * from a Topology workload worker using detached primitive snapshots.
 */
public class TopologyPaperNativeKernels internal constructor(
    private val runtime: NativeFfmRuntimeControl,
) {
    public fun summarizeChunk(
        worldId: String,
        dimensionId: String,
        chunkX: Int,
        chunkZ: Int,
        blockStateIds: IntArray,
        width: Int,
        depth: Int,
        height: Int,
        minY: Int,
    ): List<NativeChunkColumnSummary> = runtime.summarizeChunkScheduled(
        worldId, dimensionId, chunkX, chunkZ, blockStateIds, width, depth, height, minY,
    )

    public fun summarizeRegion(
        worldId: String,
        dimensionId: String,
        regionX: Int,
        regionZ: Int,
        chunkCoordinates: IntArray,
        blockStateIds: IntArray,
        width: Int,
        depth: Int,
        height: Int,
        minY: Int,
    ): List<NativeRegionColumnSummary> = runtime.summarizeRegionScheduled(
        worldId, dimensionId, regionX, regionZ, chunkCoordinates, blockStateIds, width, depth, height, minY,
    )
}
