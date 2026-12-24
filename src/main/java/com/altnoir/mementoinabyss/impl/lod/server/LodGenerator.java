package com.altnoir.mementoinabyss.impl.lod.server;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.foundation.concurrent.MiaExecutors;
import com.altnoir.mementoinabyss.mixin.accessor.StructureManagerAccessor;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;

/** Isolated terrain generation. No chunk tickets, real chunk writes, or server-side entities. */
final class LodGenerator {
    private static final Executor EXECUTOR = MiaExecutors.executor(MiaExecutors.Priority.LOD_LOAD);

    static CompletableFuture<ChunkAccess> generate(
            ServerLevel level, ChunkPos pos, BooleanSupplier current) {
        ChunkGenerator generator = level.getChunkSource().getGenerator();
        RandomState random = level.getChunkSource().randomState();
        StructureManager structures = terrainOnlyStructureManager(level);
        return CompletableFuture.supplyAsync(
                        () -> {
                            check(current);
                            return new ProtoChunk(
                                    pos,
                                    UpgradeData.EMPTY,
                                    level,
                                    level.palettedContainerFactory(),
                                    null);
                        },
                        EXECUTOR)
                .thenCompose(
                        chunk -> generator.createBiomes(random, Blender.empty(), structures, chunk))
                .thenCompose(
                        chunk -> {
                            check(current);
                            return generator.fillFromNoise(
                                    Blender.empty(),
                                    random,
                                    structures,
                                    advanceStatus(chunk, ChunkStatus.BIOMES));
                        })
                .thenApplyAsync(
                        chunk -> {
                            check(current);
                            buildSurface(
                                    level,
                                    generator,
                                    structures,
                                    random,
                                    advanceStatus(chunk, ChunkStatus.NOISE));
                            check(current);
                            return addTrees(level, generator, chunk);
                        },
                        EXECUTOR);
    }

    private static void check(BooleanSupplier current) {
        if (!current.getAsBoolean()) throw new CancellationException();
    }

    private static void buildSurface(
            ServerLevel source,
            ChunkGenerator generator,
            StructureManager structureManager,
            RandomState randomState,
            ChunkAccess chunk) {
        if (generator instanceof NoiseBasedChunkGenerator noiseGenerator) {
            noiseGenerator.buildSurface(
                    chunk,
                    new WorldGenerationContext(generator, source),
                    randomState,
                    structureManager,
                    source.getBiomeManager(),
                    source.registryAccess().lookupOrThrow(Registries.BIOME),
                    Blender.empty());
        }
        advanceStatus(chunk, ChunkStatus.SURFACE);
    }

    private static ChunkAccess advanceStatus(ChunkAccess chunk, ChunkStatus status) {
        if (chunk instanceof ProtoChunk protoChunk
                && protoChunk.getPersistedStatus().isBefore(status)) {
            protoChunk.setPersistedStatus(status);
        }
        return chunk;
    }

    /** Places only this mod's tree placed-features, without running the rest of FEATURES. */
    private static ChunkAccess addTrees(
            ServerLevel source, ChunkGenerator generator, ChunkAccess chunk) {
        Map<String, Holder<PlacedFeature>> trees = new LinkedHashMap<>();
        Set<Holder<Biome>> biomes = new HashSet<>();
        for (var section : chunk.getSections()) section.getBiomes().getAll(biomes::add);
        int vegetationStep = GenerationStep.Decoration.VEGETAL_DECORATION.ordinal();
        for (Holder<Biome> biome : biomes) {
            var features = biome.value().getGenerationSettings().features();
            if (vegetationStep >= features.size()) continue;
            for (Holder<PlacedFeature> feature : features.get(vegetationStep)) {
                feature.unwrapKey()
                        .ifPresent(
                                key -> {
                                    var id = key.identifier();
                                    String path = id.getPath();
                                    String name = path.substring(path.lastIndexOf('/') + 1);
                                    if (id.getNamespace().equals(MementoInAbyss.ID)
                                            && (name.startsWith("trees_")
                                                    || name.startsWith("dense_trees_"))) {
                                        trees.putIfAbsent(id.toString(), feature);
                                    }
                                });
            }
        }
        if (trees.isEmpty()) return chunk;

        Heightmap.primeHeightmaps(
                chunk,
                EnumSet.of(
                        Heightmap.Types.MOTION_BLOCKING,
                        Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
                        Heightmap.Types.OCEAN_FLOOR,
                        Heightmap.Types.WORLD_SURFACE));
        ChunkPos center = chunk.getPos();
        StaticCache2D<GenerationChunkHolder> cache =
                StaticCache2D.create(
                        center.x(),
                        center.z(),
                        1,
                        (x, z) ->
                                new TemporaryChunkHolder(
                                        x == center.x() && z == center.z()
                                                ? chunk
                                                : new ProtoChunk(
                                                        new ChunkPos(x, z),
                                                        UpgradeData.EMPTY,
                                                        source,
                                                        source.palettedContainerFactory(),
                                                        null)));
        var featureStep = ChunkPyramid.GENERATION_PYRAMID.getStepTo(ChunkStatus.FEATURES);
        WorldGenRegion region = new TemporaryWorldGenRegion(source, cache, featureStep, chunk);
        BlockPos origin =
                new BlockPos(center.getMinBlockX(), source.getMinY(), center.getMinBlockZ());
        WorldgenRandom random = new WorldgenRandom(new XoroshiroRandomSource(0L));
        long decorationSeed =
                random.setDecorationSeed(source.getSeed(), origin.getX(), origin.getZ());
        List<Map.Entry<String, Holder<PlacedFeature>>> ordered = new ArrayList<>(trees.entrySet());
        ordered.sort(Map.Entry.comparingByKey());
        for (int index = 0; index < ordered.size(); index++) {
            random.setFeatureSeed(decorationSeed, index, vegetationStep);
            ordered.get(index)
                    .getValue()
                    .value()
                    .placeWithBiomeCheck(region, generator, random, origin);
        }
        return chunk;
    }

    private static StructureManager terrainOnlyStructureManager(ServerLevel source) {
        var structures = (StructureManagerAccessor) source.structureManager();
        return new StructureManager(
                source,
                source.getServer().getWorldGenSettings().options(),
                structures.mia$structureCheck()) {
            @Override
            public List<StructureStart> startsForStructure(
                    ChunkPos pos, Predicate<Structure> matcher) {
                return List.of();
            }
        };
    }

    private static final class TemporaryChunkHolder extends GenerationChunkHolder {
        private final ChunkAccess chunk;

        private TemporaryChunkHolder(ChunkAccess chunk) {
            super(chunk.getPos());
            this.chunk = chunk;
        }

        @Override
        public ChunkAccess getChunkIfPresentUnchecked(ChunkStatus status) {
            return chunk;
        }

        @Override
        protected void addSaveDependency(CompletableFuture<?> sync) {}

        @Override
        public int getTicketLevel() {
            return 33;
        }

        @Override
        public int getQueueLevel() {
            return 33;
        }
    }

    /** Prevents temporary tree placement from touching the real world's POI manager. */
    private static final class TemporaryWorldGenRegion extends WorldGenRegion {
        private TemporaryWorldGenRegion(
                ServerLevel level,
                StaticCache2D<GenerationChunkHolder> cache,
                ChunkStep step,
                ChunkAccess center) {
            super(level, cache, step, center);
        }

        @Override
        public boolean setBlock(
                BlockPos pos, BlockState state, @Block.UpdateFlags int flags, int updateLimit) {
            if (!ensureCanWrite(pos)) return false;
            getChunk(pos).setBlockState(pos, state, flags);
            return true;
        }

        @Override
        public Holder<Biome> getNoiseBiome(int quartX, int quartY, int quartZ) {
            // Neighbor chunks are write-only placeholders. Resolve biome checks directly from the
            // source.
            return getUncachedNoiseBiome(quartX, quartY, quartZ);
        }
    }

    private LodGenerator() {}
}
