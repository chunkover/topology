package dev.chunkover.topology.fabric;

import net.minecraft.world.level.chunk.LevelChunk;

/**
 * Stable bridge for the allowlisted LevelChunk#setBlockState ASM hook.
 * This is an observed mutation hint only; exact snapshot validation remains
 * mandatory because not every block-state write path is covered.
 */
public final class TopologyBlockStateHooks {
    private TopologyBlockStateHooks() {}

    public static void onSetBlockState(LevelChunk chunk) {
        TopologyFabricEntrypoint.onBlockStateMutationObserved(chunk);
    }
}
