package dev.chunkover.topology.fabric

import dev.chunkover.topology.loader.TopologyClassTransformer

/**
 * Shared transformation registry used by the early Mixin bootstrap hook.
 *
 * The registry is created without touching Minecraft classes so it is safe
 * to initialize while Mixin is loading configuration, before mod entrypoints.
 */
public object TopologyMixinTransformRegistry {
    @JvmField
    public val TRANSFORMER: TopologyClassTransformer = TopologyClassTransformer()
}
