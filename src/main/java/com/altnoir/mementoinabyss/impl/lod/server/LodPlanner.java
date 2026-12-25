package com.altnoir.mementoinabyss.impl.lod.server;

import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import com.altnoir.mementoinabyss.impl.lod.LodLink;
import com.altnoir.mementoinabyss.impl.lod.LodView;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

/** One serial worker per source. Columns spiral outwards independently at each scale. */
final class LodPlanner {
    record Plan(LongArrayList ordered, LongArrayList removed) {}

    private LongOpenHashSet previous = new LongOpenHashSet();
    private final LongOpenHashSet covered = new LongOpenHashSet();

    Plan plan(
            LodView view,
            int radius,
            LodLink link,
            LongArrayList received,
            double focus,
            boolean reorderOnly) {
        // A receipt can arrive while a plan dropping that key is still in flight.
        for (int i = 0; i < received.size(); i++) {
            long key = received.getLong(i);
            if (previous.contains(key)) covered.add(key);
        }
        var ordered = new LongArrayList(Math.max(16384, previous.size()));
        var height = link.sourceHeight();
        int bottom = height.minY() + link.displayYOffset();
        int ax = (int) Math.floor(view.x()), az = (int) Math.floor(view.z());
        int ay = (int) Math.floor(view.y() - bottom);
        int detail = link.detailRadius(view.x(), view.z());
        var ray = view.centerRay();
        int last = LodClipmap.levels(radius, view.base()) - 1;
        for (int level = last; level >= 0; level--) {
            // Each parent covers the entire disc until the next level takes over.
            int span = LodClipmap.span(level);
            int margin = Math.max(32, span);
            int normal = LodClipmap.reach(radius, view.base(), level) + margin;
            boolean extend = detail > 0 && radius + margin > normal;
            int reach = extend ? radius + margin : normal;
            int low = Math.max(0, Math.floorDiv(ay - reach, span));
            int high =
                    Math.min(
                            Math.ceilDiv(height.height(), span) - 1,
                            Math.floorDiv(ay + reach, span));
            if (low > high) continue;
            // Project the same screen point into each scale. With no terrain yet,
            // start halfway along the visible range in the direction of the crosshair.
            double distance = Double.isFinite(focus) ? focus : .5 * (normal - margin);
            if (!extend
                    || !LodClipmap.inDetail(
                            detail, span, view.x() + distance * ray.x, view.z() + distance * ray.z))
                distance = Math.min(distance, normal - margin);
            int cx = (int) Math.floor((view.x() + distance * ray.x) / span);
            int cz = (int) Math.floor((view.z() + distance * ray.z) / span);
            int cy =
                    Math.clamp(
                            (int) Math.floor((view.y() + distance * ray.y - bottom) / span),
                            low,
                            high);
            int extent =
                    extend
                            ? Math.max(normal, Math.max(Math.abs(ax), Math.abs(az)) + detail + span)
                            : normal;
            // Only the order changes. Keep the full camera-centred disc behind us.
            int shift =
                    Math.max(
                            Math.abs(cx - Math.floorDiv(ax, span)),
                            Math.abs(cz - Math.floorDiv(az, span)));
            // Include both tangent columns when the camera lies on a grid line.
            int rings = Math.floorDiv(extent, span) + 1 + shift;
            int dx = 0, dz = 0, sx = 1, sz = 0;
            for (int i = 0; i < (2 * rings + 1) * (2 * rings + 1); i++) {
                int x = cx + dx, z = cz + dz;
                if ((dx == dz && dx != 0) || (dx < 0 && dx == -dz) || (dx > 0 && dx == 1 - dz)) {
                    int t = sx;
                    sx = -sz;
                    sz = t;
                }
                dx += sx;
                dz += sz;

                int left = x * span, back = z * span;
                int limit =
                        extend
                                        && LodClipmap.inDetail(
                                                detail, span, left + span * .5, back + span * .5)
                                ? reach
                                : normal;
                double remaining =
                        (double) limit * limit
                                - view.distanceSquared(
                                        left, view.y(), back, left + span, view.y(), back + span);
                if (remaining < 0) continue;
                double dy = Math.sqrt(remaining);
                int first = Math.max(low, (int) Math.ceil((view.y() - bottom - dy) / span) - 1);
                int end = Math.min(high, (int) Math.floor((view.y() - bottom + dy) / span));
                // The last page can extend above the dimension's ceiling.
                if (view.y() - dy > bottom + height.height()) continue;
                for (int y = 0; cy - y >= first || cy + y <= end; y++) {
                    if (cy - y >= first && cy - y <= end)
                        ordered.add(LodClipmap.key(level, x, cy - y, z, height.minY() >> 4));
                    if (y != 0 && cy + y <= end && cy + y >= first)
                        ordered.add(LodClipmap.key(level, x, cy + y, z, height.minY() >> 4));
                }
            }
        }
        var removed = new LongArrayList();
        // A turn or a more accurate depth changes the order, never the coverage.
        if (!reorderOnly) {
            var next = new LongOpenHashSet(ordered);
            for (var it = previous.iterator(); it.hasNext(); ) {
                long key = it.nextLong();
                if (!next.contains(key)) {
                    covered.remove(key);
                    removed.add(key);
                }
            }
            previous = next;
        }
        // Only the unfinished spiral and membership changes reach the server thread.
        ordered.removeIf((long key) -> covered.contains(key));
        return new Plan(ordered, removed);
    }
}
