package dev.chunkover.topology.loader

/**
 * Bootstrap entry point for the Topology loader.
 *
 * Minecraft-version-specific discovery, lifecycle hooks, and class
 * transformation are intentionally not implemented until the initial
 * Minecraft/Java/mappings target is selected.
 */
public object TopologyLoader {
    public const val NAME: String = "Topology"
    public const val VERSION: String = "0.1.0-SNAPSHOT"

    /** Returns a concise runtime identity for diagnostics and smoke tests. */
    public fun identity(): String = "$NAME $VERSION"
}
