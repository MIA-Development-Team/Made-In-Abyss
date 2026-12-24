package com.altnoir.mementoinabyss.impl.lod.server;

import com.altnoir.mementoinabyss.foundation.concurrent.MiaExecutors;
import com.altnoir.mementoinabyss.impl.lod.LodColumn;
import com.altnoir.mementoinabyss.impl.lod.LodSection;
import com.altnoir.mementoinabyss.infrastructure.worldgen.lighting.RegionalSkyLight;
import com.mojang.logging.LogUtils;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/** One per source dimension. All scheduling and publication happen on the server thread. */
final class LodBackend {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Executor CPU = MiaExecutors.executor(MiaExecutors.Priority.LOD_LOAD);
    static final int MAX_READS = 32;
    private static final long CACHE_BYTES = 64L << 20;
    private final SimpleRegionStorage storage;
    private final ServerLevel level;
    private final LevelHeightAccessor height;
    private final boolean sky;
    private final RegionalSkyLight.@Nullable Region region;
    // Reuse the overlapping 3x3 neighborhoods of nearby relights. Never cache live snapshots.
    private final LinkedHashMap<Long, CompletableFuture<@Nullable Terrain>> terrain =
            new LinkedHashMap<>(128, .75f, true);
    private volatile boolean closed;
    private final int sectionCount;
    private final PalettedContainerFactory palettes;
    private final Long2ObjectLinkedOpenHashMap<Entry> cache = new Long2ObjectLinkedOpenHashMap<>();
    // Keep only fingerprints after the much larger terrain column is evicted.
    private final Long2ObjectLinkedOpenHashMap<Summary> summaries =
            new Long2ObjectLinkedOpenHashMap<>();
    final UUID world;
    private final Map<Long, Job> pending = new LinkedHashMap<>();
    // A superseded generation job still occupies a generation slot until its worker exits.
    private final ArrayList<CompletableFuture<?>> generation = new ArrayList<>();
    private long revision;
    private int reads;
    long bytes;
    int hits, loaded, saved, generated, failures;

    LodBackend(ServerLevel level) {
        this.level = level;
        world = level.getServer().overworld().getDataStorage().computeIfAbsent(LodWorldId.TYPE).id;
        height = LevelHeightAccessor.create(level.getMinY(), level.getHeight());
        sectionCount = height.getSectionsCount();
        palettes = level.palettedContainerFactory();
        storage = level.getChunkSource().chunkMap;
        sky = level.dimensionType().hasSkyLight();
        region = RegionalSkyLight.resolve(level);
    }

    private @Nullable ChunkAccess live(ChunkPos pos) {
        return level.getChunkSource().getChunkNow(pos.x(), pos.z());
    }

    private record Summary(long revision, boolean live, boolean relit, long[][] levels) {}

    void remember(long key, long revision, List<Integer> cells, long[] hashes) {
        var summary = summaries.get(key);
        if (summary == null || summary.revision != revision) return;
        for (int i = 0; i < hashes.length; i++) {
            if (hashes[i] == 0 || cells.get(i) == 0) continue;
            int level = Integer.numberOfTrailingZeros(cells.get(i));
            if (summary.levels[level] == null) summary.levels[level] = new long[sectionCount];
            summary.levels[level][i] = hashes[i];
        }
    }

    long validatedRevision(long key, List<Integer> cells, long[] hashes) {
        var summary = summaries.getAndMoveToLast(key);
        if (summary == null || summary.live != (live(ChunkPos.unpack(key)) != null)) return 0;
        for (int i = 0; i < cells.size(); i++) {
            int cell = cells.get(i);
            if (cell == 0) continue;
            var level = summary.levels[Integer.numberOfTrailingZeros(cell)];
            if (level == null || hashes[i] == 0 || level[i] != hashes[i]) return 0;
        }
        hits++;
        return summary.revision;
    }

    private static final class Entry {
        final LodColumn column;
        final boolean live, relit;
        final BitSet dirty = new BitSet();

        Entry(LodColumn column, boolean live, boolean relit) {
            this.column = column;
            this.live = live;
            this.relit = relit;
        }
    }

    private final class Job {
        final ChunkPos pos;
        final long revision;
        final CompletableFuture<@Nullable LodColumn> result = new CompletableFuture<>();
        CompletableFuture<@Nullable LodColumn> work;
        volatile boolean invalid;
        boolean live, generating, generated;
        int users = 1;

        Job(ChunkPos pos, long revision) {
            this.pos = pos;
            this.revision = revision;
        }

        void invalidate() {
            invalid = true;
            if (!generating) {
                reads--;
                work.cancel(false);
            }
            result.cancel(false);
        }
    }

    int generating() {
        return generation.size();
    }

    boolean canRead() {
        return reads < MAX_READS;
    }

    /** Release the viewer's interest if it leaves before a shared request completes. */
    void release(long key, CompletionStage<@Nullable LodColumn> source) {
        Job job = pending.get(key);
        if (job != null && job.result == source && --job.users == 0)
            pending.remove(key).invalidate();
    }

    /** No stage means backpressure. A stage completing with no column needs generation or lighting. */
    @Nullable CompletionStage<@Nullable LodColumn> request(ChunkPos pos, boolean generate) {
        long key = pos.pack();
        var chunk = live(pos);
        boolean loadedNow = chunk != null;
        Job job = pending.get(key);
        if (job != null && job.live != loadedNow) {
            invalidate(key, -1);
            job = null;
        }
        if (job != null) {
            job.users++;
            return job.result;
        }
        Entry entry = cache.getAndMoveToLast(key);
        if (entry != null && entry.dirty.isEmpty() && entry.live == loadedNow) {
            hits++;
            return CompletableFuture.completedFuture(entry.column);
        }

        if (!generate && !canRead()) return null;
        Job next = new Job(pos, ++revision);
        next.live = loadedNow;
        next.generating = generate;
        if (!generate) reads++;
        pending.put(key, next);
        try {
            if (generate) {
                next.work = relight(next);
                generation.add(next.work);
            } else if (chunk != null && chunk.isLightCorrect()) {
                LodColumn previous =
                        entry != null && entry.live && !entry.relit ? entry.column : null;
                var dirty = previous == null ? null : (BitSet) entry.dirty.clone();
                var light =
                        LodLighting.Layers.capture(
                                level.getChunkSource().getLightEngine(), pos, height);
                if (dirty != null && hasSky(pos)) light.includeInheritedSky(dirty);
                var blocks = snapshot(chunk, dirty);
                next.work =
                        CompletableFuture.supplyAsync(
                                () ->
                                        light.complete(blocks, hasSky(pos), false)
                                                ? convert(next, previous, dirty, blocks, light)
                                                : null,
                                MiaExecutors.executor(MiaExecutors.Priority.REAL_CHUNK_CAPTURE));
            } else if (chunk != null) {
                next.work = CompletableFuture.completedFuture(null);
            } else {
                next.work =
                        disk(pos)
                                .thenApplyAsync(
                                        t ->
                                                t == null || t.light == null
                                                        ? null
                                                        : convert(
                                                                next, null, null, t.blocks,
                                                                t.light),
                                        CPU);
            }
        } catch (RuntimeException failure) {
            next.work = CompletableFuture.failedFuture(failure);
        }
        return next.result;
    }

    private record Terrain(
            LevelChunkSection[] blocks, LodLighting.@Nullable Layers light, boolean generated) {}

    private boolean hasSky(ChunkPos pos) {
        return sky && (region == null || region.intersectsChunk(pos.x(), pos.z()));
    }

    private CompletableFuture<@Nullable Terrain> disk(ChunkPos pos) {
        long key = pos.pack();
        var old = terrain.get(key);
        if (old != null && !old.isCompletedExceptionally()) return old;
        if (terrain.size() >= 128) {
            var entries = terrain.values().iterator();
            while (entries.hasNext())
                if (entries.next().isDone()) {
                    entries.remove();
                    break;
                }
        }
        var read =
                storage.read(pos)
                        .thenApplyAsync(
                                tag ->
                                        readSaved(
                                                pos,
                                                tag.orElse(null),
                                                height,
                                                palettes,
                                                hasSky(pos)),
                                CPU);
        terrain.put(key, read);
        return read;
    }

    // Resolve one missing neighbor at a time per generation slot. Disk and generation workers never
    // wait for each other. An overlapping job may already be generating the same chunk.
    private CompletableFuture<Terrain> neighbor(Job job, ChunkPos pos) {
        if (job.invalid) throw new CancellationException();
        var live = live(pos);
        if (live != null)
            return CompletableFuture.completedFuture(
                    new Terrain(snapshot(live, null), null, false));
        var read = disk(pos);
        return read.thenComposeAsync(
                saved -> {
                    if (job.invalid) throw new CancellationException();
                    if (saved != null) return CompletableFuture.completedFuture(saved);
                    var shared = terrain.get(pos.pack());
                    if (shared != null && shared != read) return neighbor(job, pos);
                    var generated =
                            LodGenerator.generate(level, pos, () -> !closed)
                                    .thenApply(
                                            chunk -> new Terrain(chunk.getSections(), null, true));
                    terrain.put(pos.pack(), generated);
                    return generated;
                },
                level.getServer());
    }

    private CompletableFuture<LodColumn> relight(Job job) {
        var blocks = new LevelChunkSection[9][];
        CompletableFuture<Void> ready = CompletableFuture.completedFuture(null);
        for (int i = 0; i < 9; i++) {
            int index = i;
            var pos = new ChunkPos(job.pos.x() + i % 3 - 1, job.pos.z() + i / 3 - 1);
            ready =
                    ready.thenComposeAsync(
                            _ ->
                                    neighbor(job, pos)
                                            .thenAccept(
                                                    t -> {
                                                        blocks[index] = t.blocks;
                                                        if (index == 4) job.generated = t.generated;
                                                    }),
                            level.getServer());
        }
        return ready.thenApplyAsync(
                _ -> {
                    if (job.invalid) throw new CancellationException();
                    var light =
                            new LodLighting(job.pos, height, region)
                                    .calculate(blocks, palettes, sky);
                    return convert(job, null, null, blocks[4], light);
                },
                CPU);
    }

    private static @Nullable Terrain readSaved(
            ChunkPos pos,
            @Nullable CompoundTag tag,
            LevelHeightAccessor height,
            PalettedContainerFactory palettes,
            boolean sky) {
        if (tag == null) return null;
        if (tag.getInt("xPos").orElseThrow() != pos.x()
                || tag.getInt("zPos").orElseThrow() != pos.z()
                || NbtUtils.getDataVersion(tag, -1)
                        != SharedConstants.getCurrentVersion().dataVersion().version())
            throw new IllegalArgumentException(
                    "Unexpected source chunk coordinates or data version");
        ChunkStatus status = tag.read("Status", ChunkStatus.CODEC).orElseThrow();
        if (!status.isOrAfter(ChunkStatus.SURFACE)) return null;
        int minSection = height.getMinSectionY(), sectionCount = height.getSectionsCount();
        var blocks = new LevelChunkSection[sectionCount];
        var light =
                status.isOrAfter(ChunkStatus.LIGHT) && tag.getBooleanOr("isLightOn", false)
                        ? new LodLighting.Layers(sectionCount)
                        : null;
        for (var raw : tag.getList("sections").orElseThrow()) {
            var section = raw.asCompound().orElseThrow();
            int y = section.getByte("Y").orElseThrow() - minSection;
            if (light != null && y >= -1 && y <= sectionCount && !light.read(section, y))
                light = null;
            if (y < 0 || y >= sectionCount || !section.contains("block_states")) continue;
            var states =
                    palettes.blockStatesContainerCodec()
                            .parse(
                                    NbtOps.INSTANCE,
                                    section.getCompound("block_states").orElseThrow())
                            .getOrThrow();
            var biomes =
                    section.getCompound("biomes")
                            .flatMap(
                                    data ->
                                            palettes.biomeContainerCodec()
                                                    .parse(NbtOps.INSTANCE, data)
                                                    .result())
                            .orElseGet(palettes::createForBiomes);
            blocks[y] = new LevelChunkSection(states, biomes);
        }
        if (light != null && !light.complete(blocks, sky, true)) light = null;
        return new Terrain(blocks, light, false);
    }

    private LevelChunkSection[] snapshot(ChunkAccess chunk, @Nullable BitSet dirty) {
        var result = new LevelChunkSection[sectionCount];
        for (int i = 0; i < sectionCount; i++) {
            if ((dirty == null || dirty.get(i)) && !chunk.getSection(i).hasOnlyAir())
                result[i] = chunk.getSection(i).copy();
        }
        return result;
    }

    private LodColumn convert(
            Job job,
            @Nullable LodColumn previous,
            @Nullable BitSet dirty,
            LevelChunkSection[] blocks,
            LodLighting.Layers light) {
        var sections = new LodSection[sectionCount];
        boolean skylit = hasSky(job.pos);
        for (int i = 0; i < sectionCount; i++) {
            if (dirty != null && !dirty.get(i)) continue;
            var part = blocks[i];
            var data = part == null ? LodSection.AIR : LodSection.from(part.getStates());
            int biome =
                    data == LodSection.AIR
                            ? 0
                            : palettes.biomeStrategy()
                                    .globalMap()
                                    .getIdOrThrow(part.getNoiseBiome(2, 2, 2));
            sections[i] = data.withEnvironment(biome, light.pack(i, skylit, region, job.pos));
        }
        return new LodColumn(job.revision, previous, sections);
    }

    // Only locally relit columns depend on the surrounding snapshots. The neighboring
    // terrain itself is still valid and can be reused by the next job.
    boolean invalidateNeighbor(long key) {
        var job = pending.get(key);
        var entry = cache.get(key);
        var summary = summaries.get(key);
        if ((job == null || !job.generating)
                && (entry == null || !entry.relit)
                && (summary == null || !summary.relit)) return false;
        invalidateColumn(key, -1);
        return true;
    }

    /** A full invalidation also covers load, save and unload transitions. */
    void invalidate(long key, int section) {
        terrain.remove(key);
        invalidateColumn(key, section);
    }

    private void invalidateColumn(long key, int section) {
        summaries.remove(key);
        Job job = pending.remove(key);
        if (job != null) job.invalidate();
        Entry entry = cache.get(key);
        if (entry == null) return;
        if (entry.live && section >= 0 && section < sectionCount) entry.dirty.set(section);
        else {
            cache.remove(key);
            bytes -= entry.column.bytes();
        }
    }

    /** Poll only bounded in-flight work. Never wait for disk, worldgen or conversions on a tick. */
    void tick() {
        generation.removeIf(CompletableFuture::isDone);
        var it = pending.values().iterator();
        while (it.hasNext()) {
            Job job = it.next();
            if (!job.work.isDone()) continue;
            it.remove();
            boolean loadedNow = live(job.pos) != null;
            if (job.live != loadedNow) {
                job.invalidate();
                continue;
            }
            if (!job.generating) reads--;
            try {
                LodColumn result = job.work.getNow(null);
                if (result == null) {
                    job.result.complete(null);
                    continue;
                }
                if (job.live) loaded++;
                else if (job.generated) generated++;
                else saved++;
                summaries.putAndMoveToLast(
                        job.pos.pack(),
                        new Summary(result.revision(), job.live, job.generating, new long[5][]));
                if (summaries.size() > Math.min(32768, 1_000_000 / sectionCount))
                    summaries.removeFirst();
                Entry old =
                        cache.putAndMoveToLast(
                                job.pos.pack(), new Entry(result, job.live, job.generating));
                bytes += result.bytes() - (old == null ? 0 : old.column.bytes());
                while (bytes > CACHE_BYTES || cache.size() > 8192)
                    bytes -= cache.removeFirst().column.bytes();
                job.result.complete(result);
            } catch (RuntimeException failure) {
                failures++;
                if (failures <= 3 || failures % 100 == 0)
                    LOGGER.warn(
                            "LOD request failed for {} in {}",
                            job.pos,
                            storage.storageInfo(),
                            failure);
                job.result.completeExceptionally(failure);
            }
        }
    }

    void close() {
        closed = true;
        terrain.clear();
        pending.values().forEach(Job::invalidate);
        pending.clear();
        generation.clear();
        cache.clear();
        summaries.clear();
        bytes = 0;
    }
}
