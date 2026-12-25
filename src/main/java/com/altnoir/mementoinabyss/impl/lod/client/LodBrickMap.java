package com.altnoir.mementoinabyss.impl.lod.client;

import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload.Section;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.function.LongPredicate;
import lombok.AccessLevel;
import lombok.Getter;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.world.level.ChunkPos;

/** Each toroidal slot is stamped with its full 3D coordinate. A nonzero pointer
 * identifies a resident section, including known air. */
final class LodBrickMap {
    static final int BRICK_WORDS = 384;
    private static final int OCCUPANCY_SHIFT = 23;
    private static final int UNIFORM_MATERIAL = 1 << (OCCUPANCY_SHIFT - 1);
    private static final int SLOT_MASK = UNIFORM_MATERIAL - 1;
    private static final int GROUPS = LodClipmap.SIDE / 4;
    final LodBuffer directory;
    // Eight brick tags, 4³ biome colours and an optional pair of boundary light planes.
    final LodBuffer stacks = new LodBuffer(10);
    final LodBuffer mixed = new LodBuffer(BRICK_WORDS);
    private static final int GROUP_COUNT = LodClipmap.LEVELS * GROUPS * GROUPS * GROUPS;
    // The native window can be wider than the entire finest clipmap. Keep
    // coverage separate so a coarse parent cannot cover a missing native child.
    final LodBuffer masks;
    final LodBuffer tints = new LodBuffer(64 * 4);
    final LodBuffer materials;
    final LodBuffer[] buffers;
    private final int sectionCount, minSection;
    private final Long2LongOpenHashMap hashes = new Long2LongOpenHashMap();
    private final LongOpenHashSet covered = new LongOpenHashSet();

    @Getter(AccessLevel.PACKAGE)
    private int coarseCount;

    LodBrickMap(int minSection, int height, LodBuffer materials) {
        this.minSection = minSection;
        sectionCount = height / 16;
        directory = new LodBuffer(4, LodClipmap.slots(sectionCount));
        masks = new LodBuffer(2, GROUP_COUNT + 32 * 32 * Math.ceilDiv(sectionCount, 4));
        this.materials = materials;
        buffers = new LodBuffer[] {directory, stacks, mixed, materials, masks, tints};
    }

    int getCount() {
        return hashes.size();
    }

    boolean hasSection(long key) {
        return hashes.containsKey(key);
    }

    long residentHash(long key) {
        return hashes.get(key);
    }

    void apply(Section section, LodMaterials resolver, ClientLevel world) {
        long key = section.key();
        if (hashes.get(key) == section.contentHash()) return;
        int level = LodClipmap.level(key);
        int x = SectionPos.x(key), y = LodClipmap.y(key, minSection), z = SectionPos.z(key);
        int index = LodClipmap.slot(sectionCount, level, x, y, z);
        var entry = directory.getIfPresent(index);
        if (entry != null) remove(index, level, entry);
        int[] stack = new int[stacks.stride];
        int[] palette = section.palette();
        int[] ids = new int[palette.length];
        for (int i = 0; i < palette.length; i++)
            if (palette[i] != 0) ids[i] = resolver.id(palette[i]);
        for (int i = 0; i < 8; i++) {
            int origin = 8 * ((i & 1) + 16 * ((i >> 1 & 1) + 16 * (i >> 2)));
            stack[i] = brick(section, ids, origin);
        }
        if (ids.length != 1 || ids[0] != 0) {
            int[] grid = new int[tints.stride];
            fillTints(grid, section, world, x, z, level);
            stack[8] = tints.intern(grid) * tints.stride + 1;
        }
        if (section.light().length > 4096) {
            int[] plane = new int[BRICK_WORDS];
            int cursor = 4096;
            if (y == 0) {
                writePlane(plane, 0, section, cursor);
                cursor += 256;
            }
            if (y == sectionCount - 1) writePlane(plane, 64, section, cursor);
            stack[9] = mixed.intern(plane) + 1;
        }
        // Retain one stack for identical air, solid and repeated brick layouts.
        int slot = stacks.intern(stack);
        int pointer = slot * stacks.stride + 1;
        directory.set(index, new int[] {x, y, z, pointer});
        hashes.put(key, section.contentHash());
        if (level != 0) coarseCount++;
        mask(level, x, y, z, stack[8] == 0);
    }

    private static void fillTints(
            int[] data, Section section, ClientLevel world, int x, int z, int level) {
        var registry = world.registryAccess().lookupOrThrow(Registries.BIOME);
        int[] ids = section.biomes();
        for (int i = 0; i < 64; i++) {
            int biomeId = ids[ids.length == 1 ? 0 : i];
            if (i >= 16 && (ids.length == 1 || ids[i - 16] == biomeId)) {
                System.arraycopy(data, (i - 16) * 4, data, i * 4, 4);
                continue;
            }
            var biome = registry.byId(biomeId);
            if (biome == null) continue;
            int wx = (x * 16 + (i & 3) * 4 + 2) << level, wz = (z * 16 + (i & 12) + 2) << level;
            data[4 * i] = BiomeColors.GRASS_COLOR_RESOLVER.getColor(biome, wx, wz);
            data[4 * i + 1] = BiomeColors.FOLIAGE_COLOR_RESOLVER.getColor(biome, wx, wz);
            data[4 * i + 2] = BiomeColors.DRY_FOLIAGE_COLOR_RESOLVER.getColor(biome, wx, wz);
            data[4 * i + 3] = BiomeColors.WATER_COLOR_RESOLVER.getColor(biome, wx, wz);
        }
    }

    // Only confirmed air is skippable. A hole may still have a parent.
    private void mask(int level, int x, int y, int z, boolean skip) {
        int group =
                ((level * GROUPS + Math.floorMod(y >> 2, GROUPS)) * GROUPS
                                        + Math.floorMod(z >> 2, GROUPS))
                                * GROUPS
                        + Math.floorMod(x >> 2, GROUPS);
        setBit(group, x, y, z, skip);
    }

    private void setBit(int group, int x, int y, int z, boolean skip) {
        int[] row = masks.getIfPresent(group);
        if (row == null) {
            if (!skip) return;
            row = new int[2];
            masks.set(group, row);
        }
        int bit = (x & 3) | ((z & 3) << 2) | ((y & 3) << 4);
        if (((row[bit >> 5] & (1 << bit)) != 0) != skip) {
            row[bit >> 5] ^= 1 << bit;
            masks.dirty.set(group);
        }
    }

    private static void writePlane(int[] stack, int offset, Section section, int cursor) {
        for (int i = 0; i < 256; i += 4) {
            int packed = 0;
            for (int j = 0; j < 4; j++) packed |= section.light(cursor + i + j) << (j * 8);
            stack[offset + i / 4] = packed;
        }
    }

    private int brick(Section section, int[] ids, int origin) {
        int first = ids[section.index(origin)] | section.light(origin) << 16;
        if (ids.length == 1 && section.uniformLight()) return first;
        int[] data = null;
        int i = 0, mask = 0, uniform = UNIFORM_MATERIAL;
        for (int y = 0; y < 8; y++)
            for (int z = 0; z < 8; z++) {
                int row = origin + 16 * (z + y * 16);
                int octant = (y >= 4 ? 4 : 0) | (z >= 4 ? 2 : 0);
                for (int x = 0; x < 8; x++, i++) {
                    int material = ids[section.index(row + x)];
                    if (material != (first & 65535)) uniform = 0;
                    int light = section.light(row + x);
                    if (material != 0) mask |= 1 << (octant + (x >= 4 ? 1 : 0));
                    if (data == null) {
                        if ((material | light << 16) == first) continue;
                        data = new int[BRICK_WORDS];
                        for (int j = 0; j < i; j++) put(data, j, first & 65535, first >>> 16);
                    }
                    put(data, i, material, light);
                }
            }
        if (data == null) return first;
        int slot = mixed.intern(data);
        if (slot > SLOT_MASK) throw new IllegalStateException("LOD brick pool exhausted");
        return Integer.MIN_VALUE | (mask << OCCUPANCY_SHIFT) | uniform | slot;
    }

    private static void put(int[] data, int i, int material, int light) {
        data[i >> 1] |= material << ((i & 1) * 16);
        data[256 + (i >> 2)] |= light << ((i & 3) * 8);
    }

    void retain(LongPredicate keep) {
        for (long key : hashes.keySet().toLongArray()) {
            if (keep.test(key)) continue;
            int level = LodClipmap.level(key);
            int index =
                    LodClipmap.slot(
                            sectionCount,
                            level,
                            SectionPos.x(key),
                            LodClipmap.y(key, minSection),
                            SectionPos.z(key));
            remove(index, level, directory.get(index));
        }
    }

    private void remove(int index, int level, int[] entry) {
        int slot = (entry[3] - 1) / stacks.stride;
        int[] stack = stacks.get(slot);
        for (int i = 0; i < 8; i++) if (stack[i] < 0) mixed.release(stack[i] & SLOT_MASK);
        if (stack[8] != 0) tints.release((stack[8] - 1) / tints.stride);
        if (stack[9] != 0) mixed.release(stack[9] - 1);
        stacks.release(slot);
        mask(level, entry[0], entry[1], entry[2], false);
        hashes.remove(LodClipmap.key(level, entry[0], entry[1], entry[2], minSection));
        if (level != 0) coarseCount--;
        directory.set(index, null);
    }

    // Sodium implements the same LevelRenderer readiness query.
    void updateCoverage(LocalPlayer player, LevelRenderer renderer, int distance) {
        var level = player.level();
        var center = player.chunkPosition();
        var eye = player.getEyePosition();
        var pos = new BlockPos.MutableBlockPos();
        int radius = distance * 16;
        // Clear departed columns before writing aliased slots after a teleport.
        for (var it = covered.iterator(); it.hasNext(); ) {
            long key = it.nextLong();
            int x = ChunkPos.getX(key), z = ChunkPos.getZ(key);
            if (Math.abs(x - center.x()) <= distance
                    && Math.abs(z - center.z()) <= distance
                    && ChunkTrackingView.isInViewDistance(center.x(), center.z(), distance, x, z))
                continue;
            for (int i = 0; i < sectionCount; i++) setCoverage(x, i, z, false);
            it.remove();
        }
        for (int x = center.x() - distance; x <= center.x() + distance; x++)
            for (int z = center.z() - distance; z <= center.z() + distance; z++) {
                boolean nearby =
                        ChunkTrackingView.isInViewDistance(center.x(), center.z(), distance, x, z);
                if (!nearby) continue;
                var chunk = level.getChunkSource().getChunk(x, z, false);
                if (chunk == null && !covered.remove(ChunkPos.pack(x, z))) continue;
                if (chunk != null) covered.add(ChunkPos.pack(x, z));
                for (int i = 0; i < sectionCount; i++) {
                    int y = (minSection + i) << 4;
                    boolean ready =
                            chunk != null
                                    && y < eye.y + radius
                                    && y + 16 > eye.y - radius
                                    && (chunk.getSection(i).hasOnlyAir()
                                            || renderer.isSectionCompiledAndVisible(
                                                    pos.set(x << 4, y, z << 4)));
                    setCoverage(x, i, z, ready);
                }
            }
    }

    private void setCoverage(int x, int y, int z, boolean ready) {
        int group = GROUP_COUNT + (((y >> 2) * 32 + ((z >> 2) & 31)) * 32 + ((x >> 2) & 31));
        setBit(group, x, y, z, ready);
    }

    void clearCoverage() {
        for (long key : covered)
            for (int i = 0; i < sectionCount; i++)
                setCoverage(ChunkPos.getX(key), i, ChunkPos.getZ(key), false);
        covered.clear();
    }
}
