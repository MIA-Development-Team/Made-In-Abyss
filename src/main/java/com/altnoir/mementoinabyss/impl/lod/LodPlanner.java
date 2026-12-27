package com.altnoir.mementoinabyss.impl.lod;

import com.altnoir.mementoinabyss.foundation.concurrent.MiaExecutors;
import com.altnoir.mementoinabyss.impl.lod.network.LodViewPayload;
import com.altnoir.mementoinabyss.infrastructure.worldgen.density.HopperAbyssHole;
import com.altnoir.mementoinabyss.infrastructure.worldgen.density.SharedAbyssWall;
import com.altnoir.mementoinabyss.infrastructure.worldgen.dimension.MiaDimensions;
import com.altnoir.mementoinabyss.infrastructure.worldgen.noise.MiaNoiseRouterData;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongArrays;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import net.minecraft.core.SectionPos;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/** One serial worker per source. All dimensions use the same eye and depth masks. */
public final class LodPlanner implements AutoCloseable {
    private static final int MAX_PAGES = 131072;
    // A scan describes one view. Reuse up to four views when the GPU has room.
    private static final int MAX_RESIDENT = 4 * MAX_PAGES;

    private record Plan(LongArrayList ordered, LongArrayList removed, int[] ends) {
        Plan() {
            this(new LongArrayList(), new LongArrayList(), new int[LodClipmap.LEVELS]);
        }
    }

    // Only pages actually admitted to the stream consume residency. Most recent last.
    private final LongLinkedOpenHashSet subscribed = new LongLinkedOpenHashSet();
    private int previousDetail = 100, previousRadius, capacity = MAX_RESIDENT;
    private @Nullable Vec3 sweepCenter;

    private static final Executor CPU =
            MiaExecutors.executor(MiaExecutors.Priority.REAL_CHUNK_CAPTURE);
    private final LodLink link;
    private long lastReport, plannedAt = Long.MIN_VALUE / 2;
    private @Nullable Vec3 planned;
    private @Nullable LodViewPayload plannedView;
    private final int[] cursor = new int[LodClipmap.LEVELS];
    private int unissued, removed, plannedRadius;
    private LongArrayList admitted = new LongArrayList();
    private Plan plan = new Plan();
    private @Nullable CompletableFuture<Plan> planning;

    public LodPlanner(LodLink link) {
        this.link = link;
    }

    // Each consumer admits at its own pace. Hand only admitted keys to the next
    // scan so a moving camera can replace the rest of the list without holes.
    public boolean update(long now, Vec3 center, int radius, LodViewPayload view) {
        if (planning != null && planning.isDone()) {
            plan = planning.join();
            planning = null;
            removed = 0;
            unissued = plan.ordered().size();
            for (int i = 1; i < cursor.length; i++) cursor[i] = plan.ends()[i - 1];
            cursor[0] = 0;
        } else if (planning == null && !hasRemoved() && now - plannedAt >= 2) {
            boolean fresh = view.sequence() > lastReport;
            lastReport = view.sequence();
            if (planned == null
                    || plannedView == null
                    || plannedRadius != radius
                    || plannedView.projection().detail() != view.projection().detail()
                    || !plannedView.projection().similar(view.projection())
                    || planned.distanceToSqr(center) >= 16 * 16) {
                // A fresh report remains useful in flight. Only a discontinuity
                // invalidates the last report, and it stays invalid until a new one arrives.
                if (!fresh && plannedView != null) {
                    view = plannedView;
                    if (planned != null
                            && planned.distanceToSqr(center)
                                    > LodView.FEEDBACK_RANGE * LodView.FEEDBACK_RANGE)
                        view =
                                new LodViewPayload(
                                        view.sequence(), radius, view.projection(), new long[0]);
                }
                start(now, center, radius, view);
                return true;
            } else if (fresh) {
                var refined = plannedView.refine(view);
                if (refined != plannedView) {
                    start(now, planned, radius, refined);
                    return true;
                }
            }
        }
        return false;
    }

    private void start(long now, Vec3 center, int distance, LodViewPayload view) {
        plannedAt = now;
        plannedRadius = distance;
        plannedView = view;
        planned = center;
        var started = admitted;
        admitted = new LongArrayList();
        planning =
                CompletableFuture.supplyAsync(
                        () -> plan(center, distance, view.projection(), view.visibility(), started),
                        CPU);
    }

    public boolean busy() {
        return planning != null;
    }

    public boolean hasRemoved() {
        return removed < plan.removed().size();
    }

    public long remove() {
        return plan.removed().getLong(removed++);
    }

    public int remaining() {
        return unissued;
    }

    public static int weight(int level) {
        return level == 0 ? 8 : level == 1 ? 2 : 1;
    }

    public boolean hasNext(int level) {
        return cursor[level] < plan.ends()[level];
    }

    public long next(int level) {
        long key = plan.ordered().getLong(cursor[level]++);
        admitted.add(key);
        unissued--;
        return key;
    }

    @Override
    public void close() {
        if (planning != null) planning.cancel(false);
    }

    private Plan plan(
            Vec3 eye,
            int radius,
            LodView.Projection projection,
            long[] visibility,
            LongArrayList admitted) {
        for (int i = 0; i < admitted.size(); i++) subscribed.add(admitted.getLong(i));
        var scan = new Scan(eye, radius, projection, visibility);
        // Bound CPU work even for a pathological projection or all-ones depth report.
        // Retry the whole view at a coarser error, never truncate it at one edge.
        while (!scan.run()) scan.depth *= .5;
        var removed = new LongArrayList();
        int previousSize = subscribed.size();
        // The shader clips at the exact radius. Sweep the older pages only
        // after meaningful travel, never once per turn or per new section.
        int detail = projection.detail();
        int step = Math.clamp(radius / 8, 16, 256);
        if (sweepCenter == null
                || eye.distanceToSqr(sweepCenter) >= step * step
                || radius < previousRadius
                || detail < previousDetail) {
            sweepCenter = eye;
            int older = previousSize - scan.touched;
            var it = subscribed.iterator();
            while (older-- > 0) {
                long key = it.nextLong();
                if (scan.retain(key)) continue;
                it.remove();
                removed.add(key);
            }
        }
        previousRadius = radius;
        // Follow pressure down and recovery up. Do not immediately fill the
        // freed space with off-screen pages on the next camera report.
        if (detail == 100) capacity = MAX_RESIDENT;
        else if (detail != previousDetail && previousSize != 0)
            capacity = Math.min(MAX_RESIDENT, previousSize * detail / previousDetail);
        previousDetail = detail;
        int keep = Math.max(scan.touched, Math.min(capacity, MAX_RESIDENT - scan.ordered.size()));
        while (subscribed.size() > keep) removed.add(subscribed.removeFirstLong());
        LongArrays.radixSort(
                scan.priority.elements(), scan.ordered.elements(), 0, scan.ordered.size());
        for (int i = 1; i < scan.ends.length; i++) scan.ends[i] += scan.ends[i - 1];
        return new Plan(scan.ordered, removed, scan.ends);
    }

    private final class Scan {
        private final Vec3 eye;
        private final int radius, height, bottom, discovery;
        private final LodView.Projection view;
        private final long[] visibility;
        private final double shaft, diagonal;
        private final boolean abyss;
        private final int[] ends = new int[LodClipmap.LEVELS];
        private final LongArrayList ordered = new LongArrayList(), priority = new LongArrayList();
        private double depth;
        private int nodes, touched;

        Scan(Vec3 eye, int radius, LodView.Projection view, long[] visibility) {
            this.radius = radius;
            this.view = view;
            this.visibility = visibility;
            height = link.sourceHeight().height();
            bottom = link.sourceHeight().minY();
            this.eye = new Vec3(eye.x, link.sourceY(eye.y) - bottom, eye.z);
            depth = view.depth();
            diagonal = Math.sqrt(1 + 1 / view.right().lengthSqr() + 1 / view.up().lengthSqr());
            discovery = view.discovery();
            abyss = link.source().equals(MiaDimensions.THE_ABYSS_LEVEL);
            shaft =
                    abyss || link.source().equals(MiaDimensions.GREAT_FAULT_LEVEL)
                            ? HopperAbyssHole.abyssRadius()
                            : 0;
        }

        boolean run() {
            nodes = touched = 0;
            ordered.clear();
            priority.clear();
            Arrays.fill(ends, 0);
            int level = LodClipmap.levels(radius, discovery) - 1, span = LodClipmap.span(level);
            int minX = (int) Math.floor((eye.x - radius) / span);
            int maxX = (int) Math.floor((eye.x + radius) / span);
            int minZ = (int) Math.floor((eye.z - radius) / span);
            int maxZ = (int) Math.floor((eye.z + radius) / span);
            for (int z = minZ; z <= maxZ; z++)
                for (int x = minX; x <= maxX; x++)
                    for (int y = 0; y * span < height; y++)
                        if (!visit(level, x, y, z)) return false;
            return true;
        }

        // Rotate the entire frustum about the eye. Its far corners, plus a small
        // translation margin, bound useful detail independently of yaw and pitch.
        boolean retain(long key) {
            int level = LodClipmap.level(key), span = LodClipmap.span(level);
            int y = LodClipmap.y(key, bottom >> 4) * span;
            double h = span * .5, v = Math.min(h, (height - y) * .5);
            double dx = SectionPos.x(key) * span + h - eye.x;
            double dy = y + v - eye.y;
            double dz = SectionPos.z(key) * span + h - eye.z;
            double reach = Math.max(discovery, view.depth() * diagonal + 64) * (1 << level);
            return distanceSquared(dx, dy, dz, h, v) <= sq(Math.min(radius, reach));
        }

        boolean visit(int level, int x, int y, int z) {
            if (++nodes > 800_000 || touched + ordered.size() >= MAX_PAGES) return false;
            int span = LodClipmap.span(level);
            double h = span * .5, v = Math.min(h, (height - y * span) * .5);
            double dx = x * span + h - eye.x, dy = y * span + v - eye.y, dz = z * span + h - eye.z;
            double near = distanceSquared(dx, dy, dz, h, v);
            if (near > sq(radius)) return true;
            // Discovery fills a cheap 360-degree shell. Only visible surfaces and
            // the shaft wall can demand additional descendants, at any distance.
            double reach = discovery * (double) (1 << level);
            boolean background = level == LodClipmap.LEVELS - 1 || near <= sq(reach);
            double w = dot(view.forward(), dx, dy, dz);
            double support = extent(view.forward(), h, v) + 8;
            double low = Math.max(0.01, w - support), high = w + support;
            double limit = depth * (1 << level);
            boolean visible =
                    high > 0
                            && low <= limit
                            && intersects(dx, dy, dz, h, v, low, high, limit, reach);
            if (!background && !visible) return true;
            double far = sq(Math.abs(dx) + h) + sq(Math.abs(dy) + v) + sq(Math.abs(dz) + h);
            if (level == 0
                    || (background && far >= sq(.375 * reach))
                    || (visible && high >= .375 * limit)) {
                long key = LodClipmap.key(level, x, y, z, bottom >> 4);
                if (subscribed.contains(key)) {
                    subscribed.addAndMoveToLast(key);
                    touched++;
                } else {
                    ends[level]++;
                    ordered.add(key);
                    priority.add(
                            ((long) level << 48) | (visible ? 0 : 1L << 47) | (long) (near * 256));
                }
            }
            if (level == 0 || (near > sq(reach * .5) && (!visible || low > limit * .5)))
                return true;
            for (int i = 0; i < 8; i++) {
                int childY = 2 * y + (i >> 2);
                if (childY * (span >> 1) < height
                        && !visit(level - 1, 2 * x + (i & 1), childY, 2 * z + ((i >> 1) & 1)))
                    return false;
            }
            return true;
        }

        private boolean intersects(
                double x,
                double y,
                double z,
                double h,
                double v,
                double near,
                double far,
                double limit,
                double reach) {
            double cx = dot(view.right(), x, y, z), ex = extent(view.right(), h, v);
            double cy = dot(view.up(), x, y, z), ey = extent(view.up(), h, v);
            if (Math.abs(cx) > far + ex || Math.abs(cy) > far + ey) return false;
            if (visibility.length > 0) {
                long mask = (-1L << band(near)) & (-1L >>> (63 - band(far)));
                int left = tile(cx - ex, near, far, LodView.COLUMNS);
                int right = LodView.COLUMNS - 1 - tile(-cx - ex, near, far, LodView.COLUMNS);
                int bottom = tile(cy - ey, near, far, LodView.ROWS);
                int top = LodView.ROWS - 1 - tile(-cy - ey, near, far, LodView.ROWS);
                for (int row = bottom; row <= top; row++)
                    for (int col = left; col <= right; col++)
                        if ((visibility[row * LodView.COLUMNS + col] & mask) != 0) return true;
            }
            // Keep a coarser guard in the frustum until an actual surface is reported.
            if (visibility.length == 0 && near <= Math.min(limit * .25, reach * 1.6)) return true;
            if (shaft == 0) return false;
            // Warm the hopper and the cylindrical fault even before the first depth sample.
            // Never discard a reported ledge, cave or player build based on this estimate.
            double worldY = y + eye.y + bottom;
            if (abyss && worldY + v < MiaNoiseRouterData.ABYSS_FLOOR) return false;
            double wall = shaft * .5;
            if (abyss) {
                // The entrance uses the shared seam instead of the hopper profile.
                if (worldY + v >= bottom + height - 16) wall = shaft + SharedAbyssWall.RELIEF;
                else wall *= Math.clamp(1 + worldY / (8 * 64), 1, 2);
            }
            double radial = Math.sqrt(sq(x + eye.x) + sq(z + eye.z));
            return Math.abs(radial - wall) <= 2 * h + 16 && near <= limit * .5;
        }
    }

    private static int tile(double edge, double near, double far, int count) {
        return Math.clamp((int) ((1 + edge / (edge < 0 ? near : far)) * .5 * count), 0, count - 1);
    }

    private static int band(double depth) {
        return Math.clamp((Float.floatToIntBits((float) depth) >> 20) - (127 + 6) * 8, 0, 63);
    }

    private static double extent(Vec3 row, double h, double v) {
        return (Math.abs(row.x) + Math.abs(row.z)) * h + Math.abs(row.y) * v;
    }

    private static double dot(Vec3 row, double x, double y, double z) {
        return row.x * x + row.y * y + row.z * z;
    }

    private static double distanceSquared(double x, double y, double z, double h, double v) {
        return sq(Math.max(0, Math.abs(x) - h))
                + sq(Math.max(0, Math.abs(y) - v))
                + sq(Math.max(0, Math.abs(z) - h));
    }

    private static double sq(double d) {
        return d * d;
    }
}
