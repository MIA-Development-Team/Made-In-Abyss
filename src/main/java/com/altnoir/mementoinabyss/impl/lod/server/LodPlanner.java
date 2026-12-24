package com.altnoir.mementoinabyss.impl.lod.server;

import com.altnoir.mementoinabyss.impl.lod.LodView;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.LongFunction;
import net.minecraft.world.level.ChunkPos;

/** Columns share IO and transport. Each 16³ section has its own residency threshold. */
final class LodPlanner {
    record Demand(long key, List<Integer> cells, double priority) {
        boolean needsData(List<Integer> confirmed) {
            if (confirmed.isEmpty()) return true;
            for (int i = 0; i < cells.size(); i++) {
                int cell = cells.get(i), old = confirmed.get(i);
                if (cell != 0 && (old == 0 || cell < old)) return true;
            }
            return false;
        }
    }

    static List<Demand> plan(
            LodView view, int radius, int minY, int maxY, LongFunction<List<Integer>> previous) {
        if (radius <= 0 || radius > 2048 || minY >= maxY || (maxY - minY) % 16 != 0)
            throw new IllegalArgumentException("Invalid LOD view window");
        int centerX = (int) Math.floor(view.x() / 16), centerZ = (int) Math.floor(view.z() / 16);
        int count = (maxY - minY) / 16;
        double reach = radius + LodView.GUARD_BLOCKS;
        int chunks = (int) Math.ceil(reach / 16);
        var empty = Collections.nCopies(count, 0);
        var result = new ArrayList<Demand>();
        for (int x = centerX - chunks; x <= centerX + chunks; x++) {
            for (int z = centerZ - chunks; z <= centerZ + chunks; z++) {
                double left = x * 16.0, back = z * 16.0;
                if (view.distanceSquared(left, minY, back, left + 16, maxY, back + 16)
                                > reach * reach
                        || !view.visible(
                                left, minY, back, left + 16, maxY, back + 16, LodView.GUARD_BLOCKS))
                    continue;
                long key = ChunkPos.pack(x, z);
                var old = previous.apply(key);
                if (old.isEmpty()) old = empty;
                // Most camera updates leave the layout unchanged. Copy only on the first change.
                List<Integer> cells = old;
                double priority = Double.POSITIVE_INFINITY;
                for (int i = 0; i < count; i++) {
                    int y = minY + i * 16;
                    double d = view.distanceSquared(left, y, back, left + 16, y + 16, back + 16);
                    int prior = old.get(i);
                    int band =
                            d > reach * reach
                                    ? 2
                                    : view.band(left, y, back, left + 16, y + 16, back + 16);
                    if (band == 2) continue;
                    int cell = view.requestedCell(d, prior);
                    if (cell != prior) {
                        if (cells == old) cells = new ArrayList<>(old);
                        cells.set(i, cell);
                    }
                    boolean visible = band == 0 && d <= (double) radius * radius;
                    priority = Math.min(priority, (visible ? 0 : 1e12) + d);
                }
                if (Double.isFinite(priority))
                    result.add(new Demand(key, cells == old ? old : List.copyOf(cells), priority));
            }
        }
        return result;
    }

    private LodPlanner() {}
}
