package com.altnoir.mementoinabyss.impl.lod.client;

import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import com.altnoir.mementoinabyss.impl.lod.LodFluid;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload.Section;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.function.LongConsumer;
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

/** Each level has a sparse two-step directory. One stamped 8x8 tile points
 * to the stacks for its resident sections, including known air. */
final class LodBrickMap {
    private static final int MASK_START = 256 + 128; // Material IDs, then packed light.
    static final int BRICK_WORDS = MASK_START + 4; // 2³ and 4³ masks, aligned to 16 bytes.
    private static final int OCCUPANCY_SHIFT = 23;
    private static final int UNIFORM_MATERIAL = 1 << (OCCUPANCY_SHIFT - 1);
    private static final int SLOT_MASK = UNIFORM_MATERIAL - 1;
    // A level spans 640 * 8 = 5120 chunks, wider than the maximum view diameter.
    // The first table is packed from coarse to fine, with a quarter as many entries per level.
    static final int SIDE = 640;
    static final int DIRECTORY_WORDS = 4 * (4 * SIDE * SIDE / 3);
    private static final int GROUPS = 32;
    final LodBuffer directory;
    // Eight brick tags, 4³ biome colours and an optional pair of boundary light planes.
    final LodBuffer stacks = new LodBuffer(10);
    final LodBuffer mixed = new LodBuffer(BRICK_WORDS);
    private static final int GROUP_COUNT = LodClipmap.LEVELS * GROUPS * GROUPS * GROUPS;
    // Keep native coverage separate so a coarse parent cannot cover a missing native child.
    final LodBuffer masks;
    final LodBuffer tints = new LodBuffer(64 * 4);
    final LodBuffer materials;
    final LodBuffer[] buffers;
    private final int sectionCount, minSection;
    private final Long2LongOpenHashMap hashes = new Long2LongOpenHashMap();
    private final Long2IntOpenHashMap air = new Long2IntOpenHashMap();
    private final LongOpenHashSet covered = new LongOpenHashSet();

    @Getter(AccessLevel.PACKAGE)
    private int coarseCount;

    LodBrickMap(int minSection, int height, LodBuffer materials) {
        this.minSection = minSection;
        sectionCount = height / 16;
        int stride = 64 * sectionCount;
        directory = new LodBuffer(stride, Math.ceilDiv(DIRECTORY_WORDS, stride));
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
        remove(key);
        int[] stack = new int[stacks.stride];
        int[] palette = section.palette();
        int[] ids = new int[palette.length];
        boolean hasFluid = false;
        for (int i = 0; i < palette.length; i++) {
            if (palette[i] != 0) ids[i] = resolver.id(palette[i]);
            hasFluid |= LodFluid.kind(palette[i]) != 0;
        }
        for (int i = 0; i < 8; i++) {
            int origin = 8 * ((i & 1) + 16 * ((i >> 1 & 1) + 16 * (i >> 2)));
            stack[i] = brick(section, ids, origin, hasFluid);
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
        // Only immutable stacks can be interned. Pointers into the mixed
        // pool may move when the GPU budget shrinks.
        boolean mutable = stack[9] != 0;
        for (int i = 0; i < 8; i++) mutable |= stack[i] < 0;
        int slot = mutable ? stacks.allocate(stack) : stacks.intern(stack);
        int pointer = slot * stacks.stride + 1;
        pointer(level, x, y, z, pointer);
        hashes.put(key, section.contentHash());
        if (level != 0) coarseCount++;
        if (stack[8] == 0) air(level, x, y, z, 1);
    }

    // The directory shares a single SSBO between the fixed tile headers and
    // lazily allocated Y columns. Return the previous stack when removing a page.
    private int pointer(int level, int x, int y, int z, int value) {
        int side = SIDE >> level;
        int tx = x >> 3, tz = z >> 3;
        int word = 4 * (side * side / 3 + Math.floorMod(tz, side) * side + Math.floorMod(tx, side));
        int row = word / directory.stride, i = word % directory.stride;
        int[] header = directory.getIfPresent(row);
        if (header == null) {
            header = new int[directory.stride];
            directory.set(row, header);
        }
        if (header[i + 1] != 0 && (header[i] != tx || header[i + 2] != tz)) {
            // Only a long teleport can wrap a still-retiring tile.
            int[] old = directory.get(header[i + 3] * 4 / directory.stride);
            for (int j = 0; j < old.length; j++) {
                if (old[j] != 0)
                    remove(
                            LodClipmap.key(
                                    level,
                                    header[i] * 8 + (j & 7),
                                    j >> 6,
                                    header[i + 2] * 8 + ((j >> 3) & 7),
                                    minSection));
            }
        }
        if (header[i + 1] == 0) {
            header[i] = tx;
            header[i + 2] = tz;
            header[i + 3] = directory.allocate() * (directory.stride / 4);
            directory.dirty.set(row);
        }
        int tile = header[i + 3] * 4 / directory.stride;
        int[] pointers = directory.get(tile);
        int index = (y << 6) + ((z & 7) << 3) + (x & 7);
        int old = pointers[index];
        pointers[index] = value;
        directory.dirty.set(tile);
        if (value != 0) header[i + 1]++;
        else if (--header[i + 1] == 0) {
            directory.release(tile);
            header[i + 3] = 0;
            directory.dirty.set(row);
        }
        return old;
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

    // Only an exact, fully resident 4³ group of air can be skipped. Partial
    // groups that wrap onto the same toroidal slot must never combine.
    private void air(int level, int x, int y, int z, int delta) {
        x >>= 2;
        y >>= 2;
        z >>= 2;
        long key = LodClipmap.key(level, x, y, z, 0);
        int old = air.addTo(key, delta);
        if (old + delta == 0) air.remove(key);
        if (old != 64 && old + delta != 64) return;
        int group =
                ((level * GROUPS + y % GROUPS) * GROUPS + Math.floorMod(z, GROUPS)) * GROUPS
                        + Math.floorMod(x, GROUPS);
        masks.set(group, delta > 0 ? new int[] {x + 480000, (z + 480000) | (y << 20)} : null);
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

    private int brick(Section section, int[] ids, int origin, boolean hasFluid) {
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
        if (hasFluid && uniform == 0) markUniformCells(data);
        int slot = mixed.intern(data);
        if (slot > SLOT_MASK) throw new IllegalStateException("LOD brick pool exhausted");
        return Integer.MIN_VALUE | (mask << OCCUPANCY_SHIFT) | uniform | slot;
    }

    // The index packs Y, Z and X as three bits each. Clear the low bits on each
    // axis to compare with the first material of the sub-brick, ignoring light.
    private static void markUniformCells(int[] data) {
        long pairs = -1L;
        int octants = 255;
        for (int i = 0; i < 512; i++) {
            int x = i & 7, z = i >> 3 & 7, y = i >> 6;
            int id = data[i >> 1] >>> ((i & 1) * 16) & 65535;
            if (id != (data[(i & 0b110_110_110) >> 1] & 65535))
                pairs &= ~(1L << ((x >> 1) + (z >> 1) * 4 + (y >> 1) * 16));
            if (id != (data[(i & 0b100_100_100) >> 1] & 65535))
                octants &= ~(1 << ((x >> 2) + (z >> 2) * 2 + (y >> 2) * 4));
        }
        data[MASK_START] = (int) pairs;
        data[MASK_START + 1] = (int) (pairs >>> 32);
        data[MASK_START + 2] = octants;
    }

    private static void put(int[] data, int i, int material, int light) {
        data[i >> 1] |= material << ((i & 1) * 16);
        data[256 + (i >> 2)] |= light << ((i & 3) * 8);
    }

    void compactBricks(int count) {
        int[] moved = mixed.compact(count);
        int end = mixed.size();
        stacks.remap(
                stack -> {
                    boolean changed = false;
                    for (int i = 0; i < 8; i++) {
                        if (stack[i] >= 0) continue;
                        int slot = stack[i] & SLOT_MASK;
                        if (slot < end) continue;
                        stack[i] = (stack[i] & ~SLOT_MASK) | moved[slot - end];
                        changed = true;
                    }
                    if (stack[9] > end) {
                        stack[9] = moved[stack[9] - end - 1] + 1;
                        changed = true;
                    }
                    return changed;
                });
    }

    void retire(LongConsumer retired, LongPredicate keep) {
        for (var keys = hashes.keySet().iterator(); keys.hasNext(); ) {
            long key = keys.nextLong();
            if (!keep.test(key)) retired.accept(key);
        }
    }

    void remove(long key) {
        if (hashes.remove(key) == 0) return;
        int level = LodClipmap.level(key);
        int x = SectionPos.x(key), y = LodClipmap.y(key, minSection), z = SectionPos.z(key);
        int slot = (pointer(level, x, y, z, 0) - 1) / stacks.stride;
        int[] stack = stacks.get(slot);
        for (int i = 0; i < 8; i++) if (stack[i] < 0) mixed.release(stack[i] & SLOT_MASK);
        if (stack[8] != 0) tints.release((stack[8] - 1) / tints.stride);
        if (stack[9] != 0) mixed.release(stack[9] - 1);
        stacks.release(slot);
        if (stack[8] == 0) air(level, x, y, z, -1);
        if (level != 0) coarseCount--;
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
