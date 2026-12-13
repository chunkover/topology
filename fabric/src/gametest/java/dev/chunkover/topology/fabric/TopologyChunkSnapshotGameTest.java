package dev.chunkover.topology.fabric;

import java.lang.reflect.Method;

import dev.chunkover.topology.loader.BlockEntityMembershipRevision;

import net.fabricmc.fabric.api.gametest.v1.CustomTestMethodInvoker;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.LevelChunk;

/**
 * Exercises the real Fabric chunk adapter inside a running Minecraft server.
 *
 * This intentionally tests only block-state snapshot capture. It does not
 * imply Block Entity, fluid, entity, or other revision coverage.
 */
public final class TopologyChunkSnapshotGameTest implements CustomTestMethodInvoker {
    @GameTest
    public void capturesRealChunkBlockStateIds(GameTestHelper helper) {
        BlockPos localStone = new BlockPos(1, 1, 1);
        helper.setBlock(localStone, Blocks.STONE);

        BlockPos absoluteStone = helper.absolutePos(localStone);
        LevelChunk chunk = helper.getLevel().getChunkAt(absoluteStone);
        int[] snapshot = FabricChunkSnapshotAdapter.INSTANCE.capture(helper.getLevel(), chunk);

        int minY = helper.getLevel().getMinY();
        int yOffset = absoluteStone.getY() - minY;
        int localX = Math.floorMod(absoluteStone.getX(), 16);
        int localZ = Math.floorMod(absoluteStone.getZ(), 16);
        int expectedIndex = Math.addExact(
            Math.multiplyExact(yOffset, 16 * 16),
            Math.addExact(Math.multiplyExact(localZ, 16), localX)
        );
        int expectedStateId = Block.getId(chunk.getBlockState(absoluteStone));

        helper.assertTrue(snapshot.length == 16 * 16 * helper.getLevel().getHeight(),
            "snapshot must contain every block-state cell in the world's build height");
        helper.assertTrue(snapshot[expectedIndex] == expectedStateId,
            "snapshot must preserve the real block-state ID at the placed stone position");
        helper.assertTrue(expectedStateId == Block.getId(Blocks.STONE.defaultBlockState()),
            "the test fixture must resolve to the vanilla stone state");
        helper.succeed();
    }

    @GameTest
    public void detectsRealBlockEntityMembershipChanges(GameTestHelper helper) {
        BlockPos localChest = new BlockPos(2, 1, 2);
        helper.setBlock(localChest, Blocks.CHEST);

        BlockPos absoluteChest = helper.absolutePos(localChest);
        LevelChunk chunk = helper.getLevel().getChunkAt(absoluteChest);
        BlockEntityMembershipRevision revision =
            FabricBlockEntityMembershipAdapter.INSTANCE.capture(helper.getLevel(), chunk, 1L);

        helper.assertTrue(
            FabricBlockEntityMembershipAdapter.INSTANCE.matches(
                helper.getLevel(), chunk, revision, 1L
            ),
            "unchanged chest membership must match its captured revision"
        );

        helper.setBlock(localChest, Blocks.AIR);
        helper.assertTrue(
            !FabricBlockEntityMembershipAdapter.INSTANCE.matches(
                helper.getLevel(), chunk, revision, 1L
            ),
            "removing a chest must invalidate the captured block-entity membership"
        );
        helper.succeed();
    }

    @Override
    public void invokeTestMethod(GameTestHelper helper, Method method) throws ReflectiveOperationException {
        method.invoke(this, helper);
    }
}
