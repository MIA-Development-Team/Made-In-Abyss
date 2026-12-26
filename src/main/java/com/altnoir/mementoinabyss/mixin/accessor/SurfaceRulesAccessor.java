package com.altnoir.mementoinabyss.mixin.accessor;

import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.SurfaceRules;
import net.minecraft.world.level.levelgen.SurfaceSystem;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** The protected Context type is visible to subclasses of SurfaceRules. */
public abstract class SurfaceRulesAccessor extends SurfaceRules {
    @Mixin(Context.class)
    public interface ContextInvoker {
        @Invoker("<init>")
        static Context mia$create(
                SurfaceSystem system,
                RandomState random,
                @Nullable ChunkAccess chunk,
                @Nullable NoiseChunk noise,
                Function<BlockPos, Holder<Biome>> biome,
                Registry<Biome> biomes,
                WorldGenerationContext generation) {
            throw new AssertionError();
        }

        @Invoker("updateXZ")
        void mia$updateXZ(int x, int z);

        @Invoker("updateY")
        void mia$updateY(int above, int below, int water, int x, int y, int z);
    }
}
