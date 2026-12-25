package com.altnoir.mementoinabyss.infrastructure.worldgen.density;

import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.levelgen.DensityFunction;

public abstract class AbstractAbyssHole implements DensityFunction.SimpleFunction {
    private final double scale;
    protected final float radius;
    protected final float multiplier;

    protected AbstractAbyssHole(float radius, float multiplier, double scale) {
        this.radius = radius;
        this.multiplier = multiplier;
        this.scale = scale;
    }

    protected double boundary(float base, int y) {
        return base;
    }

    @Override
    public double compute(FunctionContext context) {
        double x = context.blockX(), z = context.blockZ();
        float base = HopperAbyssHole.abyssRadius() * multiplier + radius;
        return Math.clamp(Math.sqrt(x * x + z * z) - boundary(base, context.blockY()), -80, 100)
                * scale;
    }

    @Override
    public void fillArray(double[] output, ContextProvider provider) {
        float base = HopperAbyssHole.abyssRadius() * multiplier + radius;
        try (var buffer = DensityBuffer.take(output.length)) {
            double[] edges = buffer.values;
            // A provider may reuse one mutable context. Gather once, then use unit-stride
            // arithmetic.
            for (int i = 0; i < output.length; i++) {
                var c = provider.forIndex(i);
                double x = c.blockX(), z = c.blockZ();
                output[i] = x * x + z * z;
                edges[i] = boundary(base, c.blockY());
            }
            radial(output, edges, scale);
        }
    }

    private static void radial(double[] squared, double[] edges, double scale) {
        for (int i = 0; i < squared.length; i++) {
            double delta = Math.sqrt(squared[i]) - edges[i];
            squared[i] = Math.min(100, Math.max(-80, delta)) * scale;
        }
    }

    @Override
    public double minValue() {
        return -0.5625D;
    }

    @Override
    public double maxValue() {
        return 0.84375D;
    }

    @Override
    public abstract KeyDispatchDataCodec<? extends DensityFunction> codec();
}
