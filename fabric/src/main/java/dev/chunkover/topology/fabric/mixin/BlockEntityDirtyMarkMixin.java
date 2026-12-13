package dev.chunkover.topology.fabric.mixin;

import dev.chunkover.topology.fabric.TopologyFabricEntrypoint;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Observes explicit BlockEntity dirty marks as a conservative invalidation hint.
 *
 * This does not prove that every mutation calls setChanged(), and therefore
 * must never be treated as complete BlockEntity revision coverage.
 */
@Mixin(BlockEntity.class)
abstract class BlockEntityDirtyMarkMixin {
    @Inject(method = "setChanged", at = @At("HEAD"))
    private void topology$onSetChanged(CallbackInfo callbackInfo) {
        BlockEntity blockEntity = (BlockEntity) (Object) this;
        if (blockEntity.getLevel() instanceof ServerLevel serverLevel) {
            TopologyFabricEntrypoint.onBlockEntityMarkedChanged(
                serverLevel,
                blockEntity.getBlockPos()
            );
        }
    }
}
