package com.altnoir.mementoinabyss.impl.lod.server;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.blending.Blender;

/** One 4x4 tile plus a shared one-chunk decoration and lighting border. No tickets or level writes. */
final class LodGenerator {
    private final ServerLevel level;
    private final BooleanSupplier current;
    private final ChunkGenerator generator;
    private final LinkedHashMap<
                    Long, CompletableFuture<Long2ObjectOpenHashMap<LevelChunkSection[]>>>
            tiles = new LinkedHashMap<>(16, .75f, true);

    LodGenerator(ServerLevel level, BooleanSupplier current) {
        this.level = level;
        this.current = current;
        generator = level.getChunkSource().getGenerator();
    }

    int pendingTiles() {
        int count = 0;
        for (var tile : tiles.values()) if (!tile.isDone()) count++;
        return count;
    }

    boolean pending(ChunkPos pos) {
        var tile = tiles.get(ChunkPos.pack(pos.x() & ~3, pos.z() & ~3));
        return tile != null && !tile.isDone();
    }

    // Called on the server thread after the live and saved chunk lookups miss.
    CompletableFuture<LevelChunkSection[]> generate(
            ChunkPos pos, ChunkPos center, Executor executor) {
        int x = center.x() & ~3, z = center.z() & ~3;
        long key = ChunkPos.pack(x, z);
        var tile = tiles.get(key);
        if (tile == null || tile.isCompletedExceptionally()) {
            if (tiles.size() >= 12) {
                var iterator = tiles.values().iterator();
                while (iterator.hasNext())
                    if (iterator.next().isDone()) {
                        iterator.remove();
                        break;
                    }
            }
            tile =
                    CompletableFuture.supplyAsync(() -> new Tile(x, z), executor)
                            .thenComposeAsync(Tile::terrain, executor)
                            .thenApplyAsync(Tile::decorate, executor);
            tiles.put(key, tile);
        }
        return tile.thenApply(chunks -> Objects.requireNonNull(chunks.get(pos.pack())));
    }

    private void check() {
        if (!current.getAsBoolean()) throw new CancellationException();
    }

    private final class Tile {
        final StaticCache2D<GenerationChunkHolder> cache;
        final List<ProtoChunk> chunks = new ArrayList<>(36);

        Tile(int x0, int z0) {
            check();
            // Vanilla references and carvers query eight chunks beyond the work area.
            boolean structures =
                    level.getServer().getWorldGenSettings().options().generateStructures();
            var state = level.getChunkSource().getGeneratorState();
            cache =
                    StaticCache2D.create(
                            x0 + 2,
                            z0 + 2,
                            11,
                            (x, z) -> {
                                check();
                                var chunk =
                                        new ProtoChunk(
                                                new ChunkPos(x, z),
                                                UpgradeData.EMPTY,
                                                level,
                                                level.palettedContainerFactory(),
                                                null);
                                if (structures)
                                    generator.createStructures(
                                            level.registryAccess(),
                                            state,
                                            level.structureManager(),
                                            chunk,
                                            level.getStructureManager(),
                                            level.dimension());
                                chunk.setPersistedStatus(ChunkStatus.STRUCTURE_STARTS);
                                if (x >= x0 - 1 && x <= x0 + 4 && z >= z0 - 1 && z <= z0 + 4)
                                    chunks.add(chunk);
                                return new TemporaryChunkHolder(chunk);
                            });
            for (var chunk : chunks) {
                if (structures) {
                    var region = region(chunk, ChunkStatus.STRUCTURE_REFERENCES);
                    generator.createReferences(
                            region, level.structureManager().forWorldGenRegion(region), chunk);
                }
                chunk.setPersistedStatus(ChunkStatus.STRUCTURE_REFERENCES);
            }
        }

        WorldGenRegion region(ProtoChunk chunk, ChunkStatus status) {
            return new TemporaryWorldGenRegion(
                    level, cache, ChunkPyramid.GENERATION_PYRAMID.getStepTo(status), chunk);
        }

        CompletableFuture<Tile> terrain() {
            var jobs = new ArrayList<CompletableFuture<?>>();
            var random = level.getChunkSource().randomState();
            for (var chunk : chunks) {
                check();
                var structures =
                        level.structureManager()
                                .forWorldGenRegion(region(chunk, ChunkStatus.NOISE));
                jobs.add(
                        generator
                                .createBiomes(random, Blender.empty(), structures, chunk)
                                .thenCompose(
                                        biomes -> {
                                            check();
                                            chunk.setPersistedStatus(ChunkStatus.BIOMES);
                                            return generator.fillFromNoise(
                                                    Blender.empty(), random, structures, biomes);
                                        })
                                .thenAccept(result -> chunk.setPersistedStatus(ChunkStatus.NOISE)));
            }
            return CompletableFuture.allOf(jobs.toArray(CompletableFuture[]::new))
                    .thenApply(ignored -> this);
        }

        Long2ObjectOpenHashMap<LevelChunkSection[]> decorate() {
            var random = level.getChunkSource().randomState();
            for (var chunk : chunks) {
                check();
                var region = region(chunk, ChunkStatus.SURFACE);
                generator.buildSurface(
                        region, level.structureManager().forWorldGenRegion(region), random, chunk);
                chunk.setPersistedStatus(ChunkStatus.SURFACE);
            }
            for (var chunk : chunks) {
                check();
                var region = region(chunk, ChunkStatus.CARVERS);
                generator.applyCarvers(
                        region,
                        level.getSeed(),
                        random,
                        region.getBiomeManager(),
                        level.structureManager().forWorldGenRegion(region),
                        chunk);
                chunk.setPersistedStatus(ChunkStatus.CARVERS);
                Heightmap.primeHeightmaps(
                        chunk,
                        EnumSet.of(
                                Heightmap.Types.MOTION_BLOCKING,
                                Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
                                Heightmap.Types.OCEAN_FLOOR,
                                Heightmap.Types.WORLD_SURFACE));
            }
            // Decorations write across chunk boundaries. Finish the whole tile before publication.
            for (var chunk : chunks) {
                check();
                var region = region(chunk, ChunkStatus.FEATURES);
                generator.applyBiomeDecoration(
                        region, chunk, level.structureManager().forWorldGenRegion(region));
            }
            var result = new Long2ObjectOpenHashMap<LevelChunkSection[]>();
            for (var chunk : chunks) result.put(chunk.getPos().pack(), chunk.getSections());
            return result;
        }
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

    /** Prevents temporary decoration from touching the real world's POI manager. */
    static final class TemporaryWorldGenRegion extends WorldGenRegion {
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
            var target = getChunk(pos);
            var previous = target.setBlockState(pos, state, flags);
            if (previous != null && previous.hasBlockEntity()) target.removeBlockEntity(pos);
            if (state.getBlock() instanceof EntityBlock block && state.hasBlockEntity()) {
                var entity = block.newBlockEntity(pos, state);
                if (entity != null) target.setBlockEntity(entity);
            }
            return true;
        }

        @Override
        public Holder<Biome> getNoiseBiome(int x, int y, int z) {
            var chunk = getChunk(x >> 2, z >> 2);
            return chunk.getPersistedStatus().isBefore(ChunkStatus.BIOMES)
                    ? getUncachedNoiseBiome(x, y, z)
                    : chunk.getNoiseBiome(x, y, z);
        }

        @Override
        public boolean addFreshEntity(Entity entity) {
            return false;
        }

        @Override
        public boolean isOldChunkAround(ChunkPos pos, int range) {
            return false;
        }
    }
}
