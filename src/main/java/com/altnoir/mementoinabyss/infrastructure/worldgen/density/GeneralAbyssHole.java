package com.altnoir.mementoinabyss.infrastructure.worldgen.density;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.minecraft.util.KeyDispatchDataCodec;

public final class GeneralAbyssHole extends AbstractAbyssHole {
    public static final KeyDispatchDataCodec<GeneralAbyssHole> CODEC =
            KeyDispatchDataCodec.of(
                    RecordCodecBuilder.mapCodec(
                            instance ->
                                    instance.group(
                                                    Codec.FLOAT
                                                            .fieldOf("radius")
                                                            .forGetter(value -> value.radius),
                                                    Codec.FLOAT
                                                            .fieldOf("mul")
                                                            .forGetter(value -> value.multiplier))
                                            .apply(instance, GeneralAbyssHole::new)));

    public GeneralAbyssHole(float radius, float multiplier) {
        super(radius, multiplier, 1.0 / 16);
    }

    @Override
    public double minValue() {
        return -5;
    }

    @Override
    public double maxValue() {
        return 6.25;
    }

    @Override
    public KeyDispatchDataCodec<GeneralAbyssHole> codec() {
        return CODEC;
    }
}
