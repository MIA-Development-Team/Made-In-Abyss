package com.altnoir.mementoinabyss.infrastructure.worldgen.density;

import it.unimi.dsi.fastutil.HashCommon;
import java.util.Arrays;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.jspecify.annotations.Nullable;

/** Direct-mapped columns, local to one graph node and worker. A collision is just a miss. */
final class AbyssColumns<T> {
    private final long[] keys;
    private final Object[] values;
    private @Nullable Blender blender;

    AbyssColumns(int size) {
        keys = new long[size];
        values = new Object[size];
    }

    AbyssColumns<T> forBlender(Blender current) {
        if (blender != current) {
            if (blender != null) Arrays.fill(values, null);
            blender = current;
        }
        return this;
    }

    static long key(int x, int z) {
        return ((long) x << 32) | (z & 0xffffffffL);
    }

    private int index(long key) {
        // A 16x16 chunk fits without conflicts. Mix the chunk coordinates too, since
        // coarse LOD grids revisit the same local X/Z in many different chunks.
        int local = ((int) (key >>> 32) & 15) | (((int) key & 15) << 4);
        return (local ^ (int) HashCommon.mix(key & 0xfffffff0fffffff0L)) & (keys.length - 1);
    }

    @SuppressWarnings("unchecked")
    @Nullable T get(long key) {
        int index = index(key);
        return keys[index] == key ? (T) values[index] : null;
    }

    void put(long key, T value) {
        int index = index(key);
        keys[index] = key;
        values[index] = value;
    }
}
