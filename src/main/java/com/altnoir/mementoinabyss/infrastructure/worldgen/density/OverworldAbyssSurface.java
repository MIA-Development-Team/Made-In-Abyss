package com.altnoir.mementoinabyss.infrastructure.worldgen.density;

import java.lang.ref.WeakReference;
import java.util.Objects;
import lombok.Getter;
import lombok.experimental.Accessors;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;

/** Bounded per-worker column cache shared by preliminary surface and biome depth queries. */
public final class OverworldAbyssSurface implements DensityFunction {
    public static final KeyDispatchDataCodec<OverworldAbyssSurface> CODEC =
            KeyDispatchDataCodec.of(
                    DensityFunction.HOLDER_HELPER_CODEC
                            .fieldOf("input")
                            .xmap(OverworldAbyssSurface::new, OverworldAbyssSurface::encodedInput));

    @Getter
    @Accessors(fluent = true)
    private final DensityFunction input;

    private final int minY, maxY;
    private final int hash;
    private final ThreadLocal<AbyssColumns<Double>> cache;
    private final ThreadLocal<Mapping> mapped = new ThreadLocal<>();

    public OverworldAbyssSurface(DensityFunction input) {
        this(input, 0, 0);
    }

    /** A bounded input is the original rock density, before cave and surface processing. */
    public OverworldAbyssSurface(DensityFunction input, int minY, int maxY) {
        this.input = input;
        this.minY = minY;
        this.maxY = maxY;
        this.hash = Objects.hash(input, minY, maxY);
        // A world-level lattice serves many LOD pages. A NoiseChunk needs a single chunk.
        int size =
                input instanceof OverworldAbyssInterpolated lattice && !lattice.chunkBound()
                        ? 4096
                        : 256;
        this.cache = ThreadLocal.withInitial(() -> new AbyssColumns<>(size));
    }

    // Keep the existing data format and vanilla search for any visitor that replaces the lattice.
    private DensityFunction encodedInput() {
        if (minY == maxY) return input;
        return DensityFunctions.add(
                DensityFunctions.findTopSurface(
                        input, DensityFunctions.constant(maxY - 1), minY, 1),
                DensityFunctions.constant(1));
    }

    @Override
    public double compute(FunctionContext context) {
        var columns = cache.get().forBlender(context.getBlender());
        int x = context.blockX(), z = context.blockZ();
        long key = AbyssColumns.key(x, z);
        Double cached = columns.get(key);
        if (cached != null) return cached;
        double height =
                minY != maxY && input instanceof OverworldAbyssInterpolated lattice
                        ? lattice.rockHeight(x, z, minY, maxY)
                        : encodedInput().compute(context);
        columns.put(key, height);
        return height;
    }

    @Override
    public void fillArray(double[] output, ContextProvider provider) {
        provider.fillAllDirectly(output, this);
    }

    @Override
    public DensityFunction mapAll(Visitor visitor) {
        // The same reference surface is shared by many cave branches. Wire it once per
        // visitor rather than recursively copying the complete original router at every use.
        Mapping previous = mapped.get();
        if (previous != null && previous.visitor.get() == visitor) {
            DensityFunction result = previous.result.get();
            if (result != null) return result;
        }
        DensityFunction result =
                visitor.apply(new OverworldAbyssSurface(input.mapAll(visitor), minY, maxY));
        mapped.set(new Mapping(new WeakReference<>(visitor), new WeakReference<>(result)));
        return result;
    }

    @Override
    public double minValue() {
        return minY == maxY ? input.minValue() : minY + 1;
    }

    @Override
    public double maxValue() {
        return minY == maxY ? input.maxValue() : maxY;
    }

    @Override
    public KeyDispatchDataCodec<OverworldAbyssSurface> codec() {
        return CODEC;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof OverworldAbyssSurface that
                && minY == that.minY
                && maxY == that.maxY
                && input.equals(that.input);
    }

    @Override
    public int hashCode() {
        return hash;
    }

    private record Mapping(WeakReference<Visitor> visitor, WeakReference<DensityFunction> result) {}
}
