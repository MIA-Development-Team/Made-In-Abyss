package com.altnoir.mementoinabyss.impl.lod.server;

import com.altnoir.mementoinabyss.infrastructure.worldgen.AbyssSeamRuntime;
import com.altnoir.mementoinabyss.infrastructure.worldgen.C2meDensityFunctionCompat;
import com.altnoir.mementoinabyss.infrastructure.worldgen.density.AbyssSeamDensity;
import com.altnoir.mementoinabyss.infrastructure.worldgen.density.AbyssTongueDensity;
import com.altnoir.mementoinabyss.infrastructure.worldgen.density.AbyssTongueShape;
import com.altnoir.mementoinabyss.infrastructure.worldgen.density.GreatFaultProfile;
import com.altnoir.mementoinabyss.infrastructure.worldgen.density.OverworldAbyssHole;
import com.altnoir.mementoinabyss.infrastructure.worldgen.density.OverworldAbyssShape;
import com.altnoir.mementoinabyss.infrastructure.worldgen.density.SharedAbyssWall;
import com.altnoir.mementoinabyss.infrastructure.worldgen.dimension.MiaDimensions;
import com.altnoir.mementoinabyss.infrastructure.worldgen.layer2.Layer2Runtime;
import com.altnoir.mementoinabyss.infrastructure.worldgen.noise.MiaNoiseRouterData;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import org.jspecify.annotations.Nullable;

/** World-bound density graphs for missing terrain. Real sections bypass all geometry shortcuts. */
final class LodDensity {
    private static final int BROAD_CELL = 8;
    private final @Nullable OverworldAbyssShape shape;
    private final @Nullable AbyssSeamDensity seam;
    private final @Nullable GreatFaultProfile fault;
    private final @Nullable AbyssTongueDensity tongues;
    private final int stepXZ, stepY;
    private final LoadingCache<Long, Double> detailed, broad;
    final Layer2Runtime.@Nullable State layer2;

    LodDensity(ServerLevel level, @Nullable OverworldAbyssShape shape) {
        this.shape = shape;
        var state = level.getChunkSource().randomState();
        var settings =
                level.getChunkSource().getGenerator() instanceof NoiseBasedChunkGenerator noise
                        ? noise.generatorSettings().value().noiseSettings()
                        : null;
        stepXZ =
                settings == null || 16 % settings.getCellWidth() != 0 ? 4 : settings.getCellWidth();
        stepY =
                settings == null || 16 % settings.getCellHeight() != 0
                        ? 4
                        : settings.getCellHeight();
        layer2 = Layer2Runtime.state(state);
        var graph = state.router().finalDensity();
        var source = C2meDensityFunctionCompat.originalRouter(state.router()).finalDensity();
        // The runtime visitor also sees seams nested under holders or C2ME wrappers.
        var installed =
                level.dimension().equals(MiaDimensions.THE_ABYSS_LEVEL)
                        ? AbyssSeamRuntime.seamOf(state)
                        : null;
        seam =
                installed != null && !installed.overworld() && installed.wall().bound()
                        ? installed
                        : null;
        // Extract immutable, already seed-bound nodes once. Do not modify the world's router.
        var raw = new DensityFunction[1];
        var profile = new GreatFaultProfile[1];
        var body = new AbyssTongueDensity[1];
        if (seam != null || level.dimension().equals(MiaDimensions.GREAT_FAULT_LEVEL)) {
            (seam != null ? seam.input() : source)
                    .mapAll(
                            f -> {
                                if (f instanceof AbyssTongueDensity tongue) {
                                    if (tongue.isSolid()) body[0] = tongue;
                                    else raw[0] = tongue.getInput();
                                }
                                if (f instanceof GreatFaultProfile cliff) profile[0] = cliff;
                                return f;
                            });
        }
        // Bound the coarse wall relief to 32 blocks. The original blended noise
        // advertises a much larger theoretical range. Never clip the detailed graph.
        tongues = body[0];
        var cliff = profile[0];
        fault =
                cliff == null
                        ? null
                        : new GreatFaultProfile(
                                cliff.noise().clamp(-2, 2), cliff.minY(), cliff.maxY());
        // LOD interpolates the lattice itself. Avoid interpolating eight neighbours twice.
        var local = graph instanceof OverworldAbyssHole h && h.composed() ? h.surface() : graph;
        detailed = cache(local, graph);
        if (seam != null && raw[0] != null) {
            // Preserve pillars, the second layer and the shared wall. Noodles and thin
            // tongue tips are below the footprint of a coarse voxel.
            var rock = DensityFunctions.mul(DensityFunctions.constant(.64), raw[0]).squeeze();
            var envelope = AbyssSeamDensity.abyss(seam.wall(), rock, seam.boundaryY());
            broad = cache(envelope, envelope);
        } else if (fault != null) {
            broad = cache(fault, fault);
        } else broad = detailed;
    }

    private LoadingCache<Long, Double> cache(DensityFunction local, DensityFunction outer) {
        return CacheBuilder.newBuilder()
                .maximumSize(65536)
                .build(
                        new CacheLoader<>() {
                            @Override
                            public Double load(Long key) {
                                int x = BlockPos.getX(key), z = BlockPos.getZ(key);
                                var field = shape != null && shape.affects(x, z) ? local : outer;
                                return field.compute(
                                        new DensityFunction.SinglePointContext(
                                                x, BlockPos.getY(key), z));
                            }
                        });
    }

    // Near levels use the generator's own density lattice (8 x 4 x 8 in the Abyss).
    // A trilinear cell cannot cross zero if all eight corners have the same sign.
    // In a mixed cell each vertical line has at most one crossing.
    void nativeMask(int x0, int y0, int z0, int ceiling, int cell, double[] grid, int[] columns) {
        int width = stepXZ / cell, dy = stepY / cell;
        int side = 16 / width + 1, plane = side * side;
        for (int z = 0; z <= 16; z += width)
            for (int x = 0; x <= 16; x += width)
                for (int y = 0; y <= 16; y += dy)
                    grid[(x + z * side) / width + y / dy * plane] =
                            sample(
                                    x0 + x * cell,
                                    Math.min(y0 + y * cell, ceiling - 1),
                                    z0 + z * cell,
                                    cell);
        for (int y = 0; y < 16; y += dy) {
            int full = ((1 << dy) - 1) << y;
            for (int z = 0; z < 16; z += width)
                for (int x = 0; x < 16; x += width) {
                    int i = (x + z * side) / width + y / dy * plane;
                    int count = 0;
                    for (int n = 0; n < 8; n++)
                        if (grid[i + (n & 1) + ((n >> 1) & 1) * side + (n >> 2) * plane] > 0)
                            count++;
                    if (count == 0) continue;
                    for (int dz = 0; dz < width; dz++)
                        for (int dx = 0; dx < width; dx++) {
                            int index = (z + dz) * 16 + x + dx;
                            if (count == 8) {
                                columns[index] |= full;
                                continue;
                            }
                            double u = (dx + (cell - 1) * .5) / width,
                                    v = (dz + (cell - 1) * .5) / width;
                            double lo = lerp(grid, i, side, u, v);
                            double hi = lerp(grid, i + plane, side, u, v);
                            if (lo > 0 && hi > 0) columns[index] |= full;
                            else if (lo > 0 || hi > 0)
                                for (int k = 0; k < dy; k++)
                                    if (lo + (hi - lo) * (k + (cell - 1) * .5) / dy > 0)
                                        columns[index] |= 1 << (y + k);
                        }
                }
        }
        if (seam != null && y0 < MiaNoiseRouterData.ABYSS_FLOOR) {
            int floor = Math.clamp(Math.floorDiv(MiaNoiseRouterData.ABYSS_FLOOR - y0, cell), 0, 16);
            for (int i = 0; i < 256; i++) columns[i] &= -1 << floor;
        }
        // Thin protrusions are an analytic branch outside vanilla's interpolation.
        if (tongues != null
                && y0 < AbyssTongueShape.MAX_Y
                && y0 + 16 * cell > AbyssTongueShape.MIN_Y) {
            for (int i = 0; i < 256; i++)
                for (int missing = ~columns[i] & 65535; missing != 0; missing &= missing - 1) {
                    int y = Integer.numberOfTrailingZeros(missing);
                    if (tongues.compute(
                                    new DensityFunction.SinglePointContext(
                                            x0 + (i & 15) * cell + cell / 2,
                                            y0 + y * cell + cell / 2,
                                            z0 + (i >> 4) * cell + cell / 2))
                            > 0) columns[i] |= 1 << y;
                }
        }
    }

    private static double lerp(double[] grid, int i, int stride, double x, double z) {
        double a = grid[i] + x * (grid[i + 1] - grid[i]);
        i += stride;
        double b = grid[i] + x * (grid[i + 1] - grid[i]);
        return a + z * (b - a);
    }

    // Use the farthest included block of the horizontal footprint, including negative coordinates.
    boolean empty(int x, int y, int z, int width, int height, int cell) {
        if (seam != null && y + height <= MiaNoiseRouterData.ABYSS_FLOOR) return true;
        if (shape == null
                && (fault == null || cell < BROAD_CELL)
                && (seam == null || y < seam.boundaryY() - 16)) return false;
        int fx = Math.max(Math.abs(x), Math.abs(x + width - 1));
        int fz = Math.max(Math.abs(z), Math.abs(z + width - 1));
        double distance = Math.hypot(fx, fz);
        if (shape != null) return distance <= shape.radius();
        if (seam != null)
            return y >= seam.boundaryY() - 16 && distance <= seam.wall().layoutRadius();
        return fault != null && fault.emptyInside(distance);
    }

    double sample(int x, int y, int z, int cell) {
        if (shape != null && shape.distance(x, z) <= shape.radius()) return -1;
        if (seam != null) {
            if (y < MiaNoiseRouterData.ABYSS_FLOOR) return -1;
            if (y >= seam.boundaryY() - 16) {
                double d = Math.hypot(x, z) - seam.wall().layoutRadius();
                // After squeeze(), wall densities saturate 25 blocks beyond either extreme.
                if (d <= -25) return -11.0 / 24;
                if (d >= 2 * SharedAbyssWall.RELIEF + 25) return 11.0 / 24;
            }
        }
        long key = BlockPos.asLong(x, y, z);
        return (cell >= BROAD_CELL ? broad : detailed).getUnchecked(key);
    }
}
