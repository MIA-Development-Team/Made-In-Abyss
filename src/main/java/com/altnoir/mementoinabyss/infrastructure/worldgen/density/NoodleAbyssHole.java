package com.altnoir.mementoinabyss.infrastructure.worldgen.density;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.minecraft.util.KeyDispatchDataCodec;

public final class NoodleAbyssHole extends AbstractAbyssHole {
    public static final KeyDispatchDataCodec<NoodleAbyssHole> CODEC =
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
                                            .apply(instance, NoodleAbyssHole::new)));

    public NoodleAbyssHole(float radius, float multiplier) {
        super(radius, multiplier, 1.0 / 8);
    }

    @Override
    public double minValue() {
        return -10;
    }

    @Override
    public double maxValue() {
        return 12.5;
    }

    @Override
    public KeyDispatchDataCodec<NoodleAbyssHole> codec() {
        return CODEC;
    }
}
