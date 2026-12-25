package com.altnoir.mementoinabyss.infrastructure.worldgen.density;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import lombok.Getter;
import lombok.experimental.Accessors;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.util.Mth;

public final class HopperAbyssHole extends AbstractAbyssHole {
    public static final KeyDispatchDataCodec<HopperAbyssHole> CODEC =
            KeyDispatchDataCodec.of(
                    RecordCodecBuilder.mapCodec(
                            instance ->
                                    instance.group(
                                                    Codec.FLOAT
                                                            .fieldOf("radius")
                                                            .forGetter(value -> value.radius),
                                                    Codec.FLOAT
                                                            .fieldOf("mul")
                                                            .forGetter(value -> value.multiplier),
                                                    Codec.FLOAT
                                                            .fieldOf("slope")
                                                            .forGetter(HopperAbyssHole::slope))
                                            .apply(instance, HopperAbyssHole::new)));

    @Getter
    @Accessors(fluent = true)
    private final float slope;

    public HopperAbyssHole(float radius, float multiplier, float slope) {
        super(radius, multiplier, 1.0 / 64);
        this.slope = slope;
    }

    public static float abyssRadius() {
        return MementoInAbyss.CONFIGS.worldGenSection.abyssRadius.get() * 2.0F;
    }

    @Override
    protected double boundary(float base, int y) {
        return base * 0.5F * Mth.clamp(1.0F + y / 8.0F / slope, 1.0F, 2.0F);
    }

    @Override
    public double minValue() {
        return -1.25;
    }

    @Override
    public double maxValue() {
        return 1.5625;
    }

    @Override
    public KeyDispatchDataCodec<HopperAbyssHole> codec() {
        return CODEC;
    }
}
