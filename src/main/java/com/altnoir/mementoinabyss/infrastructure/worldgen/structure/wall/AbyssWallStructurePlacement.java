package com.altnoir.mementoinabyss.infrastructure.worldgen.structure.wall;

import com.altnoir.mementoinabyss.init.MiaStructurePlacementTypes;
import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import java.util.Optional;
import lombok.Getter;
import lombok.experimental.Accessors;
import net.minecraft.core.Vec3i;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacementType;

public final class AbyssWallStructurePlacement extends StructurePlacement {
    public static final MapCodec<AbyssWallStructurePlacement> CODEC =
            RecordCodecBuilder.mapCodec(
                    instance ->
                            placementCodec(instance)
                                    .and(
                                            AbyssWallPlanConfig.CODEC
                                                    .fieldOf("plan")
                                                    .forGetter(AbyssWallStructurePlacement::plan))
                                    .apply(instance, AbyssWallStructurePlacement::new));

    @Getter
    @Accessors(fluent = true)
    private final AbyssWallPlanConfig plan;

    private AbyssWallStructurePlacement(
            Vec3i locateOffset,
            FrequencyReductionMethod frequencyReductionMethod,
            float frequency,
            int salt,
            Optional<ExclusionZone> exclusionZone,
            AbyssWallPlanConfig plan) {
        super(locateOffset, frequencyReductionMethod, frequency, salt, exclusionZone);
        this.plan = plan;
    }

    public AbyssWallStructurePlacement(AbyssWallPlanConfig plan) {
        this(
                Vec3i.ZERO,
                FrequencyReductionMethod.DEFAULT,
                1.0F,
                plan.salt(),
                Optional.empty(),
                plan);
    }

    @Override
    protected boolean isPlacementChunk(ChunkGeneratorStructureState structureState, int x, int z) {
        return AbyssWallPlanner.candidateForChunk(
                        structureState.getLevelSeed(),
                        structureState.randomState(),
                        this.plan,
                        new ChunkPos(x, z))
                != null;
    }

    @Override
    public StructurePlacementType<?> type() {
        return MiaStructurePlacementTypes.ABYSS_WALL.get();
    }
}
