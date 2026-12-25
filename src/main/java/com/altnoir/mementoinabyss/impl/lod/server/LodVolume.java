package com.altnoir.mementoinabyss.impl.lod.server;

import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import com.altnoir.mementoinabyss.impl.lod.LodFluid;
import com.altnoir.mementoinabyss.impl.lod.LodQuality;
import com.altnoir.mementoinabyss.impl.lod.LodSection;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload.Section;
import com.altnoir.mementoinabyss.infrastructure.worldgen.OverworldAbyss;
import com.altnoir.mementoinabyss.infrastructure.worldgen.density.OverworldAbyssClimate;
import com.altnoir.mementoinabyss.infrastructure.worldgen.density.OverworldAbyssHole;
import com.altnoir.mementoinabyss.infrastructure.worldgen.density.OverworldAbyssShape;
import com.altnoir.mementoinabyss.infrastructure.worldgen.dimension.MiaDimensions;
import com.altnoir.mementoinabyss.infrastructure.worldgen.lighting.RegionalSkyLight;
import com.altnoir.mementoinabyss.init.MiaBlocks;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import java.util.Arrays;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BiomeTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.Heightmap;
import org.jspecify.annotations.Nullable;

/** Predict where to sample, then populate a native 16 cubed volume at the requested scale.
 * No chunk tickets, level reads or coarse meshes on workers. */
final class LodVolume {
    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private static final class Scratch {
        final int[] states = new int[4096],
                heights = new int[25],
                cap = new int[16],
                canopy = new int[16];
        final double[] field = new double[125], horizontal = new double[5 * 16];
        // Each plane is one contiguous array, with no variable offset in the hot loop.
        final double[][] planes = new double[5][256], volume = new double[16][256];
    }

    private final DensityFunction depth, density, outerDensity;
    private final RegionalSkyLight.@Nullable Region region;
    private final boolean sky;
    private final Climate.Sampler climate;
    private final BiomeSource biomes;
    private final PalettedContainerFactory palettes;
    private final int bottom, height, sea, rock, flatHeight, flatBlock;
    private final boolean layered, lava;
    private final @Nullable OverworldAbyssShape shape;

    LodVolume(ServerLevel level) {
        var source = level.getChunkSource();
        var random = source.randomState();
        var hole = OverworldAbyss.holeOf(random);
        shape = hole == null ? null : hole.shape();
        var terrain = random.router().depth();
        // Blend the abyss shape once, in estimate().
        depth = terrain instanceof OverworldAbyssClimate wrapped ? wrapped.input() : terrain;
        // We interpolate the lattice ourselves. The scalar abyss wrapper otherwise
        // interpolates eight neighbouring vanilla samples again at each grid point.
        var graph = random.router().finalDensity();
        density = graph instanceof OverworldAbyssHole h && h.composed() ? h.surface() : graph;
        outerDensity = graph;
        var sampler = random.sampler();
        // Avoid re-running the full vertical density search from a biome query.
        climate =
                sampler.depth() instanceof OverworldAbyssClimate d
                        ? new Climate.Sampler(
                                sampler.temperature(),
                                sampler.humidity(),
                                sampler.continentalness(),
                                sampler.erosion(),
                                new OverworldAbyssClimate(d.input(), d.shape(), d.component()),
                                sampler.weirdness(),
                                sampler.spawnTarget())
                        : sampler;
        biomes = source.getGenerator().getBiomeSource();
        palettes = level.palettedContainerFactory();
        bottom = level.getMinY();
        height = level.getHeight();
        if (source.getGenerator() instanceof FlatLevelSource flat) {
            flatHeight =
                    flat.getBaseHeight(0, 0, Heightmap.Types.OCEAN_FLOOR_WG, level, random)
                            - bottom;
            flatBlock =
                    flatHeight > 0
                            ? Block.getId(flat.settings().getLayers().get(flatHeight - 1))
                            : 0;
            sea =
                    flat.getBaseHeight(0, 0, Heightmap.Types.WORLD_SURFACE_WG, level, random)
                            - bottom;
        } else {
            flatHeight = -1;
            flatBlock = 0;
            sea = level.getSeaLevel() - bottom;
        }
        layered = !level.dimension().equals(Level.OVERWORLD);
        lava = level.dimension().equals(Level.NETHER);
        var abyss =
                level.dimension().equals(MiaDimensions.THE_ABYSS_LEVEL)
                        || level.dimension().equals(MiaDimensions.GREAT_FAULT_LEVEL);
        rock =
                id(
                        abyss
                                ? MiaBlocks.ABYSS_ANDESITE.get()
                                : lava
                                        ? Blocks.NETHERRACK
                                        : level.dimension().equals(Level.END)
                                                ? Blocks.END_STONE
                                                : Blocks.STONE);
        region = RegionalSkyLight.resolve(level);
        sky = level.dimensionType().hasSkyLight();
    }

    private static int id(Block block) {
        return Block.getId(block.defaultBlockState());
    }

    // Adjacent pages and vertical slices use the same world-aligned lattice.
    private final LoadingCache<Long, Integer> surfaces =
            CacheBuilder.newBuilder()
                    .maximumSize(65536)
                    .build(
                            new CacheLoader<>() {
                                @Override
                                public Integer load(Long key) {
                                    return estimate(ChunkPos.getX(key), ChunkPos.getZ(key));
                                }
                            });

    // Page faces, vertical neighbours and clipmap levels share exact world-space
    // sample points. Only immutable predictions are cached, never live chunk blocks.
    private final LoadingCache<Long, Double> samples =
            CacheBuilder.newBuilder()
                    .maximumSize(65536)
                    .build(
                            new CacheLoader<>() {
                                @Override
                                public Double load(Long key) {
                                    int x = BlockPos.getX(key), z = BlockPos.getZ(key);
                                    var source =
                                            shape != null && shape.affects(x, z)
                                                    ? density
                                                    : outerDensity;
                                    return source.compute(
                                            new DensityFunction.SinglePointContext(
                                                    x, BlockPos.getY(key), z));
                                }
                            });

    private int estimate(int x, int z) {
        if (flatHeight >= 0) return flatHeight;
        // Vanilla overworld depth falls by 1/128 per block. Its zero crossing plus
        // a two-block surface allowance is much closer to the coast than the
        // preliminary aquifer floor, which is quantized and systematically low.
        double h = depth.compute(new DensityFunction.SinglePointContext(x, 0, z)) * 128 + 2;
        if (shape != null && shape.affects(x, z)) {
            if (shape.distance(x, z) <= shape.radius()) return 0;
            var profile = shape.sample(x, z);
            h += profile.weight() * (profile.height() - h);
        }
        int guess = Math.clamp((int) Math.round(h) - bottom, 0, height);
        // Bracket a surface before refining. A cave or overhang can defeat the bracket,
        // in which case keep the climate estimate and let the 3D samples handle it.
        var field = shape != null && shape.affects(x, z) ? density : outerDensity;
        int low = Math.max(0, guess - 24), high = Math.min(height - 1, guess + 24);
        if (field.compute(new DensityFunction.SinglePointContext(x, bottom + low, z)) <= 0
                || field.compute(new DensityFunction.SinglePointContext(x, bottom + high, z)) > 0)
            return guess;
        while (high - low > 2) {
            int mid = (low + high) >>> 1;
            if (field.compute(new DensityFunction.SinglePointContext(x, bottom + mid, z)) > 0)
                low = mid;
            else high = mid;
        }
        return high;
    }

    /** Unchanged octants survive even when their children have been evicted. */
    Section build(long key, @Nullable Section base, Section @Nullable [] children) {
        int level = LodClipmap.level(key);
        int cell = 1 << level;
        int x0 = SectionPos.x(key) * 16 * cell, z0 = SectionPos.z(key) * 16 * cell;
        int y0 = LodClipmap.y(key, 0) * 16 * cell;
        // grid() packs states synchronously. Biomes and light can escape into the wire page.
        var scratch = SCRATCH.get();
        int[] states = scratch.states, colors = new int[64];
        byte[] light = new byte[4096];
        int quality = 0;
        if (base != null) {
            quality = base.quality();
            for (int i = 0; i < 4096; i++) {
                states[i] = base.palette()[base.index(i)];
                light[i] = (byte) base.light(i);
            }
            for (int i = 0; i < 64; i++)
                colors[i] = base.biomes()[base.biomes().length == 1 ? 0 : i];
        } else {
            Arrays.fill(states, 0);
            for (int i = 0; i < 8; i++)
                if (y0 + (i >> 2) * 8 * cell < height
                        && (children == null || children[i] == null)) {
                    predict(x0, y0, z0, cell, scratch, colors, light);
                    break;
                }
        }
        for (int i = 0; i < 8; i++) {
            if (y0 + (i >> 2) * 8 * cell >= height)
                quality = LodQuality.AUTHORITATIVE.replace(quality, i);
            else if (children != null && children[i] != null) {
                var child = children[i];
                LodSection.unpack(child).reduceInto(i, level - 1, states, light, colors);
                quality = child.minimum().replace(quality, i);
            }
        }
        var result = LodSection.grid(states, colors, light).wire(key, quality);
        result.contentHash();
        return result;
    }

    // The climate zero crossing only bounds the surface search. Interior voids,
    // ceilings and disconnected islands come from the source's 3D density graph.
    private void predict(
            int x0, int y0, int z0, int cell, Scratch scratch, int[] colors, byte[] light) {
        int rows = Math.min(16, Math.ceilDiv(height - y0, cell));
        // Only prediction is allowed to assume an empty shaft. A real bridge, structure
        // or player edit always takes precedence in build(), including inside the opening.
        if (!layered
                && shape != null
                && region == null
                && shape.distance(
                                Math.max(Math.abs(x0), Math.abs(x0 + 16 * cell)),
                                Math.max(Math.abs(z0), Math.abs(z0 + 16 * cell)))
                        <= shape.radius()) {
            if (sky) Arrays.fill(light, 0, rows * 256, (byte) 0xf0);
            return;
        }
        int[] states = scratch.states, heights = scratch.heights;
        double[] field = scratch.field;
        int ceiling = 0;
        for (int z = 0; z <= 4; z++)
            for (int x = 0; x <= 4; x++) {
                int wx = x0 + x * 4 * cell, wz = z0 + z * 4 * cell;
                int h = layered ? height : surfaces.getUnchecked(ChunkPos.pack(wx, wz));
                ceiling = Math.max(ceiling, h);
                heights[x + z * 5] = h;
                for (int y = 0; y <= Math.ceilDiv(rows, 4); y++) {
                    int wy = Math.min(height - 1, y0 + y * 4 * cell);
                    double d;
                    if (flatHeight >= 0) d = h - wy;
                    else if (!layered
                            && h == 0
                            && shape != null
                            && shape.distance(wx, wz) <= shape.radius()) d = -1;
                    else if (!layered && wy > h + Math.max(48, cell * 4)) d = -1;
                    else if (!layered && cell >= 16 && wy < h - cell * 2) d = 1;
                    else d = samples.getUnchecked(BlockPos.asLong(wx, bottom + wy, wz));
                    field[y * 25 + z * 5 + x] = d;
                }
            }
        // Sample biomes in quart cells. A deep or empty overworld slab needs no cap.
        int[] cap = scratch.cap, canopy = scratch.canopy;
        Arrays.fill(cap, 0);
        Arrays.fill(canopy, 0);
        int spruce = id(Blocks.SPRUCE_LEAVES);
        if (layered) {
            // A cave roof and the valley directly underneath can be in different biomes.
            for (int i = 0; i < 64; i++) {
                int y = y0 + (i >> 4) * 4 * cell;
                if (y >= height) break;
                int wx = x0 + ((i & 3) * 4 + 2) * cell;
                int wz = z0 + ((i & 12) + 2) * cell;
                int wy = bottom + Math.min(height - 1, y + 2 * cell);
                var biome = biomes.getNoiseBiome(wx >> 2, wy >> 2, wz >> 2, climate);
                colors[i] = palettes.biomeStrategy().globalMap().getIdOrThrow(biome);
            }
        }
        if (!layered && y0 <= Math.max(ceiling + 48, sea) && (ceiling > 0 || shape == null)) {
            for (int i = 0; i < 16; i++) {
                int x = (i & 3) * 4 + 2, z = (i >> 2) * 4 + 2;
                int wx = x0 + x * cell, wz = z0 + z * cell;
                int h = heights[(x >> 2) + (z >> 2) * 5];
                var biome = biomes.getNoiseBiome(wx >> 2, (bottom + h) >> 2, wz >> 2, climate);
                int id = palettes.biomeStrategy().globalMap().getIdOrThrow(biome);
                for (int y = 0; y < 4; y++) colors[y * 16 + i] = id;
                if (flatHeight < 0 && cell <= 8) {
                    if (biome.is(BiomeTags.IS_TAIGA)) canopy[i] = id(Blocks.SPRUCE_LEAVES);
                    else if (biome.is(BiomeTags.IS_JUNGLE)) canopy[i] = id(Blocks.JUNGLE_LEAVES);
                    else if (biome.is(BiomeTags.IS_FOREST)) canopy[i] = id(Blocks.OAK_LEAVES);
                }
                cap[i] =
                        flatHeight >= 0
                                ? flatBlock
                                : id(
                                        biome.is(Biomes.DESERT) || biome.is(Biomes.BEACH)
                                                ? Blocks.SAND
                                                : biome.is(Biomes.BADLANDS)
                                                        ? Blocks.RED_SAND
                                                        : biome.is(Biomes.SNOWY_PLAINS)
                                                                        || biome.is(
                                                                                Biomes.FROZEN_PEAKS)
                                                                ? Blocks.SNOW_BLOCK
                                                                : Blocks.GRASS_BLOCK);
            }
        }
        interpolate(field, scratch.horizontal, scratch.planes, scratch.volume, rows);
        for (int z = 0; z < 16; z++)
            for (int x = 0; x < 16; x++) {
                int wx = x0 + x * cell + cell / 2, wz = z0 + z * cell + cell / 2;
                int upper = (x >> 2) + (z >> 2) * 5;
                double u = ((x & 3) + .5) * .25, v = ((z & 3) + .5) * .25;
                int h =
                        (int)
                                Math.round(
                                        mix(
                                                mix(heights[upper], heights[upper + 1], u),
                                                mix(heights[upper + 5], heights[upper + 6], u),
                                                v));
                boolean shaft =
                        shape != null
                                && shape.affects(wx, wz)
                                && shape.distance(wx, wz) <= shape.radius();
                boolean wet =
                        (lava || !layered)
                                && (shape == null || shape.distance(wx, wz) > shape.wallRadius());
                int skyLight = !sky ? 0 : region == null ? 15 : region.maxSkyLight(wx, wz);
                int top =
                        flatHeight >= 0
                                ? flatBlock
                                : h < sea && wet
                                        ? id(Blocks.SAND)
                                        : h > sea + 134
                                                ? id(Blocks.SNOW_BLOCK)
                                                : cap[(x >> 2) + (z & 12)];
                int leaves = canopy[(x >> 2) + (z & 12)];
                int crown = leaves == spruce ? 9 : 6;
                boolean wooded =
                        leaves != 0
                                && h > sea
                                && !shaft
                                && (((wx >> 2) * 73428767 ^ (wz >> 2) * 912367) & 3) != 0;
                boolean exposed = true;
                for (int y = rows - 1; y >= 0; y--) {
                    int index = y * 256 + z * 16 + x, base = y0 + y * cell;
                    boolean solid = scratch.volume[y][z * 16 + x] > 0;
                    if (!layered) {
                        if (shaft) solid = false;
                        else if (flatHeight >= 0
                                || base + cell >= h - Math.max(6, cell) && base <= h + cell)
                            solid = base < h;
                        else if (base > h + cell && cell > 16) solid = false;
                    }
                    if (!layered && wet && h < sea && base < sea && base + cell > h) {
                        states[index] =
                                LodFluid.column(
                                        false,
                                        sea - base,
                                        cell,
                                        Math.max(0, h - base),
                                        base < h ? top : 0);
                        exposed = false;
                    } else if (solid) {
                        states[index] = (!layered && exposed && top != 0) ? top : rock;
                        exposed = false;
                    } else if (wooded && base >= h && base < h + crown && base + cell > h + 2) {
                        states[index] = leaves;
                    } else if (lava && base < sea) {
                        states[index] = LodFluid.column(true, sea - base, cell, 0, 0);
                    }
                    light[index] =
                            (byte)
                                    ((skyLight << 4)
                                            | (lava && LodFluid.kind(states[index]) != 0 ? 15 : 0));
                    if (solid) skyLight = 0;
                }
            }
    }

    // Separate X, Z and Y so each lattice edge is interpolated only once.
    private static void interpolate(
            double[] field, double[] horizontal, double[][] planes, double[][] volume, int rows) {
        for (int p = 0; p <= (rows + 3) / 4; p++) {
            for (int z = 0; z < 5; z++) {
                for (int x = 0; x < 4; x++) {
                    int j = p * 25 + z * 5 + x;
                    double a = field[j], b = field[j + 1];
                    for (int k = 0; k < 4; k++)
                        horizontal[z * 16 + x * 4 + k] = mix(a, b, (k + .5) * .25);
                }
            }
            double[] plane = planes[p];
            for (int z = 0; z < 16; z++) {
                int start = (z >> 2) * 16;
                double v = ((z & 3) + .5) * .25;
                for (int x = 0; x < 16; x++)
                    plane[z * 16 + x] = mix(horizontal[start + x], horizontal[start + x + 16], v);
            }
        }
        for (int y = 0; y < rows; y++) {
            int p = y >> 2;
            blendPlane(planes[p], planes[p + 1], volume[y], ((y & 3) + .5) * .25);
        }
    }

    private static void blendPlane(double[] lower, double[] upper, double[] out, double w) {
        for (int i = 0; i < out.length; i++) out[i] = lower[i] + (upper[i] - lower[i]) * w;
    }

    private static double mix(double a, double b, double f) {
        return a + (b - a) * f;
    }
}
