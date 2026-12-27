package com.altnoir.mementoinabyss.impl.lod;

import net.minecraft.world.phys.Vec3;

/** A local eye position and the three camera-relative rows of the world-to-clip transform. */
public record LodView(double x, double y, double z, Projection projection) {
    public static final double TARGET_CELL_PIXELS = 2;
    public static final int FEEDBACK_RANGE = 128;
    public static final int COLUMNS = 64, ROWS = 36;
    public static final int TILES = COLUMNS * ROWS;

    public LodView {
        if (!(Math.abs(x) <= 30_000_000 && Math.abs(y) <= 30_000_000 && Math.abs(z) <= 30_000_000))
            throw new IllegalArgumentException("Invalid LOD eye");
    }

    public record Projection(Vec3 right, Vec3 up, Vec3 forward, float pixelScale, int detail) {
        public Projection {
            if (!(pixelScale >= 1 && pixelScale <= 131072)
                    || detail < 1
                    || detail > 100
                    || !(forward.lengthSqr() >= .9 && forward.lengthSqr() <= 1.1)
                    || !(right.lengthSqr() > 1e-5 && right.lengthSqr() < 1e8)
                    || !(up.lengthSqr() > 1e-5 && up.lengthSqr() < 1e8)
                    || !(Math.abs(right.normalize().cross(up.normalize()).dot(forward)) > .5))
                throw new IllegalArgumentException("Invalid LOD projection");
        }

        // The shader selects floor(log2(clip.w * target / focalPixels)). The transition
        // to the next coarser cell begins at 80% of this forward depth.
        public double depth() {
            return 2 * pixelScale / TARGET_CELL_PIXELS * detail / 100;
        }

        // A low-cost omnidirectional discovery pass for disocclusion and quick turns.
        // Bound its volume separately from the actual visible-surface error test.
        public int discovery() {
            double pixels = pixelScale / Math.sqrt(right.length() * up.length());
            // Spend at most 2048 L0 pages on discovery. This does not cap refinement.
            double discoveryVolume = 16 * Math.cbrt(2048 * 3 / (4 * Math.PI));
            return Math.max(32, (int) Math.min(discoveryVolume, Math.min(depth() / 4, pixels / 9)));
        }

        public boolean similar(Projection other) {
            return Math.abs(pixelScale - other.pixelScale) <= pixelScale * .05
                    && forward.distanceToSqr(other.forward) < .003
                    && right.distanceToSqr(other.right) < .006 * right.lengthSqr()
                    && up.distanceToSqr(other.up) < .006 * up.lengthSqr();
        }
    }

    public boolean within(LodView other, double distance) {
        double dx = x - other.x, dy = y - other.y, dz = z - other.z;
        return dx * dx + dy * dy + dz * dz <= distance * distance;
    }

    public boolean near(LodView other, double distance) {
        return within(other, distance) && projection.similar(other.projection);
    }

    public double pixelScale() {
        return projection.pixelScale;
    }

    /** Conservative bounds for a whole source dimension, before copying the scene depth. */
    public boolean seesLayer(int minY, int maxY, int radius) {
        double dy = Math.max(0, Math.max(minY - y, y - maxY));
        return dy < radius;
    }
}
