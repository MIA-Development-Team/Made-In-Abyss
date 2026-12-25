package com.altnoir.mementoinabyss.impl.lod.server;

import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import com.altnoir.mementoinabyss.impl.lod.LodFluid;
import com.altnoir.mementoinabyss.impl.lod.LodQuality;
import com.altnoir.mementoinabyss.impl.lod.LodSection;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload.Section;
import com.altnoir.mementoinabyss.infrastructure.worldgen.OverworldAbyss;
import com.altnoir.mementoinabyss.infrastructure.worldgen.biome.MiaBiomes;
import com.altnoir.mementoinabyss.infrastructure.worldgen.density.OverworldAbyssClimate;
import com.altnoir.mementoinabyss.infrastructure.worldgen.density.OverworldAbyssShape;
import com.altnoir.mementoinabyss.infrastructure.worldgen.dimension.MiaDimensions;
import com.altnoir.mementoinabyss.infrastructure.worldgen.lighting.RegionalSkyLight;
import com.altnoir.mementoinabyss.init.MiaBlocks;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import java.util.Arrays;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BiomeTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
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

/** Generate one world-aligned 16 cubed volume at the requested scale.
 * No chunk tickets, level reads or coarse meshes on workers. */
final class LodVolume {
    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private static final class Scratch {
        final int[] states = new int[4096],
                heights = new int[25],
                cap = new int[64],
                canopy = new int[16];
        final double[] field = new double[125], horizontal = new double[5 * 16];
        final double[] refined = new double[9 * 9 * 9], surface = new double[9 * 9];
        // Each plane is one contiguous array, with no variable offset in the hot loop.
        final double[][] planes = new double[5][256], volume = new double[16][256];
    }

    private final DensityFunction depth;
    private final LodDensity density;
    private final RegionalSkyLight.@Nullable Region region;
    private final boolean sky;
    private final Climate.Sampler climate;
    private final BiomeSource biomes;
    private final PalettedContainerFactory palettes;
    private final int bottom, height, sea, rock, flatHeight, flatBlock;
    private final boolean layered, lava, abyss;
    private final int seed;
    private final @Nullable OverworldAbyssShape shape;

    LodVolume(ServerLevel level) {
        var source = level.getChunkSource();
        var random = source.randomState();
        var hole = OverworldAbyss.holeOf(random);
        shape = hole == null ? null : hole.shape();
        var terrain = random.router().depth();
        // Blend the abyss shape once, in estimate().
        depth = terrain instanceof OverworldAbyssClimate wrapped ? wrapped.input() : terrain;
        density = new LodDensity(level, shape);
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
        abyss = level.dimension().equals(MiaDimensions.THE_ABYSS_LEVEL);
        seed = Long.hashCode(level.getSeed());
        rock =
                id(
                        abyss
                                ? MiaBlocks.ABYSS_ANDESITE.get()
                                : level.dimension().equals(MiaDimensions.GREAT_FAULT_LEVEL)
                                        ? MiaBlocks.MARLITH.get()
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

    // Mirror the dry floor materials from MiaSurfaceRules until the native
    // surface builder and features arrive. Classify by the floor's own quart.
    private static int abyssFloor(Holder<Biome> biome) {
        if (biome.is(MiaBiomes.DENSE_SKYFOG_FOREST)) return id(Blocks.COARSE_DIRT);
        if (biome.is(MiaBiomes.ABYSS_TUFF_CAVES)) return id(MiaBlocks.GRASSY_TUFF.get());
        if (biome.is(MiaBiomes.PRIMO_FOREST) || biome.is(MiaBiomes.PRIMO_PLAINS))
            return id(MiaBlocks.MYCELIUM_BLOCK.get());
        if (biome.is(MiaBiomes.TEMPTATION_OCEAN) || biome.is(MiaBiomes.ABYSS_RIVER))
            return id(Blocks.GRAVEL);
        if (biome.is(MiaBiomes.TEMPTATION_WARM_OCEAN)) return id(Blocks.SAND);
        if (biome.is(MiaBiomes.ABYSS_MANGROVE_SWAMP)) return id(Blocks.MUD);
        return id(MiaBlocks.GRASSY_ABYSS_ANDESITE.get());
    }

    // Adjacent pages and vertical slices use the same world-aligned lattice.
    private final LoadingCache<Long, Integer> surfaces =
            CacheBuilder.newBuilder()
                    .maximumSize(65536)
                    .build(
                            new CacheLoader<>() {
                                @Override
                                public Integer load(Long key) {
                                    return estimate(ChunkPos.getX(key), ChunkPos.getZ(key), true);
                                }
                            });

    private int surface(int x, int z, int cell) {
        if (layered) return height;
        // At this scale the vertical search interval is smaller than the initial sample spacing.
        return cell >= 16 ? estimate(x, z, false) : surfaces.getUnchecked(ChunkPos.pack(x, z));
    }

    private int estimate(int x, int z, boolean search) {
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
        if (!search) return guess;
        // Bracket a surface before refining. A cave or overhang can defeat the bracket,
        // in which case keep the climate estimate and let the 3D samples handle it.
        int low = Math.max(0, guess - 24), high = Math.min(height - 1, guess + 24);
        if (density.sample(x, bottom + low, z, 1) <= 0
                || density.sample(x, bottom + high, z, 1) > 0) return guess;
        while (high - low > 2) {
            int mid = (low + high) >>> 1;
            if (density.sample(x, bottom + mid, z, 1) > 0) low = mid;
            else high = mid;
        }
        return high;
    }

    Section generate(long key, @Nullable Section base, boolean allowPreview) {
        var page = build(key, null, null, allowPreview);
        return base == null ? page : upgrade(base, page);
    }

    // A partial fold is the only persistent page with preview octants. Copy
    // exactly those octants from the new page, including light and quart biomes.
    static Section upgrade(Section old, Section page) {
        if (old.minimum() != LodQuality.PREVIEW) return old;
        if (old.quality() == LodQuality.PREVIEW.uniform()) return page;
        int[] states = SCRATCH.get().states, colors = new int[64];
        byte[] light = new byte[4096];
        int quality = old.quality();
        for (int i = 0; i < 8; i++) {
            var src = old.preview(i) ? page : old;
            if (old.preview(i)) quality = LodQuality.GENERATED.replace(quality, i);
            int start = (i & 1) * 8 + (i & 2) * 64 + (i & 4) * 512;
            for (int y = 0; y < 8; y++)
                for (int z = 0; z < 8; z++)
                    for (int x = 0; x < 8; x++) {
                        int j = start + y * 256 + z * 16 + x;
                        states[j] = src.palette()[src.index(j)];
                        light[j] = (byte) src.light(j);
                    }
            int corner = (i & 1) * 2 + (i & 2) * 4 + (i & 4) * 8;
            for (int n = 0; n < 8; n++) {
                int j = corner + (n & 1) + (n & 2) * 2 + (n & 4) * 4;
                colors[j] = src.biomes()[src.biomes().length == 1 ? 0 : j];
            }
        }
        return LodSection.grid(states, colors, light).wire(old.key(), quality);
    }

    /** Real children replace only their octants. Fill any missing siblings at the parent scale. */
    Section fold(long key, @Nullable Section base, Section[] children) {
        return build(key, base, children, true);
    }

    private Section build(
            long key, @Nullable Section base, Section @Nullable [] children, boolean allowPreview) {
        int level = LodClipmap.level(key);
        if (level == 0) throw new IllegalArgumentException("L0 requires a chunk snapshot");
        int cell = 1 << level;
        int x0 = SectionPos.x(key) * 16 * cell, z0 = SectionPos.z(key) * 16 * cell;
        int y0 = LodClipmap.y(key, bottom >> 4) * 16 * cell;
        // grid() packs states synchronously. Biomes and light can escape into the wire page.
        var scratch = SCRATCH.get();
        int[] states = scratch.states, colors = new int[64];
        byte[] light = new byte[4096];
        int quality = LodQuality.GENERATED.uniform();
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
                    if (populate(x0, y0, z0, cell, scratch, colors, light, allowPreview))
                        quality = LodQuality.PREVIEW.uniform();
                    break;
                }
        }
        for (int i = 0; i < 8; i++) {
            if (y0 + (i >> 2) * 8 * cell >= height)
                quality = LodQuality.AUTHORITATIVE.replace(quality, i);
            else if (children != null && children[i] != null) {
                var child = children[i];
                LodSection.unpack(child).reduceInto(i, level - 1, states, light, colors);
                // A child preview has twice the spatial resolution of this page.
                // Protect the whole reduced octant, including its real descendants.
                var source =
                        child.minimum() == LodQuality.AUTHORITATIVE
                                ? LodQuality.AUTHORITATIVE
                                : LodQuality.GENERATED;
                quality = source.replace(quality, i);
            }
        }
        var result = LodSection.grid(states, colors, light).wire(key, quality);
        result.contentHash();
        return result;
    }

    // Return true only when a boundary actually needs a denser second pass.
    private boolean populate(
            int x0,
            int y0,
            int z0,
            int cell,
            Scratch scratch,
            int[] colors,
            byte[] light,
            boolean allowPreview) {
        int rows = Math.min(16, Math.ceilDiv(height - y0, cell));
        if (density.empty(x0, bottom + y0, z0, 16 * cell, rows * cell, cell)) {
            if (sky && region == null) Arrays.fill(light, 0, rows * 256, (byte) 0xf0);
            else if (sky && region != null) {
                for (int i = 0; i < 256; i++) {
                    int x = x0 + (i & 15) * cell + cell / 2;
                    int z = z0 + (i >> 4) * cell + cell / 2;
                    byte value = (byte) (region.maxSkyLight(x, z) << 4);
                    for (int y = 0; y < rows; y++) light[y * 256 + i] = value;
                }
            }
            return false;
        }
        int[] states = scratch.states, heights = scratch.heights;
        double[] field = scratch.field;
        int ceiling = 0;
        for (int z = 0; z <= 4; z++)
            for (int x = 0; x <= 4; x++) {
                int wx = x0 + x * 4 * cell, wz = z0 + z * 4 * cell;
                int h = surface(wx, wz, cell);
                ceiling = Math.max(ceiling, h);
                heights[x + z * 5] = h;
                for (int y = 0; y <= Math.ceilDiv(rows, 4); y++) {
                    int wy = Math.min(height - 1, y0 + y * 4 * cell);
                    field[y * 25 + z * 5 + x] = sample(wx, wy, wz, h, cell);
                }
            }
        // Sample biomes in quart cells. A deep or empty overworld slab needs no cap.
        int[] cap = scratch.cap, canopy = scratch.canopy;
        Arrays.fill(cap, 0);
        Arrays.fill(canopy, 0);
        int spruce = id(Blocks.SPRUCE_LEAVES), skyfog = id(MiaBlocks.SKYFOG_LEAVES.get());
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
                if (abyss) cap[i] = abyssFloor(biome);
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
                    if (biome.is(MiaBiomes.OVERWORLD_ABYSS))
                        canopy[i] = id(MiaBlocks.SKYFOG_LEAVES.get());
                    else if (biome.is(BiomeTags.IS_TAIGA)) canopy[i] = id(Blocks.SPRUCE_LEAVES);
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
        if (!allowPreview && !layered) Arrays.fill(scratch.surface, Double.NaN);
        boolean preview = flatHeight < 0 && refine(scratch, x0, y0, z0, rows, cell, allowPreview);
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
                if (!allowPreview && !layered) {
                    // Use the same refined samples for shorelines and the surface material.
                    double local =
                            plane(
                                    scratch.surface,
                                    (x >> 1) + (z >> 1) * 9,
                                    (x & 1) * .5 + .25,
                                    (z & 1) * .5 + .25);
                    if (!Double.isNaN(local)) h = (int) Math.round(local);
                }
                boolean shaft =
                        shape != null
                                && shape.affects(wx, wz)
                                && shape.distance(wx, wz) <= shape.radius();
                boolean wet =
                        (lava || !layered)
                                && (shape == null || shape.distance(wx, wz) > shape.wallRadius());
                var second = density.layer2;
                boolean basin = second != null && !second.opening(wx, wz);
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
                // Anchor crowns to world coordinates so neighbouring Y pages agree.
                int hash = ((wx >> 3) * 73428767 ^ (wz >> 3) * 912367 ^ seed);
                hash ^= hash >>> 16;
                int dx = (wx & 7) - (3 + ((hash >> 2) & 1));
                int dz = (wz & 7) - (3 + ((hash >> 3) & 1));
                int distance = dx * dx + dz * dz;
                int crown = leaves == spruce || leaves == skyfog ? 9 : 6;
                boolean wooded =
                        leaves != 0
                                && (h > sea || !wet)
                                && !shaft
                                && (hash & 3) != 0
                                && (cell >= 4 || distance <= 10);
                boolean exposed =
                        !layered
                                || y0 + rows * cell >= height
                                || scratch.planes[Math.ceilDiv(rows, 4)][z * 16 + x] <= 0;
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
                    if (layered
                            && solid
                            && density.empty(
                                    x0 + x * cell, bottom + base, z0 + z * cell, cell, cell, cell))
                        solid = false;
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
                        int surface = layered ? cap[(x >> 2) + (z & 12) + (y >> 2) * 16] : top;
                        states[index] = exposed && surface != 0 ? surface : rock;
                        exposed = false;
                    } else if (wooded && base >= h && base < h + crown) {
                        if (leaves == skyfog && distance == 0 && base < h + crown - 2)
                            states[index] = id(MiaBlocks.SKYFOG_LOG.get());
                        else if (base + cell > h + 2 && (base < h + crown - 1 || distance <= 5))
                            states[index] = leaves;
                    } else if (basin
                            && second != null
                            && bottom + base < second.layout().waterLevel()
                            && bottom + base + cell > second.layout().minWaterY()) {
                        int floor = Math.max(0, second.layout().minWaterY() - bottom - base);
                        states[index] =
                                LodFluid.column(
                                        false,
                                        second.layout().waterLevel() - bottom - base,
                                        cell,
                                        floor,
                                        0);
                    } else if (lava && base < sea) {
                        states[index] = LodFluid.column(true, sea - base, cell, 0, 0);
                    }
                    light[index] =
                            (byte)
                                    ((skyLight << 4)
                                            | (lava && LodFluid.kind(states[index]) != 0 ? 15 : 0));
                    if (abyss) exposed = states[index] == 0;
                    if (solid) skyLight = 0;
                }
            }
        return preview;
    }

    private double sample(int x, int y, int z, int h, int cell) {
        if (flatHeight >= 0) return h - y;
        if (layered) return density.sample(x, bottom + y, z, cell);
        if (h == 0 && shape != null && shape.distance(x, z) <= shape.radius()) return -1;
        if (y > h + Math.max(48, cell * 2)) return -1;
        if (cell >= 16 && y < h - cell * 2) return 1;
        double d = density.sample(x, bottom + y, z, cell);
        // Suppress sub-voxel cave noise at distance, retaining the 3-D field near the surface.
        if (cell < 8) return d;
        double envelope = Math.clamp((h - y) / (2.0 * cell), -1, 1);
        return mix(d, envelope, Math.min(.75, cell / 32.0));
    }

    // A 4³ group crossing the surface gets a shared 3³ stencil. The first
    // lattice supplies its corners. Adjacent groups share edge and face samples.
    private boolean refine(Scratch s, int x0, int y0, int z0, int rows, int cell, boolean preview) {
        double[] fine = s.refined;
        if (!preview) Arrays.fill(fine, Double.NaN);
        for (int y = 0; y < rows; y += 4)
            for (int z = 0; z < 16; z += 4)
                for (int x = 0; x < 16; x += 4) {
                    int i = (x + z * 5 + y * 25) >> 2;
                    double low = s.field[i], high = low;
                    for (int k = 1; k < 8; k++) {
                        double d = s.field[i + (k & 1) + ((k >> 1) & 1) * 5 + (k >> 2) * 25];
                        low = Math.min(low, d);
                        high = Math.max(high, d);
                    }
                    // Equal signs are a sampling heuristic, never a proof of air. Probe
                    // interiors as well in the layered worlds to find thin isolated features.
                    int wx = x0 + x * cell, wz = z0 + z * cell, wy = y0 + y * cell;
                    if (density.empty(wx, bottom + wy, wz, 4 * cell, 4 * cell, cell)) continue;
                    if (low > .04 || high < -.04) {
                        if (!layered) continue;
                        double mid =
                                density.sample(
                                        wx + 2 * cell,
                                        bottom + Math.min(height - 1, wy + 2 * cell),
                                        wz + 2 * cell,
                                        cell);
                        if ((mid > 0) == (low > 0) && Math.abs(mid) > .04) continue;
                    }
                    if (preview) return true;
                    int start = (x + z * 9 + y * 81) >> 1;
                    for (int dz = 0; dz <= 2; dz++)
                        for (int dx = 0; dx <= 2; dx++) {
                            int px = wx + dx * 2 * cell, pz = wz + dz * 2 * cell;
                            int h = surface(px, pz, cell);
                            if (!layered) s.surface[(start % 81) + dx + dz * 9] = h;
                            for (int dy = 0; dy <= 2; dy++) {
                                int index = start + dx + dz * 9 + dy * 81;
                                if (!Double.isNaN(fine[index])) continue;
                                fine[index] =
                                        ((dx | dy | dz) & 1) == 0
                                                ? s.field[i + ((dx + dz * 5 + dy * 25) >> 1)]
                                                : sample(
                                                        px,
                                                        Math.min(height - 1, wy + dy * 2 * cell),
                                                        pz,
                                                        h,
                                                        cell);
                            }
                        }
                    for (int dy = 0; dy < 4 && y + dy < rows; dy++)
                        for (int dz = 0; dz < 4; dz++)
                            for (int dx = 0; dx < 4; dx++) {
                                int a = start + (dx >> 1) + (dz >> 1) * 9 + (dy >> 1) * 81;
                                double u = (dx & 1) * .5 + .25, v = (dz & 1) * .5 + .25;
                                s.volume[y + dy][(z + dz) * 16 + x + dx] =
                                        mix(
                                                plane(fine, a, u, v),
                                                plane(fine, a + 81, u, v),
                                                (dy & 1) * .5 + .25);
                            }
                }
        return false;
    }

    private static double plane(double[] a, int i, double u, double v) {
        return mix(mix(a[i], a[i + 1], u), mix(a[i + 9], a[i + 10], u), v);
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
