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
    val observedMutationEpoch: Long,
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

internal enum class FabricRegionCaptureState {
    CAPTURING,
    COMPLETE,
    STALE,
}

internal data class FabricRegionCaptureProgress(
    val state: FabricRegionCaptureState,
    val processedChunks: Int,
    val totalChunks: Int,
)

/**
 * Incremental owner-thread lifecycle preflight. Each invocation checks one
 * contributing chunk's identity and load generation. After all preflight
 * checks pass, the caller must perform one final exact all-chunk comparison
 * on the owner thread before publication.
 */
internal class FabricRegionValidationSession(
    private val capture: FabricRegionCapture,
) {
    private var nextChunkIndex = 0

    fun validateNext(validateChunk: (FabricRegionChunkCapture) -> Boolean): dev.chunkover.topology.loader.WorkloadValidationResult {
        if (nextChunkIndex >= capture.chunks.size) {
            return dev.chunkover.topology.loader.WorkloadValidationResult.CURRENT
        }
        val source = capture.chunks[nextChunkIndex]
        if (!validateChunk(source)) {
            return dev.chunkover.topology.loader.WorkloadValidationResult.STALE
        }
        nextChunkIndex++
        return if (nextChunkIndex == capture.chunks.size) {
            dev.chunkover.topology.loader.WorkloadValidationResult.CURRENT
        } else {
            dev.chunkover.topology.loader.WorkloadValidationResult.DEFERRED
        }
    }
}

/**
 * Incremental owner-thread capture. It retains coordinates and detached arrays,
 * never LevelChunk references. Call pump once per server tick with a small
 * chunk/time allowance; one individual chunk copy remains non-preemptible.
 */
internal class FabricRegionCaptureSession private constructor(
    private val regionX: Int,
    private val regionZ: Int,
    private val regionSizeChunks: Int,
    private val minY: Int,
    private val height: Int,
    private val coordinates: List<Pair<Int, Int>>,
) {
    private val captured = ArrayList<FabricRegionChunkCapture>(coordinates.size)
    private var cursor = 0
    private var state = FabricRegionCaptureState.CAPTURING

    fun pump(
        level: ServerLevel,
        maximumChunks: Int,
        maximumDurationNanos: Long,
        currentChunk: (chunkX: Int, chunkZ: Int) -> LevelChunk?,
        generationFor: (chunkX: Int, chunkZ: Int) -> Long?,
        mutationEpochFor: (chunkX: Int, chunkZ: Int) -> Long? = generationFor,
    ): FabricRegionCaptureProgress {
        check(level.server.isSameThread) {
            "region capture sessions must be pumped on the server thread"
        }
        require(maximumChunks > 0) { "maximumChunks must be positive" }
        require(maximumDurationNanos > 0L) { "maximumDurationNanos must be positive" }
        if (state != FabricRegionCaptureState.CAPTURING) return progress()
        if (level.minY != minY || level.height != height) {
            state = FabricRegionCaptureState.STALE
            return progress()
        }

        val startedAt = System.nanoTime()
        var processedThisPump = 0
        while (cursor < coordinates.size && processedThisPump < maximumChunks) {
            if (processedThisPump > 0 &&
                System.nanoTime() - startedAt >= maximumDurationNanos
            ) {
                break
            }

            val (chunkX, chunkZ) = coordinates[cursor]
            val chunk = currentChunk(chunkX, chunkZ)
            if (chunk == null || chunk.level !== level ||
                chunk.pos.x != chunkX || chunk.pos.z != chunkZ
            ) {
                state = FabricRegionCaptureState.STALE
                break
            }
            val generation = generationFor(chunkX, chunkZ)
            if (generation == null || generation <= 0L) {
                state = FabricRegionCaptureState.STALE
                break
            }

            val mutationEpoch = mutationEpochFor(chunkX, chunkZ)
            if (mutationEpoch == null || mutationEpoch <= 0L) {
                state = FabricRegionCaptureState.STALE
                break
            }
            val ids = FabricChunkSnapshotAdapter.capture(level, chunk)
            if (mutationEpochFor(chunkX, chunkZ) != mutationEpoch) {
                state = FabricRegionCaptureState.STALE
                break
            }
            val expectedCells = 16L * 16L * height
            if (ids.size.toLong() != expectedCells) {
                state = FabricRegionCaptureState.STALE
                break
            }
            captured += FabricRegionChunkCapture(chunkX, chunkZ, generation, mutationEpoch, ids)
            cursor++
            processedThisPump++
        }

        if (state == FabricRegionCaptureState.CAPTURING && cursor == coordinates.size) {
            state = FabricRegionCaptureState.COMPLETE
        }
        return progress()
    }

    fun result(): FabricRegionCapture? {
        if (state != FabricRegionCaptureState.COMPLETE) return null
        return FabricRegionCapture(
            regionX,
            regionZ,
            regionSizeChunks,
            minY,
            height,
            captured,
        )
    }

    private fun progress() = FabricRegionCaptureProgress(state, cursor, coordinates.size)

    companion object {
        fun begin(
            level: ServerLevel,
            coordinates: Collection<Pair<Int, Int>>,
            regionSizeChunks: Int,
            regionX: Int,
            regionZ: Int,
        ): FabricRegionCaptureSession {
            check(level.server.isSameThread) {
                "region capture sessions must be created on the server thread"
            }
            require(regionSizeChunks > 0) { "region size must be positive" }
            require(coordinates.isNotEmpty()) { "region capture must contain at least one chunk" }
            require(coordinates.size <= FabricRegionSnapshotAdapter.MAX_REGION_CHUNKS) {
                "region capture exceeds ${FabricRegionSnapshotAdapter.MAX_REGION_CHUNKS} chunks"
            }
            val minY = level.minY
            val height = level.height
            require(height > 0) { "world height must be positive" }
            val totalCells = 16L * 16L * height * coordinates.size
            require(totalCells <= FabricRegionSnapshotAdapter.MAX_REGION_CELLS) {
                "region capture exceeds ${FabricRegionSnapshotAdapter.MAX_REGION_CELLS} block-state cells"
            }

            val sorted = coordinates.sortedWith(compareBy<Pair<Int, Int>>({ it.second }, { it.first }))
            val seen = HashSet<Pair<Int, Int>>(sorted.size)
            for ((chunkX, chunkZ) in sorted) {
                require(Math.floorDiv(chunkX, regionSizeChunks) == regionX &&
                    Math.floorDiv(chunkZ, regionSizeChunks) == regionZ
                ) {
                    "chunk ($chunkX, $chunkZ) is outside region ($regionX, $regionZ)"
                }
                require(seen.add(chunkX to chunkZ)) {
                    "region capture contains duplicate chunk ($chunkX, $chunkZ)"
                }
            }
            return FabricRegionCaptureSession(
                regionX,
                regionZ,
                regionSizeChunks,
                minY,
                height,
                sorted,
            )
        }
    }
}

internal object FabricRegionSnapshotAdapter {
    const val MAX_REGION_CHUNKS = 256
    const val MAX_REGION_CELLS = 4_194_304L

    fun beginCapture(
        level: ServerLevel,
        coordinates: Collection<Pair<Int, Int>>,
        regionSizeChunks: Int,
        regionX: Int,
        regionZ: Int,
    ): FabricRegionCaptureSession =
        FabricRegionCaptureSession.begin(
            level,
            coordinates,
            regionSizeChunks,
            regionX,
            regionZ,
        )

    /**
     * Re-captures every contributing chunk and compares its exact block-state
     * IDs and load generation. Any missing, replaced, or changed chunk makes
     * the entire region result stale.
     */
    @JvmOverloads
    fun matches(
        level: ServerLevel,
        capture: FabricRegionCapture,
        currentChunk: (chunkX: Int, chunkZ: Int) -> LevelChunk?,
        generationFor: (chunkX: Int, chunkZ: Int) -> Long?,
        mutationEpochFor: ((chunkX: Int, chunkZ: Int) -> Long?)? = null,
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
            if (mutationEpochFor != null &&
                mutationEpochFor(source.chunkX, source.chunkZ) != source.observedMutationEpoch
            ) return false
            val current = FabricChunkSnapshotAdapter.capture(level, chunk)
            if (!source.blockStateIds.contentEquals(current)) return false
        }
        return true
    }
}
