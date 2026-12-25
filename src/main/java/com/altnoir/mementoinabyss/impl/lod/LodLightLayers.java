package com.altnoir.mementoinabyss.impl.lod;

import com.altnoir.mementoinabyss.infrastructure.worldgen.lighting.RegionalSkyLight;
import java.util.Arrays;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.jspecify.annotations.Nullable;

/** Index 0 and the last index are the light engine's two padding sections. */
public final class LodLightLayers {
    private final DataLayer[] sky, block;

    public LodLightLayers(int count) {
        sky = new DataLayer[count + 2];
        block = new DataLayer[count + 2];
    }

    public boolean read(CompoundTag tag, int y) {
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

    public boolean complete(LevelChunkSection[] blocks, boolean hasSky, boolean saved) {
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

    /** Block changes also affect fluid surfaces below. Sky light is inherited until
     * the next allocated plane. Chunk lifecycle events invalidate every height. */
    public static int firstAffected(
            Level level, long chunk, int index, @Nullable LightLayer layer) {
        if (index < 0) return 0;
        if (layer == null) return Math.max(0, index - 1);
        if (layer == LightLayer.SKY) {
            var sky = level.getChunkSource().getLightEngine().getLayerListener(layer);
            var pos = ChunkPos.unpack(chunk);
            while (index > 0
                    && sky.getDataLayerData(SectionPos.of(pos, level.getMinSectionY() + index - 1))
                            == null) index--;
        }
        return index;
    }

    public static LodLightLayers capture(
            LevelLightEngine engine, ChunkPos pos, LevelHeightAccessor height) {
        var layers = new LodLightLayers(height.getSectionsCount());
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

    public static int packedSize(int section, int count) {
        return 4096 + (section == 0 ? 256 : 0) + (section == count - 1 ? 256 : 0);
    }

    // SkyLightSectionStorage inherits the bottom plane of the next layer above a gap.
    // A missing block-light layer is dark. Neither rule depends on the LOD geometry.
    public byte[] pack(
            int section, boolean hasSky, RegionalSkyLight.@Nullable Region region, ChunkPos pos) {
        boolean bottom = section == 0, top = section == sky.length - 3;
        byte[] out = new byte[packedSize(section, sky.length - 2)];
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
