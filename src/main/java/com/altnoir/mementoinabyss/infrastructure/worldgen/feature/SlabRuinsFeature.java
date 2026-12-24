package com.altnoir.mementoinabyss.infrastructure.worldgen.feature;

import com.altnoir.mementoinabyss.infrastructure.data.MiaArchaeologyLoot;
import com.altnoir.mementoinabyss.infrastructure.worldgen.biome.TheAbyssBiomeSource;
import com.altnoir.mementoinabyss.init.MiaBlocks;
import com.altnoir.mementoinabyss.init.MiaTags;
import com.mojang.serialization.Codec;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.QuartPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import org.jspecify.annotations.Nullable;

public final class SlabRuinsFeature extends Feature<SlabRuinsConfiguration> {
    public SlabRuinsFeature(Codec<SlabRuinsConfiguration> codec) {
        super(codec);
    }

    @Override
    public boolean place(FeaturePlaceContext<SlabRuinsConfiguration> context) {
        WorldGenLevel level = context.level();
        RandomSource random = context.random();
        BlockPos origin = findFloor(level, context.origin());
        if (origin == null) return false;

        Predicate<BlockState> canReplace = Feature.isReplaceable(BlockTags.FEATURES_CANNOT_REPLACE);
        if (!hasSupportedFoundation(level, origin, canReplace)) return false;
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        SlabRuinsConfiguration config = context.config();
        for (int x = 0; x < 2; x++) {
            for (int z = 0; z < 2; z++) {
                cursor.set(origin.getX() + x, origin.getY(), origin.getZ() + z);
                if (level.isEmptyBlock(cursor)) {
                    safeSetBlock(
                            level,
                            cursor,
                            config.slabStateProvider().getState(level, random, cursor),
                            canReplace);
                }
                cursor.move(0, -1, 0);
                safeSetBlock(
                        level,
                        cursor,
                        config.blockStateProvider().getState(level, random, cursor),
                        canReplace);
            }
        }

        for (int attempt = 0; attempt < 3; attempt++) {
            if (random.nextFloat() >= 0.5F) continue;
            int offsetX = random.nextInt(4) - 1;
            int offsetZ = random.nextInt(4) - 1;
            if (offsetX >= 0 && offsetX <= 1 && offsetZ >= 0 && offsetZ <= 1) continue;
            cursor.set(origin.getX() + offsetX, origin.getY(), origin.getZ() + offsetZ);
            BlockPos below = cursor.below();
            if (level.isInsideBuildHeight(cursor)
                    && level.ensureCanWrite(cursor)
                    && level.isEmptyBlock(cursor)
                    && level.getBlockState(below).isFaceSturdy(level, below, Direction.UP)) {
                safeSetBlock(
                        level,
                        cursor,
                        config.slabStateProvider().getState(level, random, cursor),
                        canReplace);
            }
        }

        BlockPos suspiciousPos = origin.offset(random.nextInt(2), -1, random.nextInt(2));
        safeSetBlock(
                level,
                suspiciousPos,
                MiaBlocks.SUSPICIOUS_ABYSS_ANDESITE.get().defaultBlockState(),
                canReplace);
        var brushable = BlockEntityType.BRUSHABLE_BLOCK.getBlockEntity(level, suspiciousPos);
        if (brushable == null) return false;
        var serverLevel = level.getLevel();
        var generator = serverLevel.getChunkSource().getGenerator();
        var loot = MiaArchaeologyLoot.ABYSS_RUINS;
        if (generator.getBiomeSource() instanceof TheAbyssBiomeSource source) {
            var depth = serverLevel.getChunkSource().randomState().sampler().depth();
            float value =
                    (float)
                            depth.compute(
                                    new DensityFunction.SinglePointContext(
                                            QuartPos.toBlock(
                                                    QuartPos.fromBlock(suspiciousPos.getX())),
                                            QuartPos.toBlock(
                                                    QuartPos.fromBlock(suspiciousPos.getY())),
                                            QuartPos.toBlock(
                                                    QuartPos.fromBlock(suspiciousPos.getZ()))));
            long quantized = Climate.quantizeCoord(value);
            if (quantized >= Climate.quantizeCoord(source.definition().layer1MaxDepth())
                    && quantized < Climate.quantizeCoord(source.definition().invertedMinDepth())) {
                loot = MiaArchaeologyLoot.LAYER2_RUINS;
            }
        }
        brushable.setLootTable(loot, suspiciousPos.asLong());
        return true;
    }

    private static boolean hasSupportedFoundation(
            WorldGenLevel level, BlockPos origin, Predicate<BlockState> canReplace) {
        for (int x = 0; x < 2; x++) {
            for (int z = 0; z < 2; z++) {
                BlockPos top = origin.offset(x, 0, z);
                BlockPos foundation = top.below();
                BlockPos support = foundation.below();
                if (!level.isInsideBuildHeight(support)
                        || !level.ensureCanWrite(top)
                        || !level.ensureCanWrite(foundation)
                        || !level.isEmptyBlock(top)) return false;
                BlockState state = level.getBlockState(foundation);
                if (!canReplace.test(state)
                        || state.hasBlockEntity()
                        || !state.getFluidState().isEmpty()
                        || !state.isFaceSturdy(level, foundation, Direction.UP)
                        || !level.getBlockState(support)
                                .isFaceSturdy(level, support, Direction.UP)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static @Nullable BlockPos findFloor(WorldGenLevel level, BlockPos start) {
        BlockPos.MutableBlockPos cursor = start.mutable();
        int minimumY = level.getMinY() + 5;
        while (cursor.getY() > minimumY) {
            if (level.isEmptyBlock(cursor)) {
                BlockState floor = level.getBlockState(cursor.below());
                if (floor.is(BlockTags.DIRT)
                        || floor.is(BlockTags.GRASS_BLOCKS)
                        || floor.is(MiaTags.Blocks.BASE_STONE_ABYSS.tag)) {
                    return cursor.immutable();
                }
            }
            cursor.move(0, -1, 0);
        }
        return null;
    }
}
