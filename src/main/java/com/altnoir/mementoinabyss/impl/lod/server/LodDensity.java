package com.altnoir.mementoinabyss.impl.lod.server;

import com.altnoir.mementoinabyss.infrastructure.worldgen.AbyssSeamRuntime;
import com.altnoir.mementoinabyss.infrastructure.worldgen.C2meDensityFunctionCompat;
import com.altnoir.mementoinabyss.infrastructure.worldgen.density.AbyssSeamDensity;
import com.altnoir.mementoinabyss.infrastructure.worldgen.density.AbyssTongueDensity;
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
import org.jspecify.annotations.Nullable;

/** World-bound density graphs for missing terrain. Real sections bypass all geometry shortcuts. */
final class LodDensity {
    private static final int BROAD_CELL = 8;
    private final @Nullable OverworldAbyssShape shape;
    private final @Nullable AbyssSeamDensity seam;
    private final @Nullable GreatFaultProfile fault;
    private final LoadingCache<Long, Double> detailed, broad;
    final Layer2Runtime.@Nullable State layer2;

    LodDensity(ServerLevel level, @Nullable OverworldAbyssShape shape) {
        this.shape = shape;
        var state = level.getChunkSource().randomState();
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
        if (seam != null || level.dimension().equals(MiaDimensions.GREAT_FAULT_LEVEL)) {
            (seam != null ? seam.input() : source)
                    .mapAll(
                            f -> {
                                if (f instanceof AbyssTongueDensity tongue && !tongue.isSolid())
                                    raw[0] = tongue.getInput();
                                if (f instanceof GreatFaultProfile cliff) profile[0] = cliff;
                                return f;
                            });
        }
        // Bound the coarse wall relief to 32 blocks. The original blended noise
        // advertises a much larger theoretical range. Never clip the detailed graph.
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
