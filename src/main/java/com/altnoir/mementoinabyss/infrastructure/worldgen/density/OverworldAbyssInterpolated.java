package com.altnoir.mementoinabyss.infrastructure.worldgen.density;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import lombok.Getter;
import lombok.experimental.Accessors;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import org.jspecify.annotations.Nullable;

/** Evaluate the actual interpolation lattice when querying a column outside NoiseChunk's loop. */
@Accessors(fluent = true)
public final class OverworldAbyssInterpolated implements DensityFunction {
    public static final KeyDispatchDataCodec<OverworldAbyssInterpolated> CODEC =
            KeyDispatchDataCodec.of(
                    RecordCodecBuilder.mapCodec(
                            instance ->
                                    instance.group(
                                                    DensityFunction.HOLDER_HELPER_CODEC
                                                            .fieldOf("input")
                                                            .forGetter(
                                                                    OverworldAbyssInterpolated
                                                                            ::input),
                                                    Codec.intRange(1, 64)
                                                            .fieldOf("cell_width")
                                                            .forGetter(
                                                                    OverworldAbyssInterpolated
                                                                            ::cellWidth),
                                                    Codec.intRange(1, 64)
                                                            .fieldOf("cell_height")
                                                            .forGetter(
                                                                    OverworldAbyssInterpolated
                                                                            ::cellHeight))
                                            .apply(instance, OverworldAbyssInterpolated::new)));
    @Getter private final DensityFunction input;
    @Getter private final int cellWidth, cellHeight;
    private final @Nullable Blender boundBlender;
    private final int hash;
    private final ThreadLocal<Cell> cache;

    public OverworldAbyssInterpolated(DensityFunction input, int cellWidth, int cellHeight) {
        this(input, cellWidth, cellHeight, null);
    }

    private OverworldAbyssInterpolated(
            DensityFunction input, int cellWidth, int cellHeight, @Nullable Blender blender) {
        if (cellWidth < 1 || cellWidth > 64 || cellHeight < 1 || cellHeight > 64)
            throw new IllegalArgumentException("Invalid interpolation lattice");
        this.input = input;
        this.cellWidth = cellWidth;
        this.cellHeight = cellHeight;
        this.boundBlender = blender;
        this.cache =
                ThreadLocal.withInitial(() -> new Cell(input.getClass() == BlendedNoise.class));
        this.hash =
                java.util.Objects.hash(
                        input, cellWidth, cellHeight, System.identityHashCode(blender));
    }

    boolean chunkBound() {
        return boundBlender != null;
    }

    public OverworldAbyssInterpolated withBlender(Blender blender) {
        return new OverworldAbyssInterpolated(input, cellWidth, cellHeight, blender);
    }

    public static FunctionContext context(int x, int y, int z, Blender blender) {
        return new Sample(x, y, z, blender);
    }

    @Override
    public double compute(FunctionContext context) {
        int x = context.blockX(), y = context.blockY(), z = context.blockZ();
        int dx = Math.floorMod(x, cellWidth), dy = Math.floorMod(y, cellHeight);
        int dz = Math.floorMod(z, cellWidth);
        Blender blender = boundBlender == null ? context.getBlender() : boundBlender;
        Cell cell = cache.get();
        int corners = horizontalCorners(dx, dz);
        load(cell, x - dx, y - dy, z - dz, blender, dy == 0 ? corners & 0x33 : corners);
        return cell.interpolate(
                dx / (double) cellWidth, dy / (double) cellHeight, dz / (double) cellWidth);
    }

    // Only the pre-cave rock envelope is trilinear. A non-positive set of contributing
    // corners excludes the entire segment. Mixed cells keep the original Y order and test.
    int rockHeight(int x, int z, int minY, int maxY) {
        int dx = Math.floorMod(x, cellWidth), dz = Math.floorMod(z, cellWidth);
        int corners = horizontalCorners(dx, dz);
        double tx = dx / (double) cellWidth, tz = dz / (double) cellWidth;
        // Vanilla FindTopSurface samples SinglePointContext even when the caller is a NoiseChunk.
        Blender blender = boundBlender == null ? Blender.empty() : boundBlender;
        Cell cell = cache.get();
        for (int top = maxY - 1; top >= minY; ) {
            int bottom = Math.floorDiv(top, cellHeight) * cellHeight;
            load(cell, x - dx, bottom, z - dz, blender, corners);
            if (cell.hasRock(corners)) {
                for (int y = top; y >= Math.max(bottom, minY); y--) {
                    if (cell.interpolate(tx, (y - bottom) / (double) cellHeight, tz) > 0)
                        return y + 1;
                }
            }
            top = bottom - 1;
        }
        return minY + 1;
    }

    // Corner bit index = X + 2*Y + 4*Z. Grid planes need only their near side.
    private static int horizontalCorners(int dx, int dz) {
        return (dx == 0 ? 0x55 : 0xff) & (dz == 0 ? 0x0f : 0xff);
    }

    private void load(Cell cell, int x, int y, int z, Blender blender, int corners) {
        if (cell.x != x || cell.z != z || cell.blender != blender) {
            cell.valid = 0;
            cell.x = x;
            cell.z = z;
            cell.blender = blender;
        } else if (cell.y != y) {
            // Transfer just the populated part of the shared face on a vertical walk.
            double[] v = cell.values;
            if (cell.y == y + cellHeight) {
                v[2] = v[0];
                v[3] = v[1];
                v[6] = v[4];
                v[7] = v[5];
                cell.valid = (cell.valid & 0x33) << 2;
            } else if (cell.y + cellHeight == y) {
                v[0] = v[2];
                v[1] = v[3];
                v[4] = v[6];
                v[5] = v[7];
                cell.valid = (cell.valid & 0xcc) >>> 2;
            } else cell.valid = 0;
        }
        cell.y = y;
        for (int missing = corners & ~cell.valid; missing != 0; missing &= missing - 1) {
            int i = Integer.numberOfTrailingZeros(missing);
            cell.values[i] =
                    sample(
                            cell,
                            x + (i & 1) * cellWidth,
                            y + ((i >> 1) & 1) * cellHeight,
                            z + (i >> 2) * cellWidth,
                            blender);
        }
        cell.valid |= corners;
    }

    private double sample(Cell cell, int x, int y, int z, Blender blender) {
        if (cell.nodes == null) return input.compute(new Sample(x, y, z, blender));
        return cell.nodes.sample(input, x, y, z, blender);
    }

    @Override
    public void fillArray(double[] output, ContextProvider provider) {
        provider.fillAllDirectly(output, this);
    }

    @Override
    public DensityFunction mapAll(Visitor visitor) {
        return visitor.apply(
                new OverworldAbyssInterpolated(
                        input.mapAll(visitor), cellWidth, cellHeight, boundBlender));
    }

    @Override
    public double minValue() {
        return input.minValue();
    }

    @Override
    public double maxValue() {
        return input.maxValue();
    }

    @Override
    public KeyDispatchDataCodec<OverworldAbyssInterpolated> codec() {
        return CODEC;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof OverworldAbyssInterpolated that
                && input.equals(that.input)
                && cellWidth == that.cellWidth
                && cellHeight == that.cellHeight
                && boundBlender == that.boundBlender;
    }

    @Override
    public int hashCode() {
        return hash;
    }

    private static final class Cell {
        int valid;
        int x, y, z;
        @Nullable Blender blender;
        final double[] values = new double[8];
        final @Nullable Nodes nodes;

        boolean hasRock(int corners) {
            for (int bits = corners; bits != 0; bits &= bits - 1)
                if (values[Integer.numberOfTrailingZeros(bits)] > 0) return true;
            return false;
        }

        // Keep Mth.lerp3's X, Y, Z order, without reading any unsampled corner.
        double interpolate(double x, double y, double z) {
            double near = plane(0, x, y);
            return z == 0 ? near : Mth.lerp(z, near, plane(4, x, y));
        }

        private double plane(int i, double x, double y) {
            double bottom = x == 0 ? values[i] : Mth.lerp(x, values[i], values[i + 1]);
            if (y == 0) return bottom;
            double top = x == 0 ? values[i + 2] : Mth.lerp(x, values[i + 2], values[i + 3]);
            return Mth.lerp(y, bottom, top);
        }

        Cell(boolean immutableNoise) {
            nodes = immutableNoise ? new Nodes() : null;
        }
    }

    // Only raw BlendedNoise is independent of Blender and NoiseChunk's mutable caches. Reuse
    // its exact lattice values as adjacent columns revisit cells; unknown graphs stay uncached.
    private static final class Nodes {
        private static final int SIZE = 1024;
        final int[] xs = new int[SIZE], ys = new int[SIZE], zs = new int[SIZE];
        final boolean[] valid = new boolean[SIZE];
        final double[] values = new double[SIZE];

        double sample(DensityFunction input, int x, int y, int z, Blender blender) {
            int hash = x * 73428767 ^ y * 912931 ^ z * 42317861;
            int index = (hash ^ (hash >>> 16)) & (SIZE - 1);
            if (valid[index] && xs[index] == x && ys[index] == y && zs[index] == z)
                return values[index];
            double value = input.compute(new Sample(x, y, z, blender));
            xs[index] = x;
            ys[index] = y;
            zs[index] = z;
            values[index] = value;
            valid[index] = true;
            return value;
        }
    }

    private record Sample(int blockX, int blockY, int blockZ, Blender blender)
            implements FunctionContext {
        @Override
        public Blender getBlender() {
            return blender;
        }
    }
}
