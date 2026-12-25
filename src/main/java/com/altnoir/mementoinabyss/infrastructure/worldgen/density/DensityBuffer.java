package com.altnoir.mementoinabyss.infrastructure.worldgen.density;

import java.util.ArrayList;

/** Exact lengths matter to CacheOnce. A nested fill borrows a different array on the same worker. */
final class DensityBuffer implements AutoCloseable {
    private static final ThreadLocal<ArrayList<DensityBuffer>> FREE =
            ThreadLocal.withInitial(ArrayList::new);
    final double[] values;

    private DensityBuffer(int size) {
        values = new double[size];
    }

    static DensityBuffer take(int size) {
        var free = FREE.get();
        for (int i = free.size() - 1; i >= 0; i--)
            if (free.get(i).values.length == size) return free.remove(i);
        return new DensityBuffer(size);
    }

    @Override
    public void close() {
        var free = FREE.get();
        if (values.length <= 4096 && free.size() < 8) free.add(this);
    }
}
