package com.altnoir.mementoinabyss.impl.lod.server;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import com.altnoir.mementoinabyss.impl.lod.LodLink;
import com.altnoir.mementoinabyss.impl.lod.LodView;
import com.altnoir.mementoinabyss.infrastructure.worldgen.OverworldAbyss;
import com.altnoir.mementoinabyss.infrastructure.worldgen.dimension.MiaDimensions;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import net.minecraft.world.level.Level;

/** One serial worker per stream. A turn only changes queue weights. Movement
 * publishes deltas for membership, distance band and direction, never a full queue. */
final class LodPlanner {
    record Demand(long key, int rank) {}

    private Long2IntOpenHashMap resident = new Long2IntOpenHashMap();

    List<Demand> plan(
            LodView view, int radius, LodLink link, double aheadX, double aheadY, double aheadZ) {
        var next = new Long2IntOpenHashMap(Math.max(16384, resident.size()));
        var delta = new ArrayList<Demand>();
        var height = link.sourceHeight();
        int bottom = height.minY() + link.displayYOffset();
        int ax = (int) Math.floor(view.x()), az = (int) Math.floor(view.z());
        int ay = (int) Math.floor(view.y() - bottom);
        boolean abyss = link.source().equals(MiaDimensions.THE_ABYSS_LEVEL);
        var config = MementoInAbyss.CONFIGS.worldGenSection;
        int wall =
                abyss || link.source().equals(MiaDimensions.GREAT_FAULT_LEVEL)
                        ? config.abyssRadius.get()
                        : link.source().equals(Level.OVERWORLD)
                                        && config.overworldAbyssEnabled.get()
                                ? OverworldAbyss.configuredRadius()
                                : 0;
        for (int level = 0; level < LodClipmap.levels(radius, view.base()); level++) {
            int span = LodClipmap.span(level);
            int reach = LodClipmap.reach(radius, view.base(), level) + Math.max(32, span);
            // Keep the parent ring inside the transition, including prefetch for motion.
            // L1 covers missing native children all the way to the camera.
            double inner = level <= 1 ? 0 : Math.max(0, (view.base() * .32 - 32) * (1 << level));
            int low = Math.max(0, Math.floorDiv(ay - reach, span));
            int high =
                    Math.min(
                            Math.ceilDiv(height.height(), span) - 1,
                            Math.floorDiv(ay + reach, span));
            if (low > high) continue;
            for (int x = Math.floorDiv(ax - reach, span); x <= Math.floorDiv(ax + reach, span); x++)
                for (int z = Math.floorDiv(az - reach, span);
                        z <= Math.floorDiv(az + reach, span);
                        z++) {
                    double left = x * (double) span, back = z * (double) span;
                    double dx = left + span * .5 - view.x(), dz = back + span * .5 - view.z();
                    int sector = ((int) Math.round(Math.atan2(dz, dx) * 4 / Math.PI)) & 7;
                    double r = wall == 0 ? 0 : Math.hypot(left + span * .5, back + span * .5);
                    for (int y = low; y <= high; y++) {
                        double floor = bottom + y * span;
                        double d =
                                view.distanceSquared(
                                        left,
                                        floor,
                                        back,
                                        left + span,
                                        Math.min(floor + span, bottom + height.height()),
                                        back + span);
                        if (d > (double) reach * reach) continue;
                        if (d < inner * inner) continue;
                        double dy = floor + span * .5 - view.y();
                        long key = LodClipmap.key(level, x, y, z, height.minY() >> 4);
                        double distance = Math.sqrt(d);
                        double ahead =
                                Math.sqrt(sq(dx - aheadX) + sq(dy - aheadY) + sq(dz - aheadZ));
                        double score = Math.min(distance, ahead + 32);
                        if (wall > 0) {
                            // Source coordinates follow the widening abyss and both seams.
                            // Prioritize exposed walls and openings, but never assume that
                            // an empty-looking shaft contains no bridge or floating island.
                            double sy = link.sourceY(floor + span * .5);
                            double ring = wall * (abyss ? 1 + Math.clamp(sy / 512., 0, 1) : 1);
                            double edge = Math.abs(r - ring);
                            if (edge < 48 + span * .71) score *= .55;
                            else if (r + span * .71 < ring - 48) score *= 1.25;
                            if (ring + span >= r
                                    && Math.min(sy - height.minY(), height.maxY() - sy)
                                            < 64 + span * .5) score *= .75;
                        }
                        int band = (int) (score / Math.max(32, span * 2));
                        int rank = ((1 + level * 5 + band) << 3) | sector;
                        next.put(key, rank);
                        if (resident.get(key) != rank) delta.add(new Demand(key, rank));
                    }
                }
        }
        for (var it = resident.keySet().iterator(); it.hasNext(); ) {
            long key = it.nextLong();
            if (!next.containsKey(key)) delta.add(new Demand(key, 0));
        }
        resident = next;
        delta.sort(Comparator.comparingInt(Demand::rank));
        return delta;
    }

    private static double sq(double x) {
        return x * x;
    }
}
