package com.altnoir.mementoinabyss.impl.lod.server;

import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import com.altnoir.mementoinabyss.impl.lod.LodLink;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongArrays;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.world.phys.Vec3;

/** One serial worker per source. All dimensions use the same player-space origin. */
final class LodPlanner {
    record Plan(LongArrayList ordered, LongArrayList removed) {}

    private LongOpenHashSet previous = new LongOpenHashSet();
    private final LongOpenHashSet covered = new LongOpenHashSet();

    Plan plan(Vec3 center, int radius, int base, LodLink link, LongArrayList received) {
        for (int i = 0; i < received.size(); i++) {
            long key = received.getLong(i);
            if (previous.contains(key)) covered.add(key);
        }
        var next = new LongOpenHashSet(Math.max(16384, previous.size()));
        var ordered = new LongArrayList();
        var distances = new LongArrayList();
        var height = link.sourceHeight();
        double cy = link.sourceY(center.y) - height.minY();
        int levels = LodClipmap.levels(radius, base);
        for (int level = 0; level < levels; level++) {
            int start = ordered.size();
            int span = LodClipmap.span(level);
            int reach = LodClipmap.reach(radius, base, level);
            // Retain the full dither band plus a movement guard inside the finer shell.
            double inner = level == 0 ? 0 : .75 * (base << (level - 1));
            int low = Math.max(0, (int) Math.floor((cy - reach) / span));
            int high =
                    Math.min(
                            Math.ceilDiv(height.height(), span) - 1,
                            (int) Math.floor((cy + reach) / span));
            if (low > high) continue;
            int minX = (int) Math.floor((center.x - reach) / span);
            int maxX = (int) Math.floor((center.x + reach) / span);
            int minZ = (int) Math.floor((center.z - reach) / span);
            int maxZ = (int) Math.floor((center.z + reach) / span);
            for (int x = minX; x <= maxX; x++) {
                double dx = Math.abs((x + .5) * span - center.x);
                for (int z = minZ; z <= maxZ; z++) {
                    double dz = Math.abs((z + .5) * span - center.z);
                    double near =
                            square(Math.max(0, dx - span * .5))
                                    + square(Math.max(0, dz - span * .5));
                    if (near > square(reach)) continue;
                    double far = square(dx + span * .5) + square(dz + span * .5);
                    for (int y = low; y <= high; y++) {
                        double bottom = y * span, top = Math.min(bottom + span, height.height());
                        double distance =
                                near + square(Math.max(0, Math.max(bottom - cy, cy - top)));
                        if (distance > square(reach)
                                || far + square(Math.max(cy - bottom, top - cy)) < square(inner))
                            continue;
                        long key = LodClipmap.key(level, x, y, z, height.minY() >> 4);
                        next.add(key);
                        if (covered.contains(key)) continue;
                        ordered.add(key);
                        distances.add((long) (distance * 256));
                    }
                }
            }
            // Sort only uncovered pages. Never admit a coarser level ahead of a finer one.
            LongArrays.radixSort(distances.elements(), ordered.elements(), start, ordered.size());
        }
        var removed = new LongArrayList();
        for (var it = previous.iterator(); it.hasNext(); ) {
            long key = it.nextLong();
            if (!next.contains(key)) {
                covered.remove(key);
                removed.add(key);
            }
        }
        previous = next;
        return new Plan(ordered, removed);
    }

    private static double square(double d) {
        return d * d;
    }
}
