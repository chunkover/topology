package dev.chunkover.topology.fabric;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;

/**
 * Stable Java bridge called by Topology's ASM-injected BlockEntity#setChanged
 * hook. The bridge keeps Minecraft-specific checks out of the transformation
 * implementation and treats client-side notifications as irrelevant.
 */
public final class TopologyBlockEntityHooks {
    private TopologyBlockEntityHooks() {}

    public static void onSetChanged(BlockEntity blockEntity) {
        if (blockEntity.getLevel() instanceof ServerLevel serverLevel) {
            TopologyFabricEntrypoint.onBlockEntityMarkedChanged(
                serverLevel,
                blockEntity.getBlockPos()
            );
        }
    }
}
