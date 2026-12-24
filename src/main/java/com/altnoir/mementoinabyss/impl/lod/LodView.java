package com.altnoir.mementoinabyss.impl.lod;

import java.util.List;
import org.jspecify.annotations.Nullable;

/** Immutable camera-relative side planes plus screen scale. Independent of Minecraft/world access. */
public record LodView(double x, double y, double z, double pixelScale, List<Plane> planes) {
    public static final double TARGET_CELL_PIXELS = 4;
    public static final double GUARD_BLOCKS = 48;

    public LodView {
        if (!Double.isFinite(x)
                || !Double.isFinite(y)
                || !Double.isFinite(z)
                || Math.abs(x) > 30_000_000
                || Math.abs(y) > 30_000_000
                || Math.abs(z) > 30_000_000
                || !Double.isFinite(pixelScale)
                || pixelScale < 1
                || pixelScale > 16384
                || planes.size() != 4) throw new IllegalArgumentException("Invalid LOD camera");
        planes = List.copyOf(planes);
    }

    public record Plane(float x, float y, float z, float w) {
        public Plane {
            double length = x * (double) x + y * (double) y + z * (double) z;
            if (!Double.isFinite(length)
                    || length < .99
                    || length > 1.01
                    || !Float.isFinite(w)
                    || Math.abs(w) > 65536) {
                throw new IllegalArgumentException("Invalid LOD camera plane");
            }
        }
    }

    public double distanceSquared(
            double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        double dx = Math.max(Math.max(minX - x, 0), x - maxX);
        double dy = Math.max(Math.max(minY - y, 0), y - maxY);
        double dz = Math.max(Math.max(minZ - z, 0), z - maxZ);
        return dx * dx + dy * dy + dz * dz;
    }

    public boolean visible(
            double minX,
            double minY,
            double minZ,
            double maxX,
            double maxY,
            double maxZ,
            double margin) {
        for (Plane p : planes) {
            double px = (p.x >= 0 ? maxX : minX) - x;
            double py = (p.y >= 0 ? maxY : minY) - y;
            double pz = (p.z >= 0 ? maxZ : minZ) - z;
            if (p.x * px + p.y * py + p.z * pz + p.w < -margin) return false;
        }
        return true;
    }

    public int band(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        if (visible(minX, minY, minZ, maxX, maxY, maxZ, 0)) return 0;
        return visible(minX, minY, minZ, maxX, maxY, maxZ, GUARD_BLOCKS) ? 1 : 2;
    }

    /** Conservative bounds for a whole source dimension, before copying the scene depth. */
    public boolean seesLayer(int minY, int maxY, int radius) {
        double dy = Math.max(0, Math.max(minY - y, y - maxY));
        if (dy >= radius) return false;
        double r = Math.sqrt((double) radius * radius - dy * dy);
        return visible(x - r, minY, z - r, x + r, maxY, z + r, GUARD_BLOCKS);
    }

    /** Request detail before the GPU needs it. Release it later to avoid network churn. */
    public int requestedCell(double distanceSquared, int previous) {
        double distance = Math.max(0, Math.sqrt(distanceSquared) - GUARD_BLOCKS);
        double limit = distance * TARGET_CELL_PIXELS / pixelScale;
        int cell = 16;
        while (cell > 1 && cell > limit) cell >>= 1;
        if (previous != 0 && cell > previous && cell > limit * .85) cell >>= 1;
        return cell;
    }

    public boolean materiallyDifferent(@Nullable LodView other) {
        if (other == null
                || squared(x - other.x, y - other.y, z - other.z) >= 4
                || Math.abs(pixelScale - other.pixelScale) > pixelScale * .03) return true;
        for (int i = 0; i < 4; i++) {
            Plane a = planes.get(i), b = other.planes.get(i);
            if (squared(a.x - b.x, a.y - b.y, a.z - b.z) > .0004 || Math.abs(a.w - b.w) > 1)
                return true;
        }
        return false;
    }

    public boolean near(double anchorX, double anchorY, double anchorZ, double radius) {
        return squared(x - anchorX, y - anchorY, z - anchorZ) <= radius * radius;
    }

    private static double squared(double x, double y, double z) {
        return x * x + y * y + z * z;
    }
}
