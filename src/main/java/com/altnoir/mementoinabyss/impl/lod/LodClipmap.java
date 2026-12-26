package com.altnoir.mementoinabyss.impl.lod;

import net.minecraft.core.SectionPos;

/** All levels use 16 cubed samples. X/Z are world aligned, Y starts at the source floor.
 * Keep vanilla section keys intact at level zero for capture and dirty events. */
public final class LodClipmap {
    public static final int MAX_CHUNKS = 2048;
    public static final int MAX_RADIUS = MAX_CHUNKS * 16;
    public static final int LEVELS = 8;
    public static final int SIDE = 120;
    public static final int BASE = 512;
    public static final int MIN_BASE = 192;
    private static final int SHIFT = 12;

    private LodClipmap() {}

    public static int levels(int radius, int base) {
        int levels = 1;
        // Include a parent even at the outer transition when it overlaps the view limit.
        while (levels < LEVELS && radius > (base * 3 / 4) << (levels - 1)) levels++;
        return levels;
    }

    // The Y range never wraps. Sum ceil(count / 2^i) for all preceding levels.
    public static int rows(int count, int level) {
        int n = count - 1;
        return level + 2 * (n - (n >> level)) - Integer.bitCount(n & ((1 << level) - 1));
    }

    public static int slots(int count) {
        return SIDE * SIDE * rows(count, LEVELS);
    }

    public static int reach(int radius, int base, int level) {
        // This is a residency budget only. Leave room for oblique pixels, whose
        // forward depth can be substantially smaller than their distance to the eye.
        int extent = Math.min(BASE, base + base / 4);
        return level == LEVELS - 1 ? radius : Math.min(radius, extent << level);
    }

    public static int span(int level) {
        return 16 << level;
    }

    public static long key(int level, int x, int y, int z, int minSection) {
        return SectionPos.asLong(x, level == 0 ? minSection + y : (level << SHIFT) | y, z);
    }

    public static int level(long key) {
        return Math.max(0, SectionPos.y(key) >> SHIFT);
    }

    public static int y(long key, int minSection) {
        return level(key) == 0 ? SectionPos.y(key) - minSection : SectionPos.y(key) & 4095;
    }

    public static long parent(long key, int minSection) {
        return key(
                level(key) + 1,
                SectionPos.x(key) >> 1,
                y(key, minSection) >> 1,
                SectionPos.z(key) >> 1,
                minSection);
    }

    public static int slot(int count, int level, int x, int y, int z) {
        return ((rows(count, level) + y) * SIDE + Math.floorMod(z, SIDE)) * SIDE
                + Math.floorMod(x, SIDE);
    }
}
