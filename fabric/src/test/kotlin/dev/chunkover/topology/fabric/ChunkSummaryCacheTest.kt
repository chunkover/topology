package dev.chunkover.topology.fabric

import dev.chunkover.topology.loader.NativeChunkColumnSummary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChunkSummaryCacheTest {
    @Test
    fun entriesAreScopedToChunkGenerationAndMutationEpoch() {
        val cache = ChunkSummaryCache()
        val key = ChunkSummaryCache.Key("minecraft:overworld", -2, 7)
        val summaries = listOf(NativeChunkColumnSummary(0, 0, null, 0L))

        cache.publish(key, generation = 4, mutationEpoch = 9, summaries)
        assertEquals(summaries, cache.get(key, generation = 4, mutationEpoch = 9)?.summaries)
        assertNull(cache.get(key, generation = 5, mutationEpoch = 9))
        assertNull(cache.get(key, generation = 4, mutationEpoch = 10))
        assertEquals(0, cache.size())
    }

    @Test
    fun leastRecentlyUsedEntriesAreEvictedAtTheConfiguredBound() {
        val cache = ChunkSummaryCache()
        val summaries = listOf(NativeChunkColumnSummary(0, 0, null, 0L))
        val first = ChunkSummaryCache.Key("minecraft:overworld", 0, 0)
        cache.publish(first, 1, 1, summaries)
        repeat(ChunkSummaryCache.MAX_ENTRIES) { index ->
            cache.publish(
                ChunkSummaryCache.Key("minecraft:overworld", index + 1, 0),
                1,
                1,
                summaries,
            )
        }

        assertEquals(ChunkSummaryCache.MAX_ENTRIES, cache.size())
        assertNull(cache.get(first, generation = 1, mutationEpoch = 1))
    }

    @Test
    fun invalidationIsScopedAndDimensionUnloadRemovesOnlyItsEntries() {
        val cache = ChunkSummaryCache()
        val first = ChunkSummaryCache.Key("minecraft:overworld", 0, 0)
        val second = ChunkSummaryCache.Key("minecraft:the_nether", 0, 0)
        val summaries = listOf(NativeChunkColumnSummary(0, 0, null, 0L))

        cache.publish(first, 1, 1, summaries)
        cache.publish(second, 1, 1, summaries)
        assertTrue(cache.invalidate(first))
        assertFalse(cache.invalidate(first))
        cache.invalidateDimension("minecraft:the_nether")
        assertEquals(0, cache.size())
    }
}
