package com.altnoir.mementoinabyss.impl.lod.client;

import com.altnoir.mementoinabyss.impl.lod.LodSection;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload.Section;
import java.util.List;
import java.util.function.IntBinaryOperator;
import lombok.AccessLevel;
import lombok.Getter;

/** A column is just a directory. Each section owns its fine bricks and one adjacent mip.
 * A uniform tag stores material and light inline. A negative tag indexes the mixed pool. */
final class LodBrickMap {
    static final int DIRECTORY_SIDE = 512;
    // Keep in sync with cross_dimension_lod.fsh. Cell size, eight fine tags, one parent tag.
    static final int SECTION_WORDS = 10;
    static final int BRICK_WORDS = 256 + 128; // 512 ushort materials, then 512 light bytes.
    // Mixed tags: sign bit, eight occupied octants (YZX), 23-bit pool slot.
    private static final int OCCUPANCY_SHIFT = 23;
    private static final int SLOT_MASK = (1 << OCCUPANCY_SHIFT) - 1;
    // Each dimension boundary has a 16² fine plane and an 8² parent plane, packed as bytes.
    private static final int PLANE_WORDS = 64 + 16;
    final LodBuffer columns = new LodBuffer(4, DIRECTORY_SIDE * DIRECTORY_SIDE);
    final LodBuffer stacks;
    final LodBuffer mixed = new LodBuffer(BRICK_WORDS);
    private final int sectionCount;

    @Getter(AccessLevel.PACKAGE)
    private int count;

    LodBrickMap(int height) {
        sectionCount = height / 16;
        stacks = new LodBuffer(sectionCount * SECTION_WORDS + 2 * PLANE_WORDS);
    }

    boolean contains(int x, int z) {
        int[] entry = columns.getIfPresent(index(x, z));
        return entry != null && entry[0] == x && entry[1] == z;
    }

    private static int index(int x, int z) {
        return (z & (DIRECTORY_SIDE - 1)) * DIRECTORY_SIDE + (x & (DIRECTORY_SIDE - 1));
    }

    void apply(
            int x, int z, boolean replacement, List<Section> sections, IntBinaryOperator resolve) {
        int index = index(x, z);
        int[] entry = columns.getIfPresent(index);
        if (entry != null && (replacement || entry[0] != x || entry[1] != z)) {
            remove(entry[0], entry[1]);
            entry = null;
        }
        int slot;
        if (entry == null) {
            slot = stacks.allocate();
            columns.set(index, new int[] {x, z, 1, slot * stacks.stride});
            count++;
        } else slot = entry[3] / stacks.stride;

        int[] stack = stacks.get(slot);
        for (Section section : sections) {
            int offset = section.sectionY() * SECTION_WORDS;
            release(stack, offset);
            stack[offset] = section.cellSize();
            writeLevel(stack, offset + 1, section, false, resolve);
            if (section.cellSize() < 16)
                writeLevel(stack, offset + 9, LodSection.coarser(section), true, resolve);
        }
        stacks.dirty.set(slot);
    }

    private void writeLevel(
            int[] stack, int first, Section section, boolean coarse, IntBinaryOperator resolve) {
        int width = 16 / section.cellSize();
        int[] palette = section.palette();
        int[] ids = new int[palette.length];
        for (int i = 0; i < palette.length; i++)
            if (palette[i] != 0) ids[i] = resolve.applyAsInt(palette[i], section.biome());
        for (int b = 0; b < (width == 16 ? 8 : 1); b++) {
            int origin = 8 * ((b & 1) + width * ((b >> 1 & 1) + width * (b >> 2)));
            stack[first + b] = brick(section, ids, origin, width);
        }
        int plane = sectionCount * SECTION_WORDS + (coarse ? 64 : 0);
        int cursor = section.volume();
        if (section.sectionY() == 0) {
            writePlane(stack, plane, section, cursor, width);
            cursor += width * width;
        }
        if (section.sectionY() == sectionCount - 1)
            writePlane(stack, plane + PLANE_WORDS, section, cursor, width);
    }

    private static void writePlane(
            int[] stack, int offset, Section section, int cursor, int width) {
        for (int i = 0; i < width * width; i += 4) {
            int packed = 0;
            for (int j = 0; j < 4 && i + j < width * width; j++)
                packed |= section.light(cursor + i + j) << (j * 8);
            stack[offset + i / 4] = packed;
        }
    }

    private int brick(Section section, int[] ids, int origin, int width) {
        int first = ids[section.index(origin)] | section.light(origin) << 16;
        if (ids.length == 1 && section.uniformLight()) return first;
        int edge = Math.min(width, 8);
        int slot = -1;
        int[] data = null;
        int half = edge >> 1;
        int i = 0, mask = 0;
        for (int y = 0; y < edge; y++)
            for (int z = 0; z < edge; z++) {
                int row = origin + width * (z + y * width);
                int octant = (y >= half ? 4 : 0) | (z >= half ? 2 : 0);
                for (int x = 0; x < edge; x++, i++) {
                    int material = ids[section.index(row + x)];
                    int light = section.light(row + x);
                    if (material != 0) mask |= 1 << (octant + (x >= half ? 1 : 0));
                    if (data == null) {
                        if ((material | light << 16) == first) continue;
                        slot = mixed.allocate();
                        data = mixed.get(slot);
                        for (int j = 0; j < i; j++) put(data, j, first & 65535, first >>> 16);
                    }
                    put(data, i, material, light);
                }
            }
        return slot < 0 ? first : Integer.MIN_VALUE | (mask << OCCUPANCY_SHIFT) | slot;
    }

    private static void put(int[] data, int i, int material, int light) {
        data[i >> 1] |= material << ((i & 1) * 16);
        data[256 + (i >> 2)] |= light << ((i & 3) * 8);
    }

    private void release(int[] stack, int offset) {
        for (int i = offset + 1; i < offset + SECTION_WORDS; i++) {
            int tag = stack[i];
            if (tag < 0) mixed.release(tag & SLOT_MASK);
            stack[i] = 0;
        }
    }

    void remove(int x, int z) {
        int index = index(x, z);
        int[] entry = columns.getIfPresent(index);
        if (entry == null || entry[0] != x || entry[1] != z) return;
        int slot = entry[3] / stacks.stride;
        int[] stack = stacks.get(slot);
        for (int i = 0; i < sectionCount; i++) release(stack, i * SECTION_WORDS);
        stacks.release(slot);
        columns.set(index, null);
        count--;
    }
}
