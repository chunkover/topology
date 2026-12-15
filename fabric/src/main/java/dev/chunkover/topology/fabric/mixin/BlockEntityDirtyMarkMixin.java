package dev.chunkover.topology.fabric.mixin;

import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Declares BlockEntity as an explicit Mixin target so the config plugin can
 * apply Topology's allowlisted ASM transformation before Mixin application.
 * The actual dirty-mark callback is inserted by the ASM pipeline.
 */
@Mixin(BlockEntity.class)
abstract class BlockEntityDirtyMarkMixin {
}
