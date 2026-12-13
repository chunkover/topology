package dev.chunkover.topology.loader

import kotlin.test.Test
import kotlin.test.assertEquals

class TopologyLoaderTest {
    @Test
    fun exposesLoaderIdentity() {
        assertEquals("Topology 0.1.0-SNAPSHOT", TopologyLoader.identity())
    }
}
