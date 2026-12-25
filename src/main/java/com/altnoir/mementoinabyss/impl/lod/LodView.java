package com.altnoir.mementoinabyss.impl.lod;

import java.util.List;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/** Immutable camera-relative side planes plus screen scale. Independent of Minecraft/world access. */
public record LodView(double x, double y, double z, double pixelScale, List<Plane> planes) {
    public static final double TARGET_CELL_PIXELS = 2;
    public static final double GUARD_BLOCKS = 96;

    // Quantize projection changes to avoid re-planning on every FOV animation frame.
    public int base() {
        return Math.clamp(
                (int) Math.round(2 * pixelScale / TARGET_CELL_PIXELS / 32) * 32,
                LodClipmap.MIN_BASE,
                LodClipmap.BASE);
    }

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

    /** The two inward normals of the horizontal frustum bisect the camera axis. */
    public Vec3 centerRay() {
        var left = planes.get(0);
        var right = planes.get(1);
        return new Vec3(left.x + right.x, left.y + right.y, left.z + right.z).normalize();
    }

    public double distanceSquared(
            double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        double dx = Math.max(Math.max(minX - x, 0), x - maxX);
        double dy = Math.max(Math.max(minY - y, 0), y - maxY);
        double dz = Math.max(Math.max(minZ - z, 0), z - maxZ);
        return dx * dx + dy * dy + dz * dz;
    }

    /** 0 inside the frustum, 1 in the prefetch margin, 2 outside both. */
    public int band(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        int band = 0;
        for (Plane p : planes) {
            double px = (p.x >= 0 ? maxX : minX) - x;
            double py = (p.y >= 0 ? maxY : minY) - y;
            double pz = (p.z >= 0 ? maxZ : minZ) - z;
            double side = p.x * px + p.y * py + p.z * pz + p.w;
            if (side < -GUARD_BLOCKS) return 2;
            if (side < 0) band = 1;
        }
        return band;
    }

    /** Conservative bounds for a whole source dimension, before copying the scene depth. */
    public boolean seesLayer(int minY, int maxY, int radius) {
        double dy = Math.max(0, Math.max(minY - y, y - maxY));
        if (dy >= radius) return false;
        double r = Math.sqrt((double) radius * radius - dy * dy);
        return band(x - r, minY, z - r, x + r, maxY, z + r) != 2;
    }

    public boolean materiallyDifferent(@Nullable LodView other) {
        if (other == null
                || base() != other.base()
                || squared(x - other.x, y - other.y, z - other.z) >= 64
                || Math.abs(pixelScale - other.pixelScale) > pixelScale * .03) return true;
        for (int i = 0; i < 4; i++) {
            Plane a = planes.get(i), b = other.planes.get(i);
            if (squared(a.x - b.x, a.y - b.y, a.z - b.z) > .0025 || Math.abs(a.w - b.w) > 1)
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
