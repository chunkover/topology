package dev.chunkover.topology.fabric.mixin;

import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Declares LevelChunk as an explicit target for the allowlisted ASM hook.
 * The actual mutation notification is inserted by Topology's transformer.
 */
@Mixin(LevelChunk.class)
abstract class LevelChunkMutationTargetMixin {
}
