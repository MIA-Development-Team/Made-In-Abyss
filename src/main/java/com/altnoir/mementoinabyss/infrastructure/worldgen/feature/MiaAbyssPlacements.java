package com.altnoir.mementoinabyss.infrastructure.worldgen.feature;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.infrastructure.worldgen.placement.FastCountOnEveryLayerPlacement;
import com.altnoir.mementoinabyss.infrastructure.worldgen.placement.FossilTreeOnEveryLayerPlacement;
import com.altnoir.mementoinabyss.infrastructure.worldgen.placement.InvertedCountOnEveryLayerPlacement;
import com.altnoir.mementoinabyss.infrastructure.worldgen.placement.Layer2FlowerSurfacePlacement;
import com.altnoir.mementoinabyss.infrastructure.worldgen.placement.Layer2SurfacePlacement;
import com.altnoir.mementoinabyss.infrastructure.worldgen.placement.TreeOnEveryLayerPlacement;
import com.altnoir.mementoinabyss.infrastructure.worldgen.placement.UnsupportableFilterPlacement;
import com.altnoir.mementoinabyss.infrastructure.worldgen.placement.WaterOnEveryLayerPlacement;
import com.altnoir.mementoinabyss.infrastructure.worldgen.tree.MiaTreeFeatures;
import com.altnoir.mementoinabyss.init.MiaBlocks;
import com.mojang.serialization.JsonOps;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.worldgen.BootstrapContext;
import net.minecraft.data.worldgen.placement.PlacementUtils;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.valueproviders.ClampedInt;
import net.minecraft.util.valueproviders.ConstantInt;
import net.minecraft.util.valueproviders.UniformInt;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.VerticalAnchor;
import net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.placement.BiomeFilter;
import net.minecraft.world.level.levelgen.placement.BlockPredicateFilter;
import net.minecraft.world.level.levelgen.placement.CountPlacement;
import net.minecraft.world.level.levelgen.placement.EnvironmentScanPlacement;
import net.minecraft.world.level.levelgen.placement.HeightRangePlacement;
import net.minecraft.world.level.levelgen.placement.HeightmapPlacement;
import net.minecraft.world.level.levelgen.placement.InSquarePlacement;
import net.minecraft.world.level.levelgen.placement.NoiseThresholdCountPlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import net.minecraft.world.level.levelgen.placement.RandomOffsetPlacement;
import net.minecraft.world.level.levelgen.placement.RarityFilter;
import net.minecraft.world.level.levelgen.placement.SurfaceWaterDepthFilter;
import org.jspecify.annotations.Nullable;

public final class MiaAbyssPlacements {
    public static final ResourceKey<PlacedFeature> MARGINAL_WEED_BONEMEAL =
            key("marginal_weed_bonemeal");
    public static final ResourceKey<PlacedFeature> PATCH_GRASS_PLAIN = key("patch_grass_plain");
    public static final ResourceKey<PlacedFeature> PATCH_GRASS_FERN = key("patch_grass_fern");
    public static final ResourceKey<PlacedFeature> PATCH_LARGE_FERN = key("patch_large_fern");
    public static final ResourceKey<PlacedFeature> PATCH_DENSE_LARGE_FERN =
            key("patch_dense_large_fern");
    public static final ResourceKey<PlacedFeature> PATCH_SUNFLOWER = key("patch_sunflower");
    public static final ResourceKey<PlacedFeature> CAVE_VINES = key("cave_vines");
    public static final ResourceKey<PlacedFeature> SPORE_BLOSSOM = key("spore_blossom");
    public static final ResourceKey<PlacedFeature> FLOWER_MEADOW_LAYER1 =
            key("flower_meadow_layer1");
    public static final ResourceKey<PlacedFeature> FLOWER_MEADOW_LAYER2 =
            key("flower_meadow_layer2");
    public static final ResourceKey<PlacedFeature> TEMPTATION_PLAINS_FLOWERS =
            key("temptation_plains_flowers");
    public static final ResourceKey<PlacedFeature> FOREST_FLOWERS = key("forest_flowers");
    public static final ResourceKey<PlacedFeature> LONG_VINES = key("vines");
    public static final ResourceKey<PlacedFeature> GLOW_LICHEN = key("glow_lichen");
    public static final ResourceKey<PlacedFeature> PATCH_WATERLILY = key("patch_waterlily");
    public static final ResourceKey<PlacedFeature> PATCH_GLOOM_BERRY =
            key("patch_gloom_berry_plant");
    public static final ResourceKey<PlacedFeature> CAVES_CEILING_VEGETATION =
            key("caves_ceiling_vegetation");
    public static final ResourceKey<PlacedFeature> POOL_WITH_REED = key("pool_with_reed");
    public static final ResourceKey<PlacedFeature> SPRING_WATER = key("spring_water");
    public static final ResourceKey<PlacedFeature> LAKE_WATER = key("lake_water");
    public static final ResourceKey<PlacedFeature> SLAB_RUINS = key("slab_ruins");
    public static final ResourceKey<PlacedFeature> RAW_IRON = key("raw_iron");
    public static final ResourceKey<PlacedFeature> SUN_STONE = key("sun_stone");
    public static final ResourceKey<PlacedFeature> PRASIOLITE_GEODE = key("prasiolite_geode");
    public static final ResourceKey<PlacedFeature> PRASIOLITE_CLUSTER = key("prasiolite_cluster");
    public static final ResourceKey<PlacedFeature> BIG_PRASIOLITE_CLUSTER =
            key("big_prasiolite_cluster");
    public static final ResourceKey<PlacedFeature> ORE_DIRT = key("ore_dirt");
    public static final ResourceKey<PlacedFeature> ORE_GRAVEL = key("ore_gravel");
    public static final ResourceKey<PlacedFeature> ORE_IRON = key("ore_iron");
    public static final ResourceKey<PlacedFeature> ORE_COPPER = key("ore_copper");
    public static final ResourceKey<PlacedFeature> ORE_GOLD = key("ore_gold");
    public static final ResourceKey<PlacedFeature> ORE_LAPIS = key("ore_lapis");
    public static final ResourceKey<PlacedFeature> ORE_REDSTONE = key("ore_redstone");
    public static final ResourceKey<PlacedFeature> ORE_DIAMOND = key("ore_diamond");
    public static final ResourceKey<PlacedFeature> ORE_EMERALD = key("ore_emerald");
    public static final ResourceKey<PlacedFeature> ORE_QUARTZ = key("ore_quartz");
    public static final ResourceKey<PlacedFeature> ORE_CHLOROPHYTE = key("ore_chlorophyte");
    public static final ResourceKey<PlacedFeature> FALLEN_SKYFOG_LOG = key("fallen_skyfog_log");
    public static final ResourceKey<PlacedFeature> ABYSS_FALLEN_SKYFOG_LOG =
            key("abyss_fallen_skyfog_log");
    public static final ResourceKey<PlacedFeature> FALLEN_DUSKVEIL_LOG = key("fallen_duskveil_log");
    public static final ResourceKey<PlacedFeature> FALLEN_FOSSILIZED_LOG =
            key("fallen_fossilized_log");
    public static final ResourceKey<PlacedFeature> FALLEN_VERDANT_STEM = key("fallen_verdant_stem");
    public static final ResourceKey<PlacedFeature> TREES_SKYFOG = key("trees_skyfog");
    public static final ResourceKey<PlacedFeature> ABYSS_TREES_SKYFOG = key("abyss_trees_skyfog");
    public static final ResourceKey<PlacedFeature> GIANT_FOREST_TREES_SKYFOG =
            key("giant_forest_trees_skyfog");
    public static final ResourceKey<PlacedFeature> OVERWORLD_TREES_SKYFOG =
            key("overworld/trees_skyfog");
    public static final ResourceKey<PlacedFeature> DENSE_TREES_SKYFOG = key("dense_trees_skyfog");
    public static final ResourceKey<PlacedFeature> TREES_DUSKVEIL = key("trees_duskveil");
    public static final ResourceKey<PlacedFeature> TREES_VERDANT_FUNGUS =
            key("trees_verdant_fungus");

    public static final ResourceKey<PlacedFeature> TREES_PRIMO_FUNGUS = key("trees_primo_fungus");
    public static final ResourceKey<PlacedFeature> MYCELIUM_PATCH = key("mycelium_patch");
    public static final ResourceKey<PlacedFeature> TREES_FOSSILIZED = key("trees_fossilized");
    public static final ResourceKey<PlacedFeature> GIANT_FOREST_TREES_FOSSILIZED =
            key("giant_forest_trees_fossilized");
    public static final ResourceKey<PlacedFeature> GIANT_FOSSILIZED_STUMPS =
            key("giant_fossilized_stumps");
    public static final ResourceKey<PlacedFeature> SPARSE_GIANT_FOSSILIZED_STUMPS =
            key("sparse_giant_fossilized_stumps");
    public static final ResourceKey<PlacedFeature> TREES_FOSSILIZED_UNDER =
            key("trees_fossilized_under");
    public static final ResourceKey<PlacedFeature> TREES_FOSSILIZED_UNDER_CEILING =
            key("trees_fossilized_under_ceiling");
    public static final ResourceKey<PlacedFeature> LAYER2_TREES_FOSSILIZED =
            key("layer2_trees_fossilized");
    public static final ResourceKey<PlacedFeature> LAYER2_TREES_FOSSILIZED_CEILING =
            key("layer2_trees_fossilized_ceiling");
    public static final ResourceKey<PlacedFeature> LAYER2_TREES_FOSSILIZED_WATER =
            key("layer2_trees_fossilized_water");
    public static final ResourceKey<PlacedFeature> LAYER2_TREES_FOSSILIZED_WATER_CEILING =
            key("layer2_trees_fossilized_water_ceiling");
    public static final ResourceKey<PlacedFeature> LAYER2_UNDERWATER_VEGETATION =
            key("layer2_underwater_vegetation");

    public static final ResourceKey<PlacedFeature> TREES_INVERTED = key("trees_inverted");

    public static void bootstrap(BootstrapContext<PlacedFeature> context) {
        HolderGetter<ConfiguredFeature<?, ?>> configured =
                context.lookup(Registries.CONFIGURED_FEATURE);

        context.register(
                TEMPTATION_PLAINS_FLOWERS,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.TEMPTATION_PLAINS_FLOWERS),
                        List.of(
                                Layer2FlowerSurfacePlacement.of(),
                                BlockPredicateFilter.forPredicate(
                                        BlockPredicate.ONLY_IN_AIR_PREDICATE),
                                BiomeFilter.biome())));

        context.register(
                MARGINAL_WEED_BONEMEAL,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.SINGLE_PIECE_OF_MARGINAL_WEED),
                        List.of(PlacementUtils.isEmpty())));

        context.register(
                PATCH_GRASS_PLAIN,
                new PlacedFeature(
                        configured.getOrThrow(vanillaConfigured("grass")),
                        patchOnEveryLayer(
                                NoiseThresholdCountPlacement.of(-0.8, 5, 10), 1, 32, 7, 3)));
        context.register(
                PATCH_GRASS_FERN,
                new PlacedFeature(
                        configured.getOrThrow(vanillaConfigured("taiga_grass")),
                        patchOnEveryLayer(
                                NoiseThresholdCountPlacement.of(-0.8, 5, 10), 1, 32, 7, 3)));
        context.register(
                PATCH_LARGE_FERN,
                new PlacedFeature(
                        configured.getOrThrow(vanillaConfigured("large_fern")),
                        patchOnEveryLayer(RarityFilter.onAverageOnceEvery(5), 1, 32, 7, 3)));
        context.register(
                PATCH_DENSE_LARGE_FERN,
                new PlacedFeature(
                        configured.getOrThrow(vanillaConfigured("large_fern")),
                        patchOnEveryLayer(null, 2, 32, 7, 3)));

        context.register(
                PATCH_SUNFLOWER,
                new PlacedFeature(
                        configured.getOrThrow(vanillaConfigured("sunflower")),
                        List.of(
                                RarityFilter.onAverageOnceEvery(2),
                                InSquarePlacement.spread(),
                                PlacementUtils.HEIGHTMAP,
                                BiomeFilter.biome(),
                                CountPlacement.of(96),
                                RandomOffsetPlacement.ofTriangle(7, 3),
                                BlockPredicateFilter.forPredicate(
                                        BlockPredicate.ONLY_IN_AIR_PREDICATE))));

        ceilingPlant(
                context, CAVE_VINES, configured.getOrThrow(vanillaConfigured("cave_vine")), 47, 12);
        ceilingPlant(
                context,
                SPORE_BLOSSOM,
                configured.getOrThrow(vanillaConfigured("spore_blossom")),
                25,
                12);

        context.register(
                FLOWER_MEADOW_LAYER1,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.FLOWER_MEADOW_LAYER1),
                        patchOnEveryLayer(null, 1, 96, 6, 2)));
        context.register(
                FLOWER_MEADOW_LAYER2,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.FLOWER_MEADOW_LAYER2),
                        patchOnEveryLayer(null, 1, 96, 6, 2)));
        context.register(
                FOREST_FLOWERS,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.FOREST_FLOWERS),
                        List.of(
                                RarityFilter.onAverageOnceEvery(2),
                                FastCountOnEveryLayerPlacement.of(1),
                                CountPlacement.of(ClampedInt.of(UniformInt.of(-3, 1), 0, 1)),
                                CountPlacement.of(96),
                                RandomOffsetPlacement.ofTriangle(6, 2),
                                BlockPredicateFilter.forPredicate(
                                        BlockPredicate.ONLY_IN_AIR_PREDICATE),
                                BiomeFilter.biome())));

        context.register(
                LONG_VINES,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.LONG_VINES),
                        List.of(
                                CountPlacement.of(127),
                                CountPlacement.of(5),
                                InSquarePlacement.spread(),
                                HeightRangePlacement.uniform(
                                        VerticalAnchor.aboveBottom(128),
                                        VerticalAnchor.belowTop(8)),
                                BiomeFilter.biome())));
        context.register(
                GLOW_LICHEN,
                new PlacedFeature(
                        configured.getOrThrow(vanillaConfigured("glow_lichen")),
                        List.of(
                                CountPlacement.of(UniformInt.of(157, 250)),
                                HeightRangePlacement.uniform(
                                        VerticalAnchor.aboveBottom(128),
                                        VerticalAnchor.belowTop(64)),
                                InSquarePlacement.spread(),
                                BiomeFilter.biome())));

        context.register(
                PATCH_WATERLILY,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.PATCH_WATERLILY),
                        List.of(
                                WaterOnEveryLayerPlacement.of(2),
                                CountPlacement.of(96),
                                RandomOffsetPlacement.ofTriangle(7, 3),
                                BlockPredicateFilter.forPredicate(
                                        BlockPredicate.ONLY_IN_AIR_PREDICATE),
                                BiomeFilter.biome())));

        context.register(
                PATCH_GLOOM_BERRY,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.PATCH_GLOOM_BERRY),
                        List.of(
                                NoiseThresholdCountPlacement.of(-0.8, 1, 5),
                                RarityFilter.onAverageOnceEvery(2),
                                FastCountOnEveryLayerPlacement.of(1),
                                CountPlacement.of(5),
                                RandomOffsetPlacement.ofTriangle(7, 3),
                                BlockPredicateFilter.forPredicate(
                                        BlockPredicate.allOf(
                                                BlockPredicate.ONLY_IN_AIR_PREDICATE,
                                                BlockPredicate.wouldSurvive(
                                                        MiaBlocks.GLOOM_BERRY_PLANT
                                                                .get()
                                                                .defaultBlockState(),
                                                        BlockPos.ZERO))),
                                BiomeFilter.biome())));

        ceilingPlant(
                context,
                CAVES_CEILING_VEGETATION,
                configured.getOrThrow(vanillaConfigured("moss_patch_ceiling")),
                125,
                12);
        context.register(
                POOL_WITH_REED,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.POOL_WITH_REED),
                        List.of(
                                CountPlacement.of(62),
                                InSquarePlacement.spread(),
                                HeightRangePlacement.uniform(
                                        VerticalAnchor.aboveBottom(128),
                                        VerticalAnchor.belowTop(8)),
                                EnvironmentScanPlacement.scanningFor(
                                        Direction.DOWN,
                                        BlockPredicate.solid(),
                                        BlockPredicate.ONLY_IN_AIR_PREDICATE,
                                        12),
                                RandomOffsetPlacement.vertical(ConstantInt.of(1)),
                                BiomeFilter.biome())));
        context.register(
                SPRING_WATER,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.SPRING_WATER),
                        List.of(
                                CountPlacement.of(10),
                                InSquarePlacement.spread(),
                                HeightRangePlacement.triangle(
                                        VerticalAnchor.absolute(-64), VerticalAnchor.top()),
                                BiomeFilter.biome())));
        context.register(
                LAKE_WATER,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.LAKE_WATER),
                        List.of(
                                RarityFilter.onAverageOnceEvery(4), InSquarePlacement.spread(),
                                HeightmapPlacement.onHeightmap(Heightmap.Types.WORLD_SURFACE_WG),
                                        BiomeFilter.biome())));
        context.register(
                SLAB_RUINS,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.SLAB_RUINS),
                        List.of(
                                RarityFilter.onAverageOnceEvery(2),
                                InSquarePlacement.spread(),
                                HeightRangePlacement.uniform(
                                        VerticalAnchor.aboveBottom(128),
                                        VerticalAnchor.belowTop(64)),
                                BiomeFilter.biome())));
        context.register(
                RAW_IRON,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.RAW_IRON),
                        List.of(
                                RarityFilter.onAverageOnceEvery(5),
                                FastCountOnEveryLayerPlacement.of(1),
                                UnsupportableFilterPlacement.of(),
                                BiomeFilter.biome())));
        ceilingPlant(context, SUN_STONE, configured.getOrThrow(MiaAbyssFeatures.SUN_STONE), 2, 12);
        context.register(
                PRASIOLITE_GEODE,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.PRASIOLITE_GEODE),
                        List.of(
                                RarityFilter.onAverageOnceEvery(240),
                                InSquarePlacement.spread(),
                                HeightRangePlacement.uniform(
                                        VerticalAnchor.aboveBottom(128),
                                        VerticalAnchor.belowTop(64)),
                                BiomeFilter.biome())));
        context.register(
                PRASIOLITE_CLUSTER,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.PRASIOLITE_CLUSTER),
                        List.of(
                                CountPlacement.of(UniformInt.of(3, 6)),
                                InSquarePlacement.spread(),
                                HeightRangePlacement.uniform(
                                        VerticalAnchor.absolute(0), VerticalAnchor.absolute(450)),
                                BiomeFilter.biome())));
        context.register(
                BIG_PRASIOLITE_CLUSTER,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.BIG_PRASIOLITE_CLUSTER),
                        List.of(
                                RarityFilter.onAverageOnceEvery(10),
                                CountPlacement.of(UniformInt.of(1, 2)),
                                InSquarePlacement.spread(),
                                HeightRangePlacement.uniform(
                                        VerticalAnchor.absolute(16), VerticalAnchor.absolute(400)),
                                BiomeFilter.biome())));
        ore(context, ORE_DIRT, configured.getOrThrow(MiaAbyssFeatures.ORE_DIRT), 7);
        ore(context, ORE_GRAVEL, configured.getOrThrow(MiaAbyssFeatures.ORE_GRAVEL), 14);
        ore(context, ORE_IRON, configured.getOrThrow(MiaAbyssFeatures.ORE_IRON), 10);
        ore(context, ORE_COPPER, configured.getOrThrow(MiaAbyssFeatures.ORE_COPPER), 8);
        ore(context, ORE_GOLD, configured.getOrThrow(MiaAbyssFeatures.ORE_GOLD), 8);
        ore(context, ORE_LAPIS, configured.getOrThrow(MiaAbyssFeatures.ORE_LAPIS), 16);
        ore(context, ORE_REDSTONE, configured.getOrThrow(MiaAbyssFeatures.ORE_REDSTONE), 16);
        ore(context, ORE_DIAMOND, configured.getOrThrow(MiaAbyssFeatures.ORE_DIAMOND), 12);
        ore(context, ORE_EMERALD, configured.getOrThrow(MiaAbyssFeatures.ORE_EMERALD), 20);
        ore(context, ORE_QUARTZ, configured.getOrThrow(MiaAbyssFeatures.ORE_QUARTZ), 16);
        ore(context, ORE_CHLOROPHYTE, configured.getOrThrow(MiaAbyssFeatures.ORE_CHLOROPHYTE), 21);
        PlacementModifier skyfogSoil =
                BlockPredicateFilter.forPredicate(
                        BlockPredicate.matchesTag(
                                new BlockPos(0, -1, 0), BlockTags.SUPPORTS_VEGETATION));
        context.register(
                FALLEN_SKYFOG_LOG,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.FALLEN_SKYFOG_LOG),
                        List.of(
                                RarityFilter.onAverageOnceEvery(2),
                                TreeOnEveryLayerPlacement.of(1),
                                skyfogSoil,
                                BiomeFilter.biome())));
        context.register(
                ABYSS_FALLEN_SKYFOG_LOG,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.FALLEN_SKYFOG_LOG),
                        List.of(
                                TreeOnEveryLayerPlacement.below(1, 300),
                                skyfogSoil,
                                BiomeFilter.biome())));
        context.register(
                FALLEN_DUSKVEIL_LOG,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.FALLEN_DUSKVEIL_LOG),
                        List.of(
                                RarityFilter.onAverageOnceEvery(2),
                                TreeOnEveryLayerPlacement.of(1),
                                skyfogSoil,
                                BiomeFilter.biome())));
        context.register(
                FALLEN_FOSSILIZED_LOG,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.FALLEN_FOSSILIZED_LOG),
                        List.of(
                                RarityFilter.onAverageOnceEvery(2),
                                TreeOnEveryLayerPlacement.of(1),
                                skyfogSoil,
                                BiomeFilter.biome())));
        context.register(
                FALLEN_VERDANT_STEM,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.FALLEN_VERDANT_STEM),
                        List.of(TreeOnEveryLayerPlacement.of(1), skyfogSoil, BiomeFilter.biome())));
        context.register(
                TREES_SKYFOG,
                new PlacedFeature(
                        configured.getOrThrow(MiaTreeFeatures.SKYFOG_TREE),
                        List.of(TreeOnEveryLayerPlacement.of(8), skyfogSoil, BiomeFilter.biome())));
        context.register(
                ABYSS_TREES_SKYFOG,
                new PlacedFeature(
                        configured.getOrThrow(MiaTreeFeatures.SKYFOG_TREE),
                        List.of(
                                TreeOnEveryLayerPlacement.below(8, 300),
                                skyfogSoil,
                                BiomeFilter.biome())));
        context.register(
                GIANT_FOREST_TREES_SKYFOG,
                new PlacedFeature(
                        configured.getOrThrow(MiaTreeFeatures.SKYFOG_TREE),
                        List.of(
                                RarityFilter.onAverageOnceEvery(8),
                                FossilTreeOnEveryLayerPlacement.of(1, false),
                                skyfogSoil,
                                BiomeFilter.biome())));
        context.register(
                DENSE_TREES_SKYFOG,
                new PlacedFeature(
                        configured.getOrThrow(MiaTreeFeatures.SKYFOG_TREE),
                        List.of(
                                TreeOnEveryLayerPlacement.of(16),
                                skyfogSoil,
                                BiomeFilter.biome())));
        context.register(
                OVERWORLD_TREES_SKYFOG,
                new PlacedFeature(
                        configured.getOrThrow(MiaTreeFeatures.SKYFOG_TREE),
                        List.of(TreeOnEveryLayerPlacement.of(8), skyfogSoil, BiomeFilter.biome())));
        context.register(
                TREES_DUSKVEIL,
                new PlacedFeature(
                        configured.getOrThrow(MiaTreeFeatures.DUSKVEIL_TREE),
                        List.of(
                                TreeOnEveryLayerPlacement.of(16),
                                skyfogSoil,
                                BiomeFilter.biome())));
        context.register(
                TREES_VERDANT_FUNGUS,
                new PlacedFeature(
                        configured.getOrThrow(MiaTreeFeatures.VERDANT_FUNGUS),
                        List.of(TreeOnEveryLayerPlacement.of(8), BiomeFilter.biome())));
        context.register(
                TREES_PRIMO_FUNGUS,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.TREES_PRIMO_FUNGUS),
                        List.of(TreeOnEveryLayerPlacement.of(2), BiomeFilter.biome())));
        context.register(
                MYCELIUM_PATCH,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.MYCELIUM_PATCH),
                        List.of(
                                CountPlacement.of(188),
                                CountPlacement.of(2),
                                InSquarePlacement.spread(),
                                PlacementUtils.RANGE_BOTTOM_TO_MAX_TERRAIN_HEIGHT,
                                EnvironmentScanPlacement.scanningFor(
                                        Direction.DOWN,
                                        BlockPredicate.solid(),
                                        BlockPredicate.ONLY_IN_AIR_PREDICATE,
                                        12),
                                RandomOffsetPlacement.vertical(ConstantInt.of(1)),
                                BiomeFilter.biome())));
        context.register(
                TREES_INVERTED,
                new PlacedFeature(
                        configured.getOrThrow(MiaTreeFeatures.INVERTED_TREE),
                        List.of(InvertedCountOnEveryLayerPlacement.of(6), BiomeFilter.biome())));
        context.register(
                TREES_FOSSILIZED,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.TREES_FOSSILIZED),
                        List.of(TreeOnEveryLayerPlacement.of(8), BiomeFilter.biome())));
        context.register(
                GIANT_FOREST_TREES_FOSSILIZED,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.TREES_FOSSILIZED),
                        List.of(
                                RarityFilter.onAverageOnceEvery(8),
                                FossilTreeOnEveryLayerPlacement.of(1, false),
                                BiomeFilter.biome())));
        context.register(
                GIANT_FOSSILIZED_STUMPS,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.GIANT_FOSSILIZED_STUMP),
                        List.of(
                                RarityFilter.onAverageOnceEvery(2), InSquarePlacement.spread(),
                                Layer2SurfacePlacement.of(), BiomeFilter.biome())));
        context.register(
                SPARSE_GIANT_FOSSILIZED_STUMPS,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.GIANT_FOSSILIZED_STUMP),
                        List.of(
                                RarityFilter.onAverageOnceEvery(5), InSquarePlacement.spread(),
                                Layer2SurfacePlacement.of(), BiomeFilter.biome())));
        context.register(
                TREES_FOSSILIZED_UNDER,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.TREES_FOSSILIZED_UNDER),
                        List.of(TreeOnEveryLayerPlacement.of(12), BiomeFilter.biome())));
        context.register(
                TREES_FOSSILIZED_UNDER_CEILING,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.TREES_FOSSILIZED_UNDER_CEILING),
                        List.of(InvertedCountOnEveryLayerPlacement.of(6), BiomeFilter.biome())));
        context.register(
                LAYER2_TREES_FOSSILIZED,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.TREES_FOSSILIZED),
                        List.of(
                                FossilTreeOnEveryLayerPlacement.of(8, false),
                                BiomeFilter.biome())));
        context.register(
                LAYER2_TREES_FOSSILIZED_CEILING,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.TREES_FOSSILIZED_CEILING),
                        List.of(InvertedCountOnEveryLayerPlacement.of(6), BiomeFilter.biome())));
        context.register(
                LAYER2_TREES_FOSSILIZED_WATER,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.TREES_FOSSILIZED_UNDER),
                        List.of(
                                FossilTreeOnEveryLayerPlacement.of(12, true),
                                BiomeFilter.biome())));
        context.register(
                LAYER2_TREES_FOSSILIZED_WATER_CEILING,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.TREES_FOSSILIZED_UNDER_CEILING),
                        List.of(InvertedCountOnEveryLayerPlacement.of(6), BiomeFilter.biome())));
        context.register(
                LAYER2_UNDERWATER_VEGETATION,
                new PlacedFeature(
                        configured.getOrThrow(MiaAbyssFeatures.LAYER2_UNDERWATER_VEGETATION),
                        List.of(
                                CountPlacement.of(48),
                                InSquarePlacement.spread(),
                                Layer2SurfacePlacement.of(Heightmap.Types.OCEAN_FLOOR_WG),
                                BlockPredicateFilter.forPredicate(
                                        BlockPredicate.matchesBlocks(Blocks.WATER)),
                                BiomeFilter.biome())));
    }

    /**
     * 26.1 replacement for RandomPatch: layer anchor → N tries → triangle scatter → only air.
     */
    private static List<PlacementModifier> patchOnEveryLayer(
            @Nullable PlacementModifier prefix,
            int layerCount,
            int tries,
            int xzSpread,
            int ySpread) {
        ArrayList<PlacementModifier> modifiers = new ArrayList<>();
        if (prefix != null) {
            modifiers.add(prefix);
        }
        modifiers.add(FastCountOnEveryLayerPlacement.of(layerCount));
        modifiers.add(CountPlacement.of(tries));
        modifiers.add(RandomOffsetPlacement.ofTriangle(xzSpread, ySpread));
        modifiers.add(BlockPredicateFilter.forPredicate(BlockPredicate.ONLY_IN_AIR_PREDICATE));
        modifiers.add(BiomeFilter.biome());
        return List.copyOf(modifiers);
    }

    private static void ceilingPlant(
            BootstrapContext<PlacedFeature> context,
            ResourceKey<PlacedFeature> key,
            Holder<ConfiguredFeature<?, ?>> configured,
            int count,
            int scanDistance) {
        context.register(
                key,
                new PlacedFeature(
                        configured,
                        List.of(
                                CountPlacement.of(count),
                                InSquarePlacement.spread(),
                                HeightRangePlacement.uniform(
                                        VerticalAnchor.aboveBottom(128),
                                        VerticalAnchor.belowTop(8)),
                                EnvironmentScanPlacement.scanningFor(
                                        Direction.UP,
                                        BlockPredicate.hasSturdyFace(Direction.DOWN),
                                        BlockPredicate.ONLY_IN_AIR_PREDICATE,
                                        scanDistance),
                                RandomOffsetPlacement.vertical(ConstantInt.of(-1)),
                                BiomeFilter.biome())));
    }

    private static void ore(
            BootstrapContext<PlacedFeature> context,
            ResourceKey<PlacedFeature> key,
            Holder<ConfiguredFeature<?, ?>> configured,
            int count) {
        context.register(
                key,
                new PlacedFeature(
                        configured,
                        List.of(
                                CountPlacement.of(count),
                                InSquarePlacement.spread(),
                                HeightRangePlacement.uniform(
                                        VerticalAnchor.aboveBottom(128),
                                        VerticalAnchor.belowTop(8)),
                                BiomeFilter.biome())));
    }

    public static void bootstrapLayer2Vegetation(
            BootstrapContext<PlacedFeature> context,
            HolderGetter<PlacedFeature> originals,
            List<ResourceKey<PlacedFeature>> vegetation) {
        var configured = context.lookup(Registries.CONFIGURED_FEATURE);
        for (var original : vegetation) {
            var source = originals.getOrThrow(original).value();
            int maxWaterDepth = -1;
            for (var modifier : source.placement()) {
                if (modifier instanceof SurfaceWaterDepthFilter depth) {
                    maxWaterDepth =
                            SurfaceWaterDepthFilter.CODEC
                                    .codec()
                                    .encodeStart(JsonOps.INSTANCE, depth)
                                    .getOrThrow()
                                    .getAsJsonObject()
                                    .get("max_water_depth")
                                    .getAsInt();
                }
            }

            var placement = new ArrayList<PlacementModifier>();
            for (var modifier : source.placement()) {
                if (modifier instanceof SurfaceWaterDepthFilter) continue;
                if (modifier instanceof HeightmapPlacement heightmap) {
                    var json =
                            HeightmapPlacement.CODEC
                                    .codec()
                                    .encodeStart(JsonOps.INSTANCE, heightmap)
                                    .getOrThrow();
                    var type =
                            Heightmap.Types.CODEC
                                    .parse(
                                            JsonOps.INSTANCE,
                                            json.getAsJsonObject().get("heightmap"))
                                    .getOrThrow();
                    placement.add(Layer2SurfacePlacement.of(type, maxWaterDepth));
                } else {
                    placement.add(modifier);
                }
            }
            var feature =
                    MiaAbyssFeatures.layer2VegetationKey(
                            source.feature().unwrapKey().orElseThrow());
            context.register(
                    layer2VegetationKey(original),
                    new PlacedFeature(configured.getOrThrow(feature), List.copyOf(placement)));
        }
    }

    public static ResourceKey<PlacedFeature> layer2VegetationKey(
            ResourceKey<PlacedFeature> original) {
        return ResourceKey.create(
                Registries.PLACED_FEATURE,
                MementoInAbyss.asResource("layer2/vanilla/" + original.identifier().getPath()));
    }

    private static ResourceKey<PlacedFeature> key(String name) {
        return ResourceKey.create(
                Registries.PLACED_FEATURE, MementoInAbyss.asResource("the_abyss/" + name));
    }

    private static ResourceKey<ConfiguredFeature<?, ?>> vanillaConfigured(String name) {
        return ResourceKey.create(
                Registries.CONFIGURED_FEATURE, Identifier.withDefaultNamespace(name));
    }

    private MiaAbyssPlacements() {}
}
