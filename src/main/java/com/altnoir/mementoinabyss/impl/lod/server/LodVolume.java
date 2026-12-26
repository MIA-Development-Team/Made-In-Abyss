package com.altnoir.mementoinabyss.impl.lod.server;

import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import com.altnoir.mementoinabyss.impl.lod.LodFluid;
import com.altnoir.mementoinabyss.impl.lod.LodLightLayers;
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
        // Only the first page is packed. The upper half holds canopy above this page.
        final int[] states = new int[8192], heights = new int[25];
        final short[] skyA = new short[48 * 48], skyB = new short[48 * 48];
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
    private final @Nullable ThreadLocal<LodSurface> surfaceRules;
    private final @Nullable LodVegetation vegetation;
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
        surfaceRules = LodSurface.create(level);
        vegetation =
                (abyss || !layered) && flatHeight < 0
                        ? new LodVegetation(this, level.getSeed(), bottom, height)
                        : null;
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

    Section generate(long key, @Nullable Section base) {
        var page = build(key, null, null, false);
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
            if (old.preview(i)) quality = LodQuality.PREDICTED.replace(quality, i);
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
        int cell = 1 << level;
        int x0 = SectionPos.x(key) * 16 * cell, z0 = SectionPos.z(key) * 16 * cell;
        int y0 = LodClipmap.y(key, bottom >> 4) * 16 * cell;
        // grid() packs states synchronously. Biomes and light can escape into the wire page.
        var scratch = SCRATCH.get();
        int[] states = scratch.states, colors = new int[64];
        byte[] light =
                new byte[level == 0 ? LodLightLayers.packedSize(y0 >> 4, height >> 4) : 4096];
        int quality = LodQuality.PREDICTED.uniform();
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
                    if (populate(
                            key, x0, y0, z0, cell, scratch.states, colors, light, allowPreview))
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
                // A reduced child may already contain real edits. Protect it from a
                // later prediction even if some of its siblings are still previews.
                var qualityOfChild =
                        child.minimum() == LodQuality.PREVIEW
                                ? LodQuality.PREDICTED
                                : child.minimum();
                quality = qualityOfChild.replace(quality, i);
            }
        }
        if (level == 0 && light.length > 4096) {
            if (y0 == 0) System.arraycopy(light, 0, light, 4096, 256);
            if (y0 + 16 == height) System.arraycopy(light, 3840, light, light.length - 256, 256);
        }
        var result = LodSection.grid(states, colors, light).wire(key, quality);
        result.contentHash();
        return result;
    }

    // Low 16 bits are solid voxels, high 16 bits are the estimated water bed.
    // Immutable masks let neighbouring sections agree on floors, ceilings and tree roots.
    private static final int[] EMPTY = new int[256];
    private final LoadingCache<Long, int[]> terrain =
            CacheBuilder.newBuilder()
                    .maximumSize(8192)
                    .build(
                            new CacheLoader<>() {
                                @Override
                                public int[] load(Long key) {
                                    int level = LodClipmap.level(key),
                                            span = LodClipmap.span(level);
                                    return samplePage(
                                            SectionPos.x(key) * span,
                                            LodClipmap.y(key, bottom >> 4) * span,
                                            SectionPos.z(key) * span,
                                            1 << level,
                                            false);
                                }
                            });

    int[] columns(int sx, int sy, int sz, int level) {
        if (sy < 0 || sy * LodClipmap.span(level) >= height) return EMPTY;
        return terrain.getUnchecked(LodClipmap.key(level, sx, sy, sz, bottom >> 4));
    }

    // First open Y per column in voxel units. Read only density masks, stopping
    // as soon as every column is covered. No chunk, surface or tree generation.
    private final LoadingCache<Long, short[]> roofs =
            CacheBuilder.newBuilder()
                    .maximumSize(4096)
                    .build(
                            new CacheLoader<>() {
                                @Override
                                public short[] load(Long key) {
                                    int level = LodClipmap.level(key),
                                            span = LodClipmap.span(level);
                                    int sx = SectionPos.x(key), sz = SectionPos.z(key);
                                    short[] top = new short[256];
                                    if (shape != null
                                            && density.empty(
                                                    sx * span,
                                                    bottom,
                                                    sz * span,
                                                    span,
                                                    height,
                                                    1 << level)) return top;
                                    int open = 256;
                                    for (int y = (height - 1) / span; y >= 0 && open > 0; y--) {
                                        int[] page = columns(sx, y, sz, level);
                                        if (page == EMPTY) continue;
                                        for (int i = 0; i < 256; i++) {
                                            int mask = page[i] & 65535;
                                            if (top[i] != 0 || mask == 0) continue;
                                            top[i] =
                                                    (short)
                                                            (16 * y
                                                                    + 32
                                                                    - Integer.numberOfLeadingZeros(
                                                                            mask));
                                            open--;
                                        }
                                    }
                                    return top;
                                }
                            });

    // The lowest opening within each Manhattan distance gives the incident
    // skylight under an overhang. A 14-block halo makes page boundaries agree.
    private final LoadingCache<Long, short[]> openings =
            CacheBuilder.newBuilder()
                    .maximumSize(1024)
                    .build(
                            new CacheLoader<>() {
                                @Override
                                public short[] load(Long key) {
                                    int level = LodClipmap.level(key), range = 14 >> level;
                                    if (range == 0) return roofs.getUnchecked(key);
                                    int sx = SectionPos.x(key), sz = SectionPos.z(key);
                                    var scratch = SCRATCH.get();
                                    short[] a = scratch.skyA, b = scratch.skyB;
                                    for (int dz = -1; dz <= 1; dz++)
                                        for (int dx = -1; dx <= 1; dx++) {
                                            var roof =
                                                    roofs.getUnchecked(
                                                            LodClipmap.key(
                                                                    level,
                                                                    sx + dx,
                                                                    0,
                                                                    sz + dz,
                                                                    bottom >> 4));
                                            for (int z = 0; z < 16; z++)
                                                System.arraycopy(
                                                        roof,
                                                        z * 16,
                                                        a,
                                                        ((dz + 1) * 16 + z) * 48 + (dx + 1) * 16,
                                                        16);
                                        }
                                    short[] out = new short[(range + 1) * 256];
                                    for (int d = 0; d <= range; d++) {
                                        for (int z = 0; z < 16; z++)
                                            System.arraycopy(
                                                    a,
                                                    (16 + z) * 48 + 16,
                                                    out,
                                                    d * 256 + z * 16,
                                                    16);
                                        if (d == range) break;
                                        int edge = 16 - range + d + 1;
                                        for (int z = edge; z < 48 - edge; z++)
                                            for (int x = edge; x < 48 - edge; x++) {
                                                int i = z * 48 + x;
                                                b[i] =
                                                        (short)
                                                                Math.min(
                                                                        a[i],
                                                                        Math.min(
                                                                                Math.min(
                                                                                        a[i - 1],
                                                                                        a[i + 1]),
                                                                                Math.min(
                                                                                        a[i - 48],
                                                                                        a[
                                                                                                i
                                                                                                        + 48])));
                                            }
                                        var swap = a;
                                        a = b;
                                        b = swap;
                                    }
                                    return out;
                                }
                            });

    private int[] samplePage(int x0, int y0, int z0, int cell, boolean preview) {
        int rows = Math.min(16, Math.ceilDiv(height - y0, cell));
        if (density.empty(x0, bottom + y0, z0, 16 * cell, rows * cell, cell)) return EMPTY;
        var s = SCRATCH.get();
        int[] columns = new int[256];
        if (flatHeight >= 0) {
            int solid = Math.clamp(Math.ceilDiv(flatHeight - y0, cell), 0, rows);
            Arrays.fill(columns, (flatHeight << 16) | ((1 << solid) - 1));
            return columns;
        }
        boolean nativeGrid = cell <= 2 && !preview;
        if (nativeGrid) {
            density.nativeMask(x0, bottom + y0, z0, bottom + height, cell, s.refined, columns);
            if (layered) {
                if (rows < 16) for (int i = 0; i < 256; i++) columns[i] &= (1 << rows) - 1;
                return columns;
            }
        }
        for (int z = 0; z <= 4; z++)
            for (int x = 0; x <= 4; x++) {
                int wx = x0 + x * 4 * cell, wz = z0 + z * 4 * cell;
                int h = surface(wx, wz, cell);
                s.heights[x + z * 5] = h;
                if (nativeGrid) continue;
                for (int y = 0; y <= Math.ceilDiv(rows, 4); y++) {
                    int wy = Math.min(height - 1, y0 + y * 4 * cell);
                    s.field[y * 25 + z * 5 + x] = sample(wx, wy, wz, h, cell);
                }
            }
        if (!nativeGrid) {
            interpolate(s.field, s.horizontal, s.planes, s.volume, rows);
            if (!preview) {
                if (!layered) Arrays.fill(s.surface, Double.NaN);
                refine(s, x0, y0, z0, rows, cell);
            }
        }
        for (int i = 0; i < 256; i++) {
            int x = i & 15, z = i >> 4;
            int h = layered ? height : bed(s, x, z, !nativeGrid && !preview);
            columns[i] |= h << 16;
            int wx = x0 + x * cell, wz = z0 + z * cell;
            if (shape != null && shape.distance(wx + cell / 2, wz + cell / 2) <= shape.radius()) {
                columns[i] = 0;
                continue;
            }
            if (nativeGrid) {
                if (rows < 16) columns[i] &= ~65535 | ((1 << rows) - 1);
                continue;
            }
            for (int y = 0; y < rows; y++) {
                int base = y0 + y * cell;
                boolean solid = s.volume[y][i] > 0;
                if (!layered && cell >= 8 && base + cell >= h - cell) solid = base < h;
                if (solid && !density.empty(wx, bottom + base, wz, cell, cell, cell))
                    columns[i] |= 1 << y;
            }
        }
        return columns;
    }

    private static int bed(Scratch s, int x, int z, boolean refined) {
        if (refined) {
            double local =
                    plane(
                            s.surface,
                            (x >> 1) + (z >> 1) * 9,
                            (x & 1) * .5 + .25,
                            (z & 1) * .5 + .25);
            if (!Double.isNaN(local)) return (int) Math.round(local);
        }
        int i = (x >> 2) + (z >> 2) * 5;
        double u = ((x & 3) + .5) * .25, v = ((z & 3) + .5) * .25;
        return (int)
                Math.round(
                        mix(
                                mix(s.heights[i], s.heights[i + 1], u),
                                mix(s.heights[i + 5], s.heights[i + 6], u),
                                v));
    }

    Holder<Biome> biome(int x, int y, int z) {
        return biomes.getNoiseBiome(x >> 2, y >> 2, z >> 2, climate);
    }

    boolean canGrow(int x, int y, int z, int bed) {
        if (!layered) {
            if (shape != null && shape.distance(x, z) <= 1.75 * shape.radius()) return true;
            return y >= bottom + bed - 8 && y >= bottom + sea;
        }
        var second = density.layer2;
        return second == null
                || y >= second.layout().waterLevel()
                || y < second.layout().minWaterY()
                || second.opening(x, z);
    }

    private boolean wet(int x, int z) {
        return shape == null || shape.distance(x, z) > shape.wallRadius();
    }

    private boolean populate(
            long key,
            int x0,
            int y0,
            int z0,
            int cell,
            int[] states,
            int[] colors,
            byte[] light,
            boolean preview) {
        int level = LodClipmap.level(key);
        int rows = Math.min(16, Math.ceilDiv(height - y0, cell));
        int[] data = preview ? samplePage(x0, y0, z0, cell, true) : terrain.getUnchecked(key);
        int sx = SectionPos.x(key), sy = LodClipmap.y(key, bottom >> 4), sz = SectionPos.z(key);
        var trees = !preview && cell <= 4 ? vegetation : null;
        if (trees != null
                && data == EMPTY
                && density.empty(
                        x0 - 7, bottom + y0 - 23, z0 - 7, 16 * cell + 14, 16 * cell + 46, cell))
            trees = null;
        // The overworld shaft is open at every Y. Only vegetation rooted on the
        // rim can enter it, so interior pages need neither a biome scan nor a light pass.
        if (shape != null && data == EMPTY && trees == null && region == null) {
            if (sky) Arrays.fill(light, (byte) 0xf0);
            return preview;
        }
        boolean solid = false, open = false, needUp = false, needDown = false;
        for (int c : data) {
            solid |= (c & 65535) != 0;
            open |= (c & 65535) != 65535;
            needUp |= (c & 32768) != 0;
            needDown |= (c & 1) != 0;
        }
        int[] up = needUp && !preview ? columns(sx, sy + 1, sz, level) : EMPTY;
        int[] down = needDown && !preview ? columns(sx, sy - 1, sz, level) : EMPTY;
        var rules = surfaceRules == null ? null : surfaceRules.get();
        var ids = palettes.biomeStrategy().globalMap();
        if (solid || (open && vegetation != null && cell <= 4) || (!layered && y0 < sea)) {
            for (int i = 0; i < (layered ? 64 : 16); i++) {
                int x = (i & 3) * 4 + 2, z = (i & 12) + 2;
                int y = layered ? y0 + ((i >> 4) * 4 + 2) * cell : data[x + z * 16] >>> 16;
                var biome = biome(x0 + x * cell, bottom + Math.min(height - 1, y), z0 + z * cell);
                colors[i] = ids.getIdOrThrow(biome);
                if (!layered) for (int k = 1; k < 4; k++) colors[i + k * 16] = colors[i];
            }
        }
        boolean lit = sky && open && (region == null || cell > 1 || region.intersectsChunk(sx, sz));
        short[] horizon = null;
        for (int i = 0; i < 256; i++) {
            int x = i & 15, z = i >> 4;
            int wx = x0 + x * cell + cell / 2, wz = z0 + z * cell + cell / 2;
            int h = data[i] >>> 16;
            int skyLight = !lit ? 0 : region == null ? 15 : region.maxSkyLight(wx, wz);
            // Coarse pages can lie entirely outside the source's skylit region.
            if (skyLight > 0 && horizon == null && !preview && !(shape != null && data == EMPTY))
                horizon = openings.getUnchecked(LodClipmap.key(level, sx, 0, sz, bottom >> 4));
            int distance = 0;
            long mask = (down[i] & 65535L) | ((data[i] & 65535L) << 16) | ((up[i] & 65535L) << 32);
            var second = density.layer2;
            boolean basin = second != null && !second.opening(wx, wz);
            int water =
                    basin
                            ? second.layout().waterLevel()
                            : !layered && wet(wx, wz) && h < sea ? bottom + sea : Integer.MIN_VALUE;
            if (rules != null && (data[i] & 65535) != 0) rules.begin(wx, wz);
            for (int y = rows - 1; y >= 0; y--) {
                int index = y * 256 + i;
                int base = y0 + y * cell;
                int wy = bottom + base;
                boolean stone = (data[i] & (1 << y)) != 0;
                int state = 0;
                if (stone) {
                    int above = 1 + Long.numberOfTrailingZeros(~(mask >>> (17 + y))) * cell;
                    int below = 1 + Long.numberOfLeadingZeros(~(mask << (48 - y))) * cell;
                    int quart = (x >> 2) + (z & 12) + (y >> 2) * 16;
                    var biome = ids.byIdOrThrow(colors[quart]);
                    if (rules != null) {
                        int surfaceY =
                                Math.min(
                                        bottom + height - 1,
                                        wy + (above == 1 ? cell - 1 : cell / 2));
                        int fluid =
                                surfaceY < water
                                                && (second == null
                                                        || surfaceY
                                                                >= second.layout().minWaterY()
                                                                        - cell)
                                        ? water
                                        : Integer.MIN_VALUE;
                        state = rules.material(biome, wx, surfaceY, wz, above, below, fluid, rock);
                    } else if (!layered) state = overworld(biome, wy, h, above, water);
                    else state = rock;
                }
                if (!layered && wy < water && base + cell > h && (!stone || base < h)) {
                    state = LodFluid.column(false, sea - base, cell, Math.max(0, h - base), state);
                } else if (!stone
                        && basin
                        && second != null
                        && wy < water
                        && wy + cell > second.layout().minWaterY()) {
                    state =
                            LodFluid.column(
                                    false,
                                    water - wy,
                                    cell,
                                    Math.max(0, second.layout().minWaterY() - wy),
                                    0);
                } else if (!stone && lava && base < sea) {
                    state = LodFluid.column(true, sea - base, cell, 0, 0);
                }
                states[index] = state;
                int skyValue = 0;
                if (!stone && skyLight > 0) {
                    if (horizon != null) {
                        while (distance * 256 < horizon.length
                                && horizon[distance * 256 + i] > sy * 16 + y) distance++;
                        // The sky engine reads the regional cap before propagating.
                        skyValue = Math.max(0, skyLight - distance * cell);
                    } else if ((mask >>> (17 + y)) == 0) skyValue = skyLight;
                    if (state != 0 && water > wy) skyValue = Math.max(0, skyValue - (water - wy));
                }
                light[index] =
                        (byte) ((skyValue << 4) | (lava && LodFluid.kind(state) != 0 ? 15 : 0));
            }
        }
        if (open
                && trees != null
                && trees.decorate(key, states)
                && (horizon != null || (lit && region == null)))
            shadeTrees(data, states, light, cell, rows);
        return preview;
    }

    private static void shadeTrees(int[] data, int[] states, byte[] light, int cell, int rows) {
        for (int i = 0; i < 256; i++) {
            int shade = 0;
            for (int y = 16 + 14 / cell; y >= 0; y--) {
                int j = y * 256 + i;
                int state = states[j];
                if (y < rows && (data[i] & (1 << y)) != 0) {
                    shade = 0;
                    continue;
                }
                if (state != 0 && LodFluid.kind(state) == 0)
                    shade = Math.min(15, shade + Block.stateById(state).getLightDampening() * cell);
                if (shade > 0 && y < rows)
                    light[j] = (byte) Math.max(0, (light[j] & 240) - shade * 16);
            }
        }
        diffuse(states, light, cell, rows);
    }

    // Spread light into the canopy from both sides.
    // Loaded and saved sections never use this prediction path.
    private static void diffuse(int[] states, byte[] light, int cell, int rows) {
        for (int step = 1; step >= -1; step -= 2) {
            int edge = step == 1 ? 0 : 15;
            for (int j = 0; j < rows * 256; j++) {
                int i = step == 1 ? j : rows * 256 - 1 - j;
                if ((light[i] & 255) == 240
                        || (states[i] != 0
                                && (LodFluid.kind(states[i]) != 0
                                        || Block.stateById(states[i]).getLightDampening() >= 15)))
                    continue;
                int value = light[i] & 255;
                if ((i & 15) != edge) value = Math.max(value, (light[i - step] & 255) - cell * 16);
                if (((i >> 4) & 15) != edge)
                    value = Math.max(value, (light[i - step * 16] & 255) - cell * 16);
                light[i] = (byte) value;
            }
        }
    }

    private int overworld(Holder<Biome> biome, int y, int h, int above, int water) {
        if (flatHeight >= 0) return above == 1 ? flatBlock : rock;
        boolean habitat = biome.is(MiaBiomes.OVERWORLD_ABYSS);
        if (above <= 4 && (habitat || y + above >= bottom + h - 8)) {
            if (water > y || biome.is(Biomes.DESERT) || biome.is(Biomes.BEACH))
                return id(
                        biome.is(BiomeTags.IS_RIVER) || biome.is(BiomeTags.IS_OCEAN)
                                ? Blocks.GRAVEL
                                : Blocks.SAND);
            if (biome.is(BiomeTags.IS_BADLANDS))
                return id(above == 1 ? Blocks.RED_SAND : Blocks.TERRACOTTA);
            if (above > 1) return id(Blocks.DIRT);
            if (habitat) return id(Blocks.GRASS_BLOCK);
            if (biome.is(Biomes.SNOWY_PLAINS) || biome.is(Biomes.FROZEN_PEAKS) || h > sea + 134)
                return id(Blocks.SNOW_BLOCK);
            return id(Blocks.GRASS_BLOCK);
        }
        return y < 0 ? id(Blocks.DEEPSLATE) : rock;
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
    private void refine(Scratch s, int x0, int y0, int z0, int rows, int cell) {
        double[] fine = s.refined;
        Arrays.fill(fine, Double.NaN);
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
                    if (low > 0 || high <= 0) {
                        if (!layered) continue;
                        double mid =
                                density.sample(
                                        wx + 2 * cell,
                                        bottom + Math.min(height - 1, wy + 2 * cell),
                                        wz + 2 * cell,
                                        cell);
                        if ((mid > 0) == (low > 0)) continue;
                    }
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
