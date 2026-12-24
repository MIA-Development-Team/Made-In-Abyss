package com.altnoir.mementoinabyss.impl.lod.server;

import com.altnoir.mementoinabyss.infrastructure.worldgen.lighting.RegionalSkyLight;
import com.altnoir.mementoinabyss.infrastructure.worldgen.lighting.RegionalSkyLightStorage;
import java.util.Arrays;
import java.util.BitSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.LightLayer;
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

    Layers calculate(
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
        return Layers.capture(engine, center, height);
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

    /** Index 0 and the last index are the light engine's two padding sections. */
    static final class Layers {
        private final DataLayer[] sky, block;

        Layers(int count) {
            sky = new DataLayer[count + 2];
            block = new DataLayer[count + 2];
        }

        boolean read(CompoundTag tag, int y) {
            if (tag.contains("SkyLight")) {
                byte[] data = tag.getByteArray("SkyLight").orElse(null);
                if (data == null || data.length != DataLayer.SIZE) return false;
                sky[y + 1] = new DataLayer(data);
            }
            if (tag.contains("BlockLight")) {
                byte[] data = tag.getByteArray("BlockLight").orElse(null);
                if (data == null || data.length != DataLayer.SIZE) return false;
                block[y + 1] = new DataLayer(data);
            }
            return true;
        }

        boolean complete(LevelChunkSection[] blocks, boolean hasSky, boolean saved) {
            for (int i = blocks.length - 1; i >= 0; i--) {
                var part = blocks[i];
                if (part == null || part.hasOnlyAir()) continue;
                // Saves omit all-zero layers. A non-air section is allocated by vanilla,
                // so it cannot inherit a lit plane like an unallocated air section.
                if (hasSky && sky[i + 1] == null) {
                    if (!saved || skyAtOrAbove(i + 2) == null) return false;
                    sky[i + 1] = new DataLayer();
                }
                if (block[i + 1] == null
                        && part.maybeHas(
                                state ->
                                        state.hasDynamicLightEmission()
                                                || state.getLightEmission(
                                                                EmptyBlockGetter.INSTANCE,
                                                                BlockPos.ZERO)
                                                        > 0)) return false;
            }
            return true;
        }

        private @Nullable DataLayer skyAtOrAbove(int index) {
            while (index < sky.length && sky[index] == null) index++;
            return index == sky.length ? null : sky[index];
        }

        // Unallocated air sections receive no callback of their own when the plane above changes.
        void includeInheritedSky(BitSet dirty) {
            for (int i = sky.length - 4; i >= 0; i--)
                if (dirty.get(i + 1) && sky[i + 1] == null) dirty.set(i);
        }

        static Layers capture(LevelLightEngine engine, ChunkPos pos, LevelHeightAccessor height) {
            var layers = new Layers(height.getSectionsCount());
            var sky = engine.getLayerListener(LightLayer.SKY);
            var block = engine.getLayerListener(LightLayer.BLOCK);
            for (int i = 0; i < layers.sky.length; i++) {
                var section = SectionPos.of(pos, height.getMinSectionY() + i - 1);
                var s = sky.getDataLayerData(section);
                var b = block.getDataLayerData(section);
                if (s != null) layers.sky[i] = s.copy();
                if (b != null) layers.block[i] = b.copy();
            }
            return layers;
        }

        // SkyLightSectionStorage inherits the bottom plane of the next layer above a gap.
        // A missing block-light layer is dark. Neither rule depends on the LOD geometry.
        byte[] pack(
                int section,
                boolean hasSky,
                RegionalSkyLight.@Nullable Region region,
                ChunkPos pos) {
            boolean bottom = section == 0, top = section == sky.length - 3;
            byte[] out = new byte[4096 + (bottom ? 256 : 0) + (top ? 256 : 0)];
            write(out, 0, section + 1, 0, 16, hasSky);
            if (bottom) write(out, 4096, 0, 15, 1, hasSky);
            if (top) write(out, out.length - 256, sky.length - 1, 0, 1, hasSky);
            if (hasSky && region != null && !region.isFullyLitChunk(pos.x(), pos.z())) {
                for (int i = 0; i < 256; i++) {
                    int cap =
                            region.maxSkyLight(
                                            pos.getMinBlockX() + (i & 15),
                                            pos.getMinBlockZ() + (i >> 4))
                                    << 4;
                    for (int j = i; j < out.length; j += 256)
                        out[j] = (byte) (Math.min(cap, out[j] & 240) | (out[j] & 15));
                }
            }
            return out;
        }

        private void write(byte[] out, int dest, int section, int y, int rows, boolean hasSky) {
            DataLayer s = skyAtOrAbove(section), b = block[section];
            if (b == null && (!hasSky || s == null || s.isDefinitelyHomogenous())) {
                int value = !hasSky ? 0 : s == null ? 15 : s.get(0, 0, 0);
                Arrays.fill(out, dest, dest + rows * 256, (byte) (value << 4));
                return;
            }
            for (int dy = 0; dy < rows; dy++) {
                for (int z = 0; z < 16; z++)
                    for (int x = 0; x < 16; x++) {
                        int skyLight =
                                !hasSky
                                        ? 0
                                        : s == null
                                                ? 15
                                                : s.get(x, sky[section] != null ? y + dy : 0, z);
                        int blockLight = b == null ? 0 : b.get(x, y + dy, z);
                        out[dest++] = (byte) (skyLight << 4 | blockLight);
                    }
            }
        }
    }
}
