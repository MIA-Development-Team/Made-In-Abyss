package com.altnoir.mementoinabyss.impl.lod;

import java.util.List;

/** Immutable camera-relative side planes plus screen scale. Independent of Minecraft/world access. */
public record LodView(
        double x, double y, double z, double pixelScale, int budget, List<Plane> planes) {
    public static final double TARGET_CELL_PIXELS = 2;
    public static final double GUARD_BLOCKS = 96;

    // Quantized streaming envelope. Rendering uses the live, unquantized projection.
    public int base() {
        return Math.clamp(
                (int) Math.round(Math.min(budget, 2 * pixelScale / TARGET_CELL_PIXELS) / 32) * 32,
                LodClipmap.MIN_BASE,
                budget);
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
                || budget < LodClipmap.MIN_BASE
                || budget > LodClipmap.BASE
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

    /** Conservative bounds for a whole source dimension, before copying the scene depth. */
    public boolean seesLayer(int minY, int maxY, int radius) {
        double dy = Math.max(0, Math.max(minY - y, y - maxY));
        if (dy >= radius) return false;
        double r = Math.sqrt((double) radius * radius - dy * dy);
        for (Plane p : planes) {
            double py = (p.y >= 0 ? maxY : minY) - y;
            double side = r * (Math.abs(p.x) + Math.abs(p.z)) + p.y * py + p.w;
            if (side < -GUARD_BLOCKS) return false;
        }
        return true;
    }
}
