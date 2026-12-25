package com.altnoir.mementoinabyss.impl.lod.server;

import com.altnoir.mementoinabyss.impl.lod.LodLightLayers;
import com.altnoir.mementoinabyss.infrastructure.worldgen.lighting.RegionalSkyLight;
import com.altnoir.mementoinabyss.infrastructure.worldgen.lighting.RegionalSkyLightStorage;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.ticks.ProtoChunkTicks;
import org.jspecify.annotations.Nullable;

/** Worker-local vanilla light engine. Only immutable chunk snapshots are visible to it. */
final class LodLighting implements LightChunkGetter, BlockGetter, RegionalSkyLightStorage {
    private final ProtoChunk[] chunks = new ProtoChunk[9];
    private final ChunkPos center;
    private final LevelHeightAccessor height;
    private final RegionalSkyLight.@Nullable Region region;

    LodLighting(
            ChunkPos center, LevelHeightAccessor height, RegionalSkyLight.@Nullable Region region) {
        this.center = center;
        this.height = height;
        this.region = region;
    }

    LodLightLayers calculate(
            LevelChunkSection[][] terrain, PalettedContainerFactory palettes, boolean sky) {
        var engine = new LevelLightEngine(this, true, sky);
        for (int i = 0; i < chunks.length; i++) {
            var pos = new ChunkPos(center.x() + i % 3 - 1, center.z() + i / 3 - 1);
            var chunk =
                    new ProtoChunk(
                            pos,
                            UpgradeData.EMPTY,
                            terrain[i],
                            new ProtoChunkTicks<>(),
                            new ProtoChunkTicks<>(),
                            height,
                            palettes,
                            null);
            chunks[i] = chunk;
            chunk.initializeLightSources();
            chunk.setLightEngine(engine);
            for (int s = 0; s < chunk.getSectionsCount(); s++) {
                if (!chunk.getSection(s).hasOnlyAir())
                    engine.updateSectionStatus(SectionPos.of(pos, getMinSectionY() + s), false);
            }
        }
        // All sky source columns must be known before seeding either layer.
        for (var chunk : chunks) engine.propagateLightSources(chunk.getPos());
        while (engine.hasLightWork()) engine.runLightUpdates();
        return LodLightLayers.capture(engine, center, height);
    }

    @Override
    public @Nullable ProtoChunk getChunkForLighting(int x, int z) {
        int dx = x - center.x(), dz = z - center.z();
        return Math.abs(dx) > 1 || Math.abs(dz) > 1 ? null : chunks[(dz + 1) * 3 + dx + 1];
    }

    @Override
    public BlockGetter getLevel() {
        return this;
    }

    @Override
    public int getHeight() {
        return height.getHeight();
    }

    @Override
    public int getMinY() {
        return height.getMinY();
    }

    @Override
    public RegionalSkyLight.@Nullable Region mia$getSkyLightRegion() {
        return region;
    }

    @Override
    public BlockState getBlockState(BlockPos pos) {
        var chunk = getChunkForLighting(pos.getX() >> 4, pos.getZ() >> 4);
        return chunk == null ? Blocks.BEDROCK.defaultBlockState() : chunk.getBlockState(pos);
    }

    @Override
    public FluidState getFluidState(BlockPos pos) {
        return getBlockState(pos).getFluidState();
    }

    @Override
    public @Nullable BlockEntity getBlockEntity(BlockPos pos) {
        return null;
    }
}
