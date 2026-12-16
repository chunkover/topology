package dev.chunkover.topology.fabric

import dev.chunkover.topology.loader.NativeChunkColumnSummary

/**
 * Server-thread-owned cache of detached chunk summaries.
 *
 * Entries are usable only for the exact chunk lifecycle generation and
 * observed block-state mutation epoch that produced them. The caller must
 * still validate the full snapshot before publishing a newly computed entry.
 */
internal class ChunkSummaryCache {
    data class Key(val dimension: String, val chunkX: Int, val chunkZ: Int)

    data class Entry(
        val generation: Long,
        val mutationEpoch: Long,
        val summaries: List<NativeChunkColumnSummary>,
    )

    private val entries = LinkedHashMap<Key, Entry>()

    fun get(key: Key, generation: Long, mutationEpoch: Long): Entry? {
        val entry = entries[key] ?: return null
        if (entry.generation != generation || entry.mutationEpoch != mutationEpoch) {
            entries.remove(key)
            return null
        }
        return entry
    }

    fun publish(key: Key, generation: Long, mutationEpoch: Long, summaries: List<NativeChunkColumnSummary>) {
        require(generation > 0) { "chunk generation must be positive" }
        require(mutationEpoch > 0) { "mutation epoch must be positive" }
        entries[key] = Entry(generation, mutationEpoch, summaries.toList())
    }

    fun invalidate(key: Key): Boolean = entries.remove(key) != null

    fun invalidateDimension(dimension: String) {
        entries.keys.removeIf { it.dimension == dimension }
    }

    fun clear() = entries.clear()

    fun size(): Int = entries.size
}
