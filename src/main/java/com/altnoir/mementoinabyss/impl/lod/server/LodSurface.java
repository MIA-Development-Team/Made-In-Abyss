package com.altnoir.mementoinabyss.impl.lod.server;

import com.altnoir.mementoinabyss.infrastructure.worldgen.dimension.MiaDimensions;
import com.altnoir.mementoinabyss.infrastructure.worldgen.noise.MiaSurfaceRules;
import com.altnoir.mementoinabyss.mixin.accessor.SurfaceRulesAccessor.ContextInvoker;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.SurfaceRules;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import org.jspecify.annotations.Nullable;

/** Each worker owns the mutable column context, including the rule engine's lazy conditions. */
final class LodSurface extends SurfaceRules {
    private final ContextInvoker column;
    private final SurfaceRule rule;
    private Holder<Biome> biome;

    static @Nullable ThreadLocal<LodSurface> create(ServerLevel level) {
        // Only use our own rules here. They use depth, water, biome and seeded noise,
        // never the ChunkAccess heightmap or a NoiseChunk preliminary surface.
        RuleSource rules;
        if (level.dimension().equals(MiaDimensions.THE_ABYSS_LEVEL))
            rules = MiaSurfaceRules.theAbyss();
        else if (level.dimension().equals(MiaDimensions.GREAT_FAULT_LEVEL))
            rules = MiaSurfaceRules.greatFault();
        else return null;
        var source = level.getChunkSource();
        var state = source.randomState();
        var registry = level.registryAccess().lookupOrThrow(Registries.BIOME);
        var generation = new WorldGenerationContext(source.getGenerator(), level);
        return ThreadLocal.withInitial(() -> new LodSurface(rules, state, registry, generation));
    }

    private LodSurface(
            RuleSource rules,
            RandomState state,
            Registry<Biome> biomes,
            WorldGenerationContext generation) {
        Context context =
                ContextInvoker.mia$create(
                        state.surfaceSystem(), state, null, null, pos -> biome, biomes, generation);
        column = (ContextInvoker) (Object) context;
        rule = rules.apply(context);
    }

    void begin(int x, int z) {
        column.mia$updateXZ(x, z);
    }

    int material(
            Holder<Biome> biome, int x, int y, int z, int above, int below, int water, int rock) {
        this.biome = biome;
        column.mia$updateY(above, below, water, x, y, z);
        var state = rule.tryApply(x, y, z);
        return state == null ? rock : Block.getId(state);
    }
}
