package com.altnoir.mementoinabyss.infrastructure.worldgen.dimension;

import com.mojang.serialization.Codec;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

public record VerticalBoundary(ResourceKey<Level> dimension) {
    public static final Codec<VerticalBoundary> CODEC =
            ResourceKey.codec(Registries.DIMENSION)
                    .fieldOf("dimension")
                    .xmap(VerticalBoundary::new, VerticalBoundary::dimension)
                    .codec();
}
