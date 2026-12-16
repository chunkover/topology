package dev.chunkover.topology.fabric;

import java.lang.reflect.Method;
import java.util.Set;
import java.util.List;

import dev.chunkover.topology.loader.BlockEntityMembershipRevision;
import dev.chunkover.topology.loader.ChunkSnapshotRevision;
import dev.chunkover.topology.loader.ChunkRevisionComponent;
import dev.chunkover.topology.loader.OwnerThreadCommitProtocol;
import dev.chunkover.topology.loader.OwnerThreadCommitResult;

import net.fabricmc.fabric.api.gametest.v1.CustomTestMethodInvoker;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.chunk.LevelChunk;

/**
 * Exercises the real Fabric chunk adapter inside a running Minecraft server.
 *
 * These tests exercise block-state capture and conservative Block Entity
 * membership / lifecycle invalidation. They do not imply complete coverage
 * of transient Block Entity state, fluids, entities, or other revision domains.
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
    public void capturesAndAtomicallyRevalidatesLoadedRegionChunks(GameTestHelper helper) {
        var level = helper.getLevel();
        int regionSize = 8;
        int baseChunkX = Math.floorDiv(helper.absolutePos(new BlockPos(1, 1, 1)).getX() >> 4, regionSize) * regionSize;
        int baseChunkZ = Math.floorDiv(helper.absolutePos(new BlockPos(1, 1, 1)).getZ() >> 4, regionSize) * regionSize;
        LevelChunk first = level.getChunkAt(new BlockPos(baseChunkX * 16, level.getMinY(), baseChunkZ * 16));
        LevelChunk second = level.getChunkAt(new BlockPos((baseChunkX + 1) * 16, level.getMinY(), baseChunkZ * 16));

        FabricRegionCaptureSession session = FabricRegionSnapshotAdapter.INSTANCE.beginCapture(
            level,
            List.of(
                new kotlin.Pair<>(second.getPos().x(), second.getPos().z()),
                new kotlin.Pair<>(first.getPos().x(), first.getPos().z())
            ),
            regionSize,
            Math.floorDiv(baseChunkX, regionSize),
            Math.floorDiv(baseChunkZ, regionSize)
        );
        var firstProgress = session.pump(
            level,
            1,
            5_000_000L,
            (chunkX, chunkZ) -> level.getChunkSource().getChunkNow(chunkX, chunkZ),
            (chunkX, chunkZ) -> 1L,
            (chunkX, chunkZ) -> 1L
        );
        helper.assertTrue(firstProgress.getProcessedChunks() == 1,
            "region capture must respect its per-pump chunk allowance");
        var secondProgress = session.pump(
            level,
            1,
            5_000_000L,
            (chunkX, chunkZ) -> level.getChunkSource().getChunkNow(chunkX, chunkZ),
            (chunkX, chunkZ) -> 1L,
            (chunkX, chunkZ) -> 1L
        );
        helper.assertTrue(secondProgress.getState() == FabricRegionCaptureState.COMPLETE,
            "incremental capture must complete after all chunks are copied");
        FabricRegionCapture capture = session.result();
        helper.assertTrue(capture != null && capture.getChunks().size() == 2,
            "completed region capture must retain both detached chunks");

        FabricRegionValidationSession validation = new FabricRegionValidationSession(capture);
        int[] validatedChunks = {0};
        helper.assertTrue(
            validation.validateNext(source -> {
                validatedChunks[0]++;
                return true;
            }) == dev.chunkover.topology.loader.WorkloadValidationResult.DEFERRED,
            "region validation must defer after checking only one contributor"
        );
        helper.assertTrue(validatedChunks[0] == 1,
            "one validation pass must inspect at most one chunk");
        helper.assertTrue(
            validation.validateNext(source -> {
                validatedChunks[0]++;
                return true;
            }) == dev.chunkover.topology.loader.WorkloadValidationResult.CURRENT,
            "region validation must become current only after every contributor passes"
        );
        helper.assertTrue(validatedChunks[0] == 2,
            "the final validation pass must inspect the remaining contributor");
        helper.assertTrue(capture.getChunks().get(0).getChunkX() == baseChunkX,
            "region capture must sort chunks by Z then X");
        helper.assertTrue(
            FabricRegionSnapshotAdapter.INSTANCE.matches(
                level,
                capture,
                (chunkX, chunkZ) -> level.getChunkSource().getChunkNow(chunkX, chunkZ),
                (chunkX, chunkZ) -> 1L,
                null
            ),
            "an unchanged loaded region must match its captured revisions"
        );

        helper.assertTrue(
            !FabricRegionSnapshotAdapter.INSTANCE.matches(
                level,
                capture,
                (chunkX, chunkZ) -> level.getChunkSource().getChunkNow(chunkX, chunkZ),
                (chunkX, chunkZ) -> 1L,
                (chunkX, chunkZ) -> chunkX == baseChunkX ? 2L : 1L
            ),
            "an observed mutation epoch change must invalidate the region even when block-state IDs are unchanged"
        );

        helper.assertTrue(
            !FabricRegionSnapshotAdapter.INSTANCE.matches(
                level,
                capture,
                (chunkX, chunkZ) -> level.getChunkSource().getChunkNow(chunkX, chunkZ),
                (chunkX, chunkZ) -> chunkX == baseChunkX + 1 ? 2L : 1L,
                null
            ),
            "a new load generation in any contributing chunk must invalidate the whole region"
        );

        BlockPos changedPosition = new BlockPos((baseChunkX + 1) * 16 + 1, level.getMinY() + 1, baseChunkZ * 16 + 1);
        level.setBlockAndUpdate(changedPosition, Blocks.STONE.defaultBlockState());
        helper.assertTrue(
            !FabricRegionSnapshotAdapter.INSTANCE.matches(
                level,
                capture,
                (chunkX, chunkZ) -> level.getChunkSource().getChunkNow(chunkX, chunkZ),
                (chunkX, chunkZ) -> 1L
            ),
            "a change in any contributing chunk must invalidate the entire region capture"
        );
        helper.succeed();
    }

    @GameTest
    public void finalRegionValidationRejectsMutationAfterStagedPreflight(GameTestHelper helper) {
        var level = helper.getLevel();
        BlockPos anchor = helper.absolutePos(new BlockPos(1, 1, 1));
        int baseChunkX = Math.floorDiv(anchor.getX() >> 4, 8) * 8;
        int baseChunkZ = Math.floorDiv(anchor.getZ() >> 4, 8) * 8;
        LevelChunk first = level.getChunkAt(new BlockPos(baseChunkX * 16, level.getMinY(), baseChunkZ * 16));
        LevelChunk second = level.getChunkAt(new BlockPos((baseChunkX + 1) * 16, level.getMinY(), baseChunkZ * 16));
        FabricRegionCaptureSession session = FabricRegionSnapshotAdapter.INSTANCE.beginCapture(
            level,
            List.of(
                new kotlin.Pair<>(first.getPos().x(), first.getPos().z()),
                new kotlin.Pair<>(second.getPos().x(), second.getPos().z())
            ),
            8,
            Math.floorDiv(baseChunkX, 8),
            Math.floorDiv(baseChunkZ, 8)
        );
        var progress = session.pump(
            level,
            2,
            10_000_000L,
            (x, z) -> level.getChunkSource().getChunkNow(x, z),
            (x, z) -> 1L,
            (x, z) -> 1L
        );
        helper.assertTrue(progress.getState() == FabricRegionCaptureState.COMPLETE,
            "the fixture region must be captured before staged validation");

        FabricRegionCapture capture = session.result();
        helper.assertTrue(capture != null, "completed capture must be available");
        FabricRegionValidationSession validation = new FabricRegionValidationSession(capture);
        helper.assertTrue(
            validation.validateNext(source -> true) == dev.chunkover.topology.loader.WorkloadValidationResult.DEFERRED,
            "the first contributor must pass staged validation");
        BlockPos changed = new BlockPos(baseChunkX * 16 + 2, level.getMinY() + 1, baseChunkZ * 16 + 2);
        level.setBlockAndUpdate(changed, Blocks.STONE.defaultBlockState());
        helper.assertTrue(
            validation.validateNext(source -> true) == dev.chunkover.topology.loader.WorkloadValidationResult.CURRENT,
            "the remaining contributor may pass its own staged check");
        helper.assertTrue(
            !FabricRegionSnapshotAdapter.INSTANCE.matches(
                level,
                capture,
                (x, z) -> level.getChunkSource().getChunkNow(x, z),
                (x, z) -> 1L,
                null
            ),
            "the final exact all-chunk scan must reject a mutation to an earlier contributor after its staged check");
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

    @GameTest
    public void detectsObservedDirtyMarkForLiveBlockEntity(GameTestHelper helper) {
        BlockPos localChest = new BlockPos(4, 1, 4);
        helper.setBlock(localChest, Blocks.CHEST);

        BlockPos absoluteChest = helper.absolutePos(localChest);
        LevelChunk chunk = helper.getLevel().getChunkAt(absoluteChest);
        BlockEntityMembershipRevision revision =
            TopologyFabricEntrypoint.captureBlockEntityMembershipRevision(helper.getLevel(), chunk);
        helper.assertTrue(revision != null,
            "the loaded GameTest chunk must have a tracked Block Entity revision");

        BlockEntity blockEntity = chunk.getBlockEntity(absoluteChest);
        helper.assertTrue(blockEntity instanceof ChestBlockEntity,
            "chest fixture must have a live ChestBlockEntity");
        ((ChestBlockEntity) blockEntity).setItem(0, new ItemStack(Blocks.STONE));

        helper.assertTrue(
            !TopologyFabricEntrypoint.matchesBlockEntityMembershipRevision(
                helper.getLevel(), chunk, revision
            ),
            "an observed BlockEntity#setChanged must invalidate its captured revision"
        );
        helper.succeed();
    }

    @GameTest
    public void ownerThreadCommitRejectsChangedBlockEntityRevision(GameTestHelper helper) {
        BlockPos localChest = new BlockPos(5, 1, 5);
        helper.setBlock(localChest, Blocks.CHEST);

        BlockPos absoluteChest = helper.absolutePos(localChest);
        LevelChunk chunk = helper.getLevel().getChunkAt(absoluteChest);
        BlockEntityMembershipRevision blockEntityRevision =
            TopologyFabricEntrypoint.captureBlockEntityMembershipRevision(helper.getLevel(), chunk);
        helper.assertTrue(blockEntityRevision != null,
            "the loaded GameTest chunk must have a tracked Block Entity revision");

        BlockEntity blockEntity = chunk.getBlockEntity(absoluteChest);
        helper.assertTrue(blockEntity instanceof ChestBlockEntity,
            "chest fixture must have a live ChestBlockEntity");
        ((ChestBlockEntity) blockEntity).setItem(0, new ItemStack(Blocks.STONE));

        OwnerThreadCommitProtocol protocol =
            new OwnerThreadCommitProtocol(Thread.currentThread());
        boolean[] published = { false };
        OwnerThreadCommitResult result = protocol.commitIfCurrent(
            new ChunkSnapshotRevision(1L, new int[] { 42 }),
            () -> 1L,
            () -> new int[] { 42 },
            Set.of(ChunkRevisionComponent.BLOCK_STATES),
            () -> TopologyFabricEntrypoint.matchesBlockEntityMembershipRevision(
                helper.getLevel(), chunk, blockEntityRevision
            ),
            () -> published[0] = true
        );

        helper.assertTrue(result == OwnerThreadCommitResult.STALE,
            "an observed Block Entity dirty mark must reject owner-thread publication");
        helper.assertTrue(!published[0],
            "the publication action must not run when the additional revision is stale");
        helper.succeed();
    }

    @GameTest
    public void setChangedMixinAdvancesObservedBlockEntityEpoch(GameTestHelper helper) {
        BlockPos localChest = new BlockPos(3, 1, 3);
        helper.setBlock(localChest, Blocks.CHEST);

        BlockPos absoluteChest = helper.absolutePos(localChest);
        LevelChunk chunk = helper.getLevel().getChunkAt(absoluteChest);
        String dimension = helper.getLevel().dimension().identifier().toString();
        int chunkX = chunk.getPos().x();
        int chunkZ = chunk.getPos().z();
        long before = requireEpoch(helper, dimension, chunkX, chunkZ);

        BlockEntity blockEntity = chunk.getBlockEntity(absoluteChest);
        helper.assertTrue(blockEntity != null, "chest fixture must have a live Block Entity");
        blockEntity.setChanged();

        Long after = TopologyFabricEntrypoint.observedBlockEntityEpoch(
            helper.getLevel().getServer(), dimension, chunkX, chunkZ
        );
        helper.assertTrue(after != null && after.longValue() != before,
            "BlockEntity#setChanged must advance the tracked chunk epoch through the Mixin");
        helper.succeed();
    }

    @GameTest
    public void levelChunkSetBlockStateMixinAdvancesObservedMutationEpoch(GameTestHelper helper) {
        var level = helper.getLevel();
        BlockPos absolutePosition = helper.absolutePos(new BlockPos(6, 1, 6));
        LevelChunk chunk = level.getChunkAt(absolutePosition);
        String dimension = level.dimension().identifier().toString();
        int chunkX = chunk.getPos().x();
        int chunkZ = chunk.getPos().z();

        Long before = TopologyFabricEntrypoint.observedBlockStateMutationEpoch(
            level.getServer(), dimension, chunkX, chunkZ
        );
        helper.assertTrue(before != null,
            "GameTest chunk must have an active block-state mutation epoch");

        level.setBlockAndUpdate(absolutePosition, Blocks.STONE.defaultBlockState());

        Long after = TopologyFabricEntrypoint.observedBlockStateMutationEpoch(
            level.getServer(), dimension, chunkX, chunkZ
        );
        helper.assertTrue(after != null && !after.equals(before),
            "LevelChunk#setBlockState must advance the observed mutation epoch through the ASM hook");
        helper.succeed();
    }

    @GameTest
    public void rejectsRegionCaptureWhenObservedEpochChangesDuringCopy(GameTestHelper helper) {
        var level = helper.getLevel();
        BlockPos position = helper.absolutePos(new BlockPos(7, 1, 7));
        LevelChunk chunk = level.getChunkAt(position);
        int chunkX = chunk.getPos().x();
        int chunkZ = chunk.getPos().z();
        FabricRegionCaptureSession session = FabricRegionSnapshotAdapter.INSTANCE.beginCapture(
            level,
            List.of(new kotlin.Pair<>(chunkX, chunkZ)),
            8,
            Math.floorDiv(chunkX, 8),
            Math.floorDiv(chunkZ, 8)
        );
        int[] epochReads = {0};
        var progress = session.pump(
            level,
            1,
            5_000_000L,
            (x, z) -> level.getChunkSource().getChunkNow(x, z),
            (x, z) -> 1L,
            (x, z) -> ++epochReads[0] == 1 ? 10L : 11L
        );
        helper.assertTrue(epochReads[0] == 2,
            "capture must read the observed mutation epoch both before and after copying");
        helper.assertTrue(progress.getState() == FabricRegionCaptureState.STALE,
            "capture must be rejected when the observed mutation epoch changes during copying");
        helper.assertTrue(session.result() == null,
            "a stale capture must never expose a detached region snapshot");
        helper.succeed();
    }

    private static long requireEpoch(
        GameTestHelper helper, String dimension, int chunkX, int chunkZ
    ) {
        Long epoch = TopologyFabricEntrypoint.observedBlockEntityEpoch(
            helper.getLevel().getServer(), dimension, chunkX, chunkZ
        );
        helper.assertTrue(epoch != null, "GameTest chunk must have an active Block Entity epoch");
        return epoch == null ? -1L : epoch.longValue();
    }

    @Override
    public void invokeTestMethod(GameTestHelper helper, Method method) throws ReflectiveOperationException {
        method.invoke(this, helper);
    }
}
