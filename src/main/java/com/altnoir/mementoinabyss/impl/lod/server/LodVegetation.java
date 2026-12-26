package com.altnoir.mementoinabyss.impl.lod.server;

import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import com.altnoir.mementoinabyss.infrastructure.worldgen.biome.MiaBiomes;
import com.altnoir.mementoinabyss.init.MiaBlocks;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import it.unimi.dsi.fastutil.HashCommon;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.tags.BiomeTags;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import org.jspecify.annotations.Nullable;

/** Seeded root positions in world space. Neighbouring pages clip the same tree independently. */
final class LodVegetation {
    private enum Species {
        SKYFOG(MiaBlocks.SKYFOG_LOG.get(), MiaBlocks.SKYFOG_LEAVES.get(), 6, 5, 3),
        DUSKVEIL(MiaBlocks.DUSKVEIL_LOG.get(), MiaBlocks.DUSKVEIL_LEAVES.get(), 15, 7, 5),
        FOSSIL(MiaBlocks.FOSSILIZED_LOG.get(), Blocks.AIR, 4, 7, 2),
        VERDANT(MiaBlocks.VERDANT_STEM.get(), MiaBlocks.VERDANT_LEAVES.get(), 10, 7, 5),
        PRIMO(MiaBlocks.PRIMO_STEM.get(), MiaBlocks.PRIMO_CAP.get(), 6, 6, 3),
        INVERTED(MiaBlocks.INVERTED_LOG.get(), MiaBlocks.INVERTED_LEAVES.get(), 10, 9, 3),
        SPRUCE(Blocks.SPRUCE_LOG, Blocks.SPRUCE_LEAVES, 7, 6, 3),
        JUNGLE(Blocks.JUNGLE_LOG, Blocks.JUNGLE_LEAVES, 9, 10, 4),
        BIRCH(Blocks.BIRCH_LOG, Blocks.BIRCH_LEAVES, 5, 3, 2),
        OAK(Blocks.OAK_LOG, Blocks.OAK_LEAVES, 4, 4, 2),
        DARK_OAK(Blocks.DARK_OAK_LOG, Blocks.DARK_OAK_LEAVES, 6, 4, 4),
        MANGROVE(Blocks.MANGROVE_LOG, Blocks.MANGROVE_LEAVES, 6, 5, 3),
        CHERRY(Blocks.CHERRY_LOG, Blocks.CHERRY_LEAVES, 6, 4, 3);
        final int log, leaves, height, variation, radius;

        Species(Block log, Block leaves, int height, int variation, int radius) {
            this.log = Block.getId(log.defaultBlockState());
            this.leaves = Block.getId(leaves.defaultBlockState());
            this.height = height;
            this.variation = variation;
            this.radius = radius;
        }
    }

    private record Tree(
            int x, int y, int z, int direction, int height, int random, Species species) {}

    private final LodVolume terrain;
    private final long seed;
    private final int bottom, height;
    private final LoadingCache<Long, List<Tree>> roots =
            CacheBuilder.newBuilder()
                    .maximumSize(4096)
                    .build(
                            new CacheLoader<>() {
                                @Override
                                public List<Tree> load(Long key) {
                                    return findRoots(key);
                                }
                            });

    LodVegetation(LodVolume terrain, long seed, int bottom, int height) {
        this.terrain = terrain;
        this.seed = seed;
        this.bottom = bottom;
        this.height = height;
    }

    private static @Nullable Species species(
            Holder<Biome> biome, boolean ceiling, int y, int roll) {
        if (ceiling && biome.is(MiaBiomes.INVERTED_FOREST))
            return roll < 5 ? Species.INVERTED : null;
        if (biome.is(MiaBiomes.UNDER_FOSSILIZED_FOREST)
                || biome.is(MiaBiomes.UNDER_RICH_FOSSILIZED_FOREST)
                || biome.is(MiaBiomes.UNDER_WATER_FOSSILIZED_FOREST))
            return roll < 4 ? Species.FOSSIL : null;
        if (ceiling) return null;
        if (biome.is(MiaBiomes.DENSE_SKYFOG_FOREST)) return roll < 10 ? Species.SKYFOG : null;
        if (biome.is(MiaBiomes.DUSKVEIL_GARDEN)) return roll < 5 ? Species.DUSKVEIL : null;
        if (biome.is(MiaBiomes.SKYFOG_FOREST)
                || biome.is(MiaBiomes.OVERWORLD_ABYSS)
                || biome.is(MiaBiomes.PRASIOLITE_CAVES)
                || biome.is(MiaBiomes.ABYSS_LUSH_CAVES)
                || (biome.is(MiaBiomes.THE_ABYSS) && y < 300))
            return roll < 6 ? Species.SKYFOG : null;
        if (biome.is(MiaBiomes.FOSSILIZED_FOREST)
                || biome.is(MiaBiomes.RICH_FOSSILIZED_FOREST)
                || biome.is(MiaBiomes.GIANT_FOSSILIZED_FOREST)
                || biome.is(MiaBiomes.SPARSE_GIANT_FOSSILIZED_FOREST))
            return roll < 5 ? Species.FOSSIL : null;
        if (biome.is(MiaBiomes.TEMPTATION_FOREST)) return roll < 4 ? Species.VERDANT : null;
        if (biome.is(MiaBiomes.PRIMO_FOREST)) return roll < 2 ? Species.PRIMO : null;
        if (biome.is(MiaBiomes.ABYSS_MANGROVE_SWAMP) || biome.is(Biomes.MANGROVE_SWAMP))
            return roll < 5 ? Species.MANGROVE : null;
        if (biome.is(BiomeTags.IS_TAIGA)) return roll < 7 ? Species.SPRUCE : null;
        if (biome.is(BiomeTags.IS_JUNGLE)) return roll < 8 ? Species.JUNGLE : null;
        if (biome.is(Biomes.CHERRY_GROVE)) return roll < 5 ? Species.CHERRY : null;
        if (biome.is(Biomes.DARK_FOREST)) return roll < 7 ? Species.DARK_OAK : null;
        if (biome.is(BiomeTags.IS_FOREST) && roll < 6)
            return biome.is(Biomes.BIRCH_FOREST) || roll == 0 ? Species.BIRCH : Species.OAK;
        return null;
    }

    private List<Tree> findRoots(long key) {
        int level = LodClipmap.level(key), span = LodClipmap.span(level);
        int sx = SectionPos.x(key), sz = SectionPos.z(key), sy = LodClipmap.y(key, bottom >> 4);
        var here = terrain.columns(sx, sy, sz, level);
        var trees = new ArrayList<Tree>();
        int[] lower = null, upper = null;
        for (int z = 0; z < span; z += 4)
            for (int x = 0; x < span; x += 4) {
                int bx = sx * span + x, bz = sz * span + z;
                long hash = HashCommon.mix(seed ^ ((long) bx << 32) ^ (bz & 0xffffffffL));
                int wx = bx + ((int) hash & 3), wz = bz + ((int) (hash >>> 2) & 3);
                int i = ((wx >> level) & 15) + (((wz >> level) & 15) << 4);
                int mask = here[i] & 65535;
                if (mask == 0) continue;
                int floors = mask & ~(mask >>> 1), ceilings = mask & ~(mask << 1);
                for (int direction = 1; direction >= -1; direction -= 2) {
                    int candidates = direction > 0 ? floors : ceilings;
                    for (; candidates != 0; candidates &= candidates - 1) {
                        int k = Integer.numberOfTrailingZeros(candidates);
                        if (k == 15 && direction > 0) {
                            if (upper == null) upper = terrain.columns(sx, sy + 1, sz, level);
                            if ((upper[i] & 1) != 0) continue;
                        } else if (k == 0 && direction < 0) {
                            if (lower == null) lower = terrain.columns(sx, sy - 1, sz, level);
                            if ((lower[i] & 32768) != 0) continue;
                        }
                        int y = sy * span + (k << level) + (direction > 0 ? 1 << level : -1);
                        if (y < 0
                                || y >= height
                                || !terrain.canGrow(wx, bottom + y, wz, here[i] >>> 16)) continue;
                        int random = (int) HashCommon.mix(hash ^ ((long) y >> 3));
                        int roll = random & 15;
                        if (roll >= 10) continue;
                        int soil = bottom + y - direction;
                        var type = species(terrain.biome(wx, soil, wz), direction < 0, soil, roll);
                        if (type == null) continue;
                        int size = type.height + ((random >>> 8) % type.variation);
                        int tip = y + direction * size;
                        if (tip < 0 || tip >= height) continue;
                        if (clear(wx, y, wz, tip, level))
                            trees.add(new Tree(wx, y, wz, direction, size, random, type));
                    }
                }
            }
        return List.copyOf(trees);
    }

    // Vanilla's two-layer feature size leaves a single stem at the root and
    // requires a clear 3x3 corridor above it. Reject trees embedded in a cliff.
    private boolean clear(int x, int y, int z, int tip, int level) {
        int tx = x >> level, tz = z >> level;
        for (int dz = (z - 1) >> level; dz <= (z + 1) >> level; dz++)
            for (int dx = (x - 1) >> level; dx <= (x + 1) >> level; dx++) {
                int root = y + (dx == tx && dz == tz ? 0 : Integer.signum(tip - y));
                int lo = Math.min(root, tip) >> level, hi = Math.max(root, tip) >> level;
                for (int sy = lo >> 4; sy <= hi >> 4; sy++) {
                    int mask =
                            (-1 << Math.max(0, lo - sy * 16))
                                    & ((1 << Math.min(16, hi - sy * 16 + 1)) - 1);
                    int[] data = terrain.columns(dx >> 4, sy, dz >> 4, level);
                    if ((data[(dx & 15) + 16 * (dz & 15)] & mask) != 0) return false;
                }
            }
        return true;
    }

    boolean decorate(long key, int[] states) {
        boolean grows = false;
        int level = LodClipmap.level(key), span = LodClipmap.span(level);
        int sx = SectionPos.x(key), sz = SectionPos.z(key), sy = LodClipmap.y(key, bottom >> 4);
        int range = Math.ceilDiv(23, span);
        // At four blocks per sample a typical crown fits in the trunk's cell.
        // Only the vertical neighbours can contribute to this page.
        int border = level == 2 ? 0 : 1;
        for (int y = Math.max(0, sy - range); y <= Math.min((height - 1) / span, sy + range); y++)
            for (int z = sz - border; z <= sz + border; z++)
                for (int x = sx - border; x <= sx + border; x++) {
                    long page = LodClipmap.key(level, x, y, z, bottom >> 4);
                    for (Tree tree : roots.getUnchecked(page))
                        grows |= draw(tree, sx * span, sy * span, sz * span, level, states);
                }
        return grows;
    }

    private static boolean draw(Tree tree, int x0, int y0, int z0, int level, int[] states) {
        var type = tree.species;
        int r = type.radius, h = tree.height, side = 16 << level;
        int x = tree.x - x0, y = tree.y - y0, z = tree.z - z0;
        int end = y + tree.direction * (h + 1);
        if (x < -r - 2
                || x >= side + r + 2
                || z < -r - 2
                || z >= side + r + 2
                || Math.min(y, end) >= side + 15
                || Math.max(y, end) < 0) return false;
        if (level == 2) {
            int top = end >> level;
            for (int k = Math.max(0, Math.min(top, y >> level));
                    k <= Math.min(31, Math.max(top, y >> level));
                    k++) {
                boolean crown = type.leaves != 0 && Math.abs(k - top) <= (r >= 4 ? 1 : 0);
                put(states, x >> level, k, z >> level, crown ? type.leaves : type.log, !crown);
            }
            return true;
        }
        int dx = (tree.random & 16) == 0 ? 1 : -1;
        int dz = (tree.random & 32) == 0 ? 1 : -1;
        boolean fork = type == Species.SKYFOG || type == Species.CHERRY || type == Species.DUSKVEIL;
        for (int t = 0; t <= h + 1; t++) {
            int py = (y + t * tree.direction) >> level;
            if (py < 0 || py >= 32) continue;
            int drop = h - t;
            if (drop >= 1) put(states, x >> level, py, z >> level, type.log, true);
            if (fork && drop >= 1 && drop <= 4) {
                int arm = Math.min(2, 4 - drop);
                put(states, (x + dx * arm) >> level, py, z >> level, type.log, true);
                put(states, x >> level, py, (z + dz * arm) >> level, type.log, true);
            }
            int radius =
                    switch (type) {
                        case FOSSIL -> 0;
                        case SPRUCE ->
                                drop < 0 || t < 2 ? 0 : Math.min(r, 1 + drop / 2) - (drop & 1);
                        case PRIMO, VERDANT -> drop < -1 || drop > 2 ? 0 : drop == -1 ? r - 2 : r;
                        case DUSKVEIL, SKYFOG, CHERRY -> drop > 3 ? 0 : r - Math.abs(drop - 1);
                        default -> drop > 2 ? 0 : drop == -1 || drop == 2 ? r - 1 : r;
                    };
            if (radius <= 0) continue;
            int cx = x + (fork ? dx : 0), cz = z + (fork && drop >= 1 ? dz : 0);
            for (int a = -radius; a <= radius; a++)
                for (int b = -radius; b <= radius; b++) {
                    int edge = a * a + b * b - radius * radius;
                    if (edge > 1
                            || (edge >= -1
                                    && ((tree.random >>> ((a * 7 + b * 3 + t) & 31)) & 1) == 0))
                        continue;
                    put(states, (cx + a) >> level, py, (cz + b) >> level, type.leaves, false);
                }
        }
        return true;
    }

    private static void put(int[] states, int x, int y, int z, int id, boolean trunk) {
        if ((x | z) < 0 || (x | z) >= 16) return;
        int i = x + 16 * z + 256 * y;
        if (states[i] == 0 || (trunk && Block.stateById(states[i]).is(BlockTags.LEAVES)))
            states[i] = id;
    }
}
