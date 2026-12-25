package com.altnoir.mementoinabyss.impl.lod.server;

import com.altnoir.mementoinabyss.foundation.concurrent.MiaExecutors;
import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import com.altnoir.mementoinabyss.impl.lod.LodLightLayers;
import com.altnoir.mementoinabyss.impl.lod.LodLink;
import com.altnoir.mementoinabyss.impl.lod.LodQuality;
import com.altnoir.mementoinabyss.impl.lod.LodSection;
import com.altnoir.mementoinabyss.impl.lod.LodView;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload.Section;
import com.altnoir.mementoinabyss.infrastructure.worldgen.lighting.RegionalSkyLight;
import com.mojang.logging.LogUtils;
import it.unimi.dsi.fastutil.longs.Long2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.LongPredicate;
import net.minecraft.SharedConstants;
import net.minecraft.core.SectionPos;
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
    private static final Executor BACKGROUND =
            MiaExecutors.executor(MiaExecutors.Priority.LOD_BACKGROUND);
    static final int PAGE_WINDOW = 128;
    private static final int MAX_READS = 48;
    private static final long CACHE_BYTES = 128L << 20;
    private final SimpleRegionStorage storage;
    private final ServerLevel level;
    private final LodVolume volume;
    private static final Executor COARSE = MiaExecutors.executor(MiaExecutors.Priority.LOD_COARSE);
    private int coarseJobs;
    final LodPyramid pyramid;
    private final LodGenerator generator;
    private final LongLinkedOpenHashSet dirty = new LongLinkedOpenHashSet();
    private final Long2ObjectLinkedOpenHashMap<BitSet> refine =
            new Long2ObjectLinkedOpenHashMap<>();
    private final LevelHeightAccessor height;
    private final boolean sky;
    private final RegionalSkyLight.@Nullable Region region;
    // Reuse the overlapping 3x3 neighborhoods of nearby relights. Never cache live snapshots.
    private final LinkedHashMap<Long, CompletableFuture<Terrain>> terrain =
            new LinkedHashMap<>(128, .75f, true);
    private volatile boolean closed;
    private final int sectionCount;
    private final PalettedContainerFactory palettes;
    private final Long2ObjectLinkedOpenHashMap<Section> cache =
            new Long2ObjectLinkedOpenHashMap<>();
    // Fingerprints outlive the voxel data. Index each level independently.
    private final Long2LongLinkedOpenHashMap summaries = new Long2LongLinkedOpenHashMap();
    private final Long2ObjectOpenHashMap<CompletableFuture<@Nullable Section>> converting =
            new Long2ObjectOpenHashMap<>();
    private final Long2ObjectLinkedOpenHashMap<CompletableFuture<@Nullable Terrain>> snapshots =
            new Long2ObjectLinkedOpenHashMap<>();
    private final Long2ObjectOpenHashMap<Job> pending = new Long2ObjectOpenHashMap<>();
    private final LongLinkedOpenHashSet relit = new LongLinkedOpenHashSet();
    private final ArrayList<Job> generation = new ArrayList<>();
    final UUID world;
    private int reads;
    long bytes;
    int hits, loaded, saved, generated, failures;

    LodBackend(ServerLevel level) {
        this.level = level;
        volume = new LodVolume(level);
        world = level.getServer().overworld().getDataStorage().computeIfAbsent(LodWorldId.TYPE).id;
        height = LevelHeightAccessor.create(level.getMinY(), level.getHeight());
        sectionCount = height.getSectionsCount();
        palettes = level.palettedContainerFactory();
        storage = level.getChunkSource().chunkMap;
        sky = level.dimensionType().hasSkyLight();
        region = RegionalSkyLight.resolve(level);
        pyramid = new LodPyramid(level, world, volume, this);
        generator = new LodGenerator(level, () -> !closed);
    }

    private @Nullable ChunkAccess live(ChunkPos pos) {
        return level.getChunkSource().getChunkNow(pos.x(), pos.z());
    }

    ServerLevel sourceLevel() {
        return level;
    }

    // One sparse center ray on the server thread. A cache miss must never issue
    // world reads or terrain generation just to decide where to start the spiral.
    double focus(LodView view, LodLink link, int radius, double nearest) {
        var ray = view.centerRay();
        int levels = LodClipmap.levels(radius, view.base());
        double y0 = link.sourceY(view.y()) - height.getMinY();
        double start = 1, end = Math.min(radius, nearest);
        if (Math.abs(ray.y) > 1e-7) {
            double a = -y0 / ray.y, b = (height.getHeight() - y0) / ray.y;
            start = Math.max(start, Math.min(a, b));
            end = Math.min(end, Math.max(a, b));
        } else if (y0 < 0 || y0 >= height.getHeight()) return nearest;
        // Sub-section accuracy is enough for scheduling, even at the horizon.
        for (double d = start; d < end; d += Math.max(1, d / 256)) {
            int y = (int) Math.floor(y0 + d * ray.y);
            if (y < 0 || y >= height.getHeight()) continue;
            int x = (int) Math.floor(view.x() + d * ray.x);
            int z = (int) Math.floor(view.z() + d * ray.z);
            for (int level = 0; level < levels; level++) {
                long key =
                        LodClipmap.key(
                                level,
                                x >> (level + 4),
                                y >> (level + 4),
                                z >> (level + 4),
                                height.getMinSectionY());
                var page = cache.get(key);
                if (page == null) continue;
                int i =
                        ((x >> level) & 15)
                                | (((z >> level) & 15) << 4)
                                | (((y >> level) & 15) << 8);
                if (d >= (1 << level) && page.palette()[page.index(i)] != 0) return d;
                break; // Known air wins over any coarser parent.
            }
        }
        return nearest;
    }

    @Nullable Section match(long key, long hash) {
        if (hash == 0) return null;
        var page = cache.getAndMoveToLast(key);
        if (page == null || page.contentHash() != hash) return null;
        hits++;
        return page;
    }

    void remember(Section section) {
        summaries.putAndMoveToLast(section.key(), section.contentHash());
        if (summaries.size() > 250_000) summaries.removeFirstLong();
    }

    boolean published(Section page) {
        return summaries.get(page.key()) == page.contentHash();
    }

    void prefetch(long key) {
        if (!cache.containsKey(key) && !converting.containsKey(key)) pyramid.missed(key);
    }

    void restore(Section page, boolean changed) {
        long key = page.key();
        if (changed) {
            discard(key);
            LodServer.refreshParent(this, key);
        } else {
            if (LodClipmap.level(key) == 0
                    && page.minimum() == LodQuality.GENERATED
                    && live(new ChunkPos(SectionPos.x(key), SectionPos.z(key))) != null) {
                revisit(key);
                return;
            }
            hits++;
        }
        install(page);
    }

    private void install(Section page) {
        long key = page.key();
        remember(page);
        var old = cache.putAndMoveToLast(key, page);
        if (old != null) bytes -= cost(old);
        bytes += cost(page);
        while (bytes > CACHE_BYTES || cache.size() > 131072) bytes -= cost(cache.removeFirst());
    }

    private static long cost(Section section) {
        return 224L
                + section.encodedSize()
                + 4L * (section.palette().length + section.biomes().length);
    }

    void revisit(long key) {
        if (!dirty.add(key)) return;
        discard(key);
        pyramid.invalidate(key);
    }

    // For the first overlap ring, refine from existing saves without charging generation slots.
    void refine(Section parent, LongPredicate requested) {
        long key = parent.key();
        if (LodClipmap.level(key) != 1 || parent.minimum() == LodQuality.AUTHORITATIVE) return;
        int y = LodClipmap.y(key, 0) * 2;
        for (int i = 0; i < 8; i++) {
            if (y + (i >> 2) >= sectionCount
                    || ((parent.quality() >> (i * 2)) & 3) == LodQuality.AUTHORITATIVE.ordinal())
                continue;
            long child =
                    LodClipmap.key(
                            0,
                            2 * SectionPos.x(key) + (i & 1),
                            y + (i >> 2),
                            2 * SectionPos.z(key) + ((i >> 1) & 1),
                            height.getMinSectionY());
            // The viewer already streams these L0 pages itself. A save-only
            // conversion must not win that race and turn a miss into a relight.
            if (requested.test(child) || cache.containsKey(child)) continue;
            long column = ChunkPos.pack(SectionPos.x(child), SectionPos.z(child));
            refine.computeIfAbsent(column, (long ignored) -> new BitSet()).set(y + (i >> 2));
            if (refine.size() > 8192) refine.removeFirst();
        }
    }

    private static final class Job {
        final ChunkPos pos;
        final boolean live, generating, background;
        CompletableFuture<@Nullable Terrain> work;
        volatile boolean invalid;

        Job(ChunkPos pos, boolean live, boolean generating, boolean background) {
            this.background = background;
            this.pos = pos;
            this.live = live;
            this.generating = generating;
        }
    }

    int generating() {
        return generation.size();
    }

    int pendingTiles() {
        return generator.pendingTiles();
    }

    int foreground() {
        int count = 0;
        for (var job : generation) if (!job.background) count++;
        return count;
    }

    // A null future is backpressure. A null result needs an independently budgeted relight.
    @Nullable CompletableFuture<@Nullable Section> request(
            long key, boolean generate, boolean allowStart, boolean background) {
        int level = LodClipmap.level(key);
        var data = cache.getAndMoveToLast(key);
        boolean refinePage = level > 0 && generate;
        if (data != null && (!refinePage || data.minimum() != LodQuality.PREVIEW)) {
            hits++;
            return CompletableFuture.completedFuture(data);
        }
        var ready = converting.get(key);
        if (ready != null) return ready;
        if ((data == null && !pyramid.missed(key)) || pyramid.busy() || converting.size() >= 4096)
            return null;
        if (level > 0) {
            if (coarseJobs >= PAGE_WINDOW) return null;
            coarseJobs++;
            ready =
                    CompletableFuture.supplyAsync(
                            () -> volume.generate(key, data, !refinePage),
                            refinePage ? BACKGROUND : COARSE);
        } else {
            // Keep disk probes independent of the native generation window.
            if (!generate && converting.size() - coarseJobs >= PAGE_WINDOW * 2) return null;
            var pos = new ChunkPos(SectionPos.x(key), SectionPos.z(key));
            int y = SectionPos.y(key) - height.getMinSectionY();
            var raw = source(pos, generate, allowStart, background);
            if (raw == null) return null;
            // L1 stays visible on a miss. Only a lit real chunk may supply L0.
            ready =
                    raw.thenApplyAsync(
                            t -> {
                                if (t == null || t.light == null) return null;
                                var quality =
                                        t.generated
                                                ? LodQuality.GENERATED
                                                : LodQuality.AUTHORITATIVE;
                                var page =
                                        LodSection.fromSnapshot(
                                                        t.blocks,
                                                        y,
                                                        palettes,
                                                        t.light.pack(y, hasSky(pos), region, pos))
                                                .wire(key, quality.uniform());
                                page.contentHash();
                                return page;
                            },
                            background ? COARSE : CPU);
        }
        converting.put(key, ready);
        return ready;
    }

    @Nullable CompletableFuture<@Nullable Section> prepare(
            long key, boolean slot, boolean background) {
        if (LodClipmap.level(key) > 0) return request(key, true, true, background);
        long column = ChunkPos.pack(SectionPos.x(key), SectionPos.z(key));
        var old = snapshots.get(column);
        boolean relight = old != null && (old.resultNow() == null || old.resultNow().light == null);
        return request(key, relight, !relight || slot, background);
    }

    /** Rebuild edits even when vanilla or a local capture currently covers the section. */
    void maintain(int slots, boolean nativeStage) {
        int before = generating();
        for (int i = 0, n = Math.min(128, dirty.size()); i < n; i++) {
            long key = dirty.removeFirstLong();
            var work = prepare(key, generating() - before < slots, false);
            if (work == null
                    || !work.isDone()
                    || work.isCompletedExceptionally()
                    || work.resultNow() == null) dirty.add(key);
        }
        if (nativeStage) refineSaved();
        pyramid.flush(false);
    }

    private void refineSaved() {
        // Keep the requested Y mask until each saved column has actually been examined.
        // A fixed list of individual sections used to drop the tail on tall worlds.
        int budget = 256;
        for (int i = 0, n = Math.min(32, refine.size()); i < n && budget > 0; i++) {
            long column = refine.firstLongKey();
            var ys = refine.removeFirst();
            for (int y = ys.nextSetBit(0); y >= 0 && budget > 0; y = ys.nextSetBit(y + 1)) {
                long key =
                        SectionPos.asLong(
                                ChunkPos.getX(column),
                                height.getMinSectionY() + y,
                                ChunkPos.getZ(column));
                if (request(key, false, true, false) != null) ys.clear(y);
                budget--;
            }
            if (!ys.isEmpty()) refine.put(column, ys);
        }
    }

    /** Requests for different heights and viewers join one immutable vanilla snapshot. */
    private @Nullable CompletableFuture<@Nullable Terrain> source(
            ChunkPos pos, boolean generate, boolean allowStart, boolean background) {
        long key = pos.pack();
        Job running = pending.get(key);
        if (running != null) return running.work;
        var snapshot = snapshots.getAndMoveToLast(key);
        if (snapshot != null) {
            var raw = snapshot.resultNow();
            if (!generate || (raw != null && raw.light != null)) return snapshot;
        }
        if (!allowStart || (!generate && reads >= MAX_READS)) return null;
        // While terrain is in flight, leave slots available for other tiles.
        if (generate && background && generator.pending(pos)) return null;
        var chunk = live(pos);
        var job = new Job(pos, chunk != null, generate, background);
        pending.put(key, job);
        if (!generate) reads++;
        try {
            if (generate) {
                job.work = relight(job);
                generation.add(job);
            } else if (chunk != null) {
                if (!chunk.isLightCorrect()) job.work = CompletableFuture.completedFuture(null);
                else {
                    var light =
                            LodLightLayers.capture(
                                    level.getChunkSource().getLightEngine(), pos, height);
                    var blocks = snapshot(chunk);
                    job.work =
                            CompletableFuture.supplyAsync(
                                    () ->
                                            light.complete(blocks, hasSky(pos), false)
                                                    ? new Terrain(blocks, light, false)
                                                    : null,
                                    MiaExecutors.executor(
                                            MiaExecutors.Priority.REAL_CHUNK_CAPTURE));
                }
            } else job.work = disk(pos);
        } catch (RuntimeException failure) {
            job.work = CompletableFuture.failedFuture(failure);
        }
        return job.work;
    }

    private record Terrain(
            LevelChunkSection[] blocks, @Nullable LodLightLayers light, boolean generated) {}

    private boolean hasSky(ChunkPos pos) {
        return sky && (region == null || region.intersectsChunk(pos.x(), pos.z()));
    }

    private CompletableFuture<@Nullable Terrain> disk(ChunkPos pos) {
        var known = terrain.get(pos.pack());
        // Keep unfinished worldgen out of the read queue; relight will join it in its own slot.
        if (known != null && !known.isCompletedExceptionally())
            return known.isDone() ? known : CompletableFuture.completedFuture(null);
        return storage.read(pos)
                .thenApplyAsync(
                        tag -> readSaved(pos, tag.orElse(null), height, palettes, hasSky(pos)),
                        CPU);
    }

    // Reserve the whole read/generate chain before starting the next neighbor. Ordinary disk
    // probes (mostly misses) must never evict an adjacent column's lighting neighborhood.
    private CompletableFuture<Terrain> neighbor(ChunkPos pos, Job job) {
        var center = job.pos;
        var live = live(pos);
        if (live != null)
            return CompletableFuture.completedFuture(new Terrain(snapshot(live), null, false));
        long key = pos.pack();
        var old = terrain.get(key);
        if (old != null && !old.isCompletedExceptionally()) return old;
        if (terrain.size() >= 256) {
            var entries = terrain.values().iterator();
            while (entries.hasNext())
                if (entries.next().isDone()) {
                    entries.remove();
                    break;
                }
        }
        // Join ordinary reads too. A completed miss reserves generation without rereading the file.
        var readJob = pending.get(key);
        var read =
                readJob != null && !readJob.generating
                        ? readJob.work
                        : snapshots.getAndMoveToLast(key);
        if (read == null) read = disk(pos);
        var shared =
                read.thenComposeAsync(
                        saved -> {
                            if (closed) throw new CancellationException();
                            if (saved != null) return CompletableFuture.completedFuture(saved);
                            return generator
                                    .generate(pos, center, job.background ? COARSE : CPU)
                                    .thenApply(blocks -> new Terrain(blocks, null, true));
                        },
                        level.getServer());
        // A lighting border lacks decorations from the next tile. Only cache tile interiors
        // as future origins. The generator still shares the border inside its own tile.
        if ((pos.x() >> 2) == (center.x() >> 2) && (pos.z() >> 2) == (center.z() >> 2))
            terrain.put(key, shared);
        return shared;
    }

    private CompletableFuture<Terrain> relight(Job job) {
        var blocks = new LevelChunkSection[9][];
        var origin = neighbor(job.pos, job);
        var ready = new CompletableFuture<?>[9];
        for (int i = 0; i < 9; i++) {
            int index = i;
            var pos = new ChunkPos(job.pos.x() + i % 3 - 1, job.pos.z() + i / 3 - 1);
            ready[i] =
                    (index == 4 ? origin : neighbor(pos, job))
                            .thenAccept(
                                    t -> {
                                        blocks[index] = t.blocks;
                                    });
        }
        return CompletableFuture.allOf(ready)
                .thenApplyAsync(
                        _ -> {
                            if (job.invalid) throw new CancellationException();
                            var light =
                                    new LodLighting(job.pos, height, region)
                                            .calculate(blocks, palettes, sky);
                            return new Terrain(blocks[4], light, origin.resultNow().generated);
                        },
                        job.background ? COARSE : CPU);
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
        if (!status.isOrAfter(ChunkStatus.FEATURES)) return null;
        int minSection = height.getMinSectionY(), sectionCount = height.getSectionsCount();
        var blocks = new LevelChunkSection[sectionCount];
        var light =
                status.isOrAfter(ChunkStatus.LIGHT) && tag.getBooleanOr("isLightOn", false)
                        ? new LodLightLayers(sectionCount)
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

    private LevelChunkSection[] snapshot(ChunkAccess chunk) {
        var blocks = new LevelChunkSection[sectionCount];
        for (int i = 0; i < sectionCount; i++) {
            var section = chunk.getSection(i);
            if (!section.hasOnlyAir()) blocks[i] = section.copy();
        }
        return blocks;
    }

    boolean invalidateNeighbor(long key) {
        var job = pending.get(key);
        if (!relit.contains(key) && (job == null || !job.generating)) return false;
        invalidate(key, 0, -1);
        return true;
    }

    void invalidate(long key, int first, int last) {
        terrain.remove(key);
        snapshots.remove(key);
        var job = pending.remove(key);
        if (job != null) {
            job.invalid = true;
            if (!job.generating) reads--;
        }
        int x = ChunkPos.getX(key), z = ChunkPos.getZ(key);
        if (last < 0) relit.remove(key);
        int end = last < 0 ? sectionCount : Math.min(last + 1, sectionCount);
        for (int i = first; i < end; i++) {
            long section = SectionPos.asLong(x, height.getMinSectionY() + i, z);
            discard(section);
            pyramid.invalidate(section);
            dirty.add(section);
        }
    }

    /** Only the server thread publishes worker results. Invalidation unlinks stale futures first. */
    void tick() {
        pyramid.drain();
        generation.removeIf(job -> job.work.isDone());
        for (var it = pending.values().iterator(); it.hasNext(); ) {
            var job = it.next();
            if (!job.work.isDone()) continue;
            it.remove();
            if (!job.generating) reads--;
            if (job.work.isCompletedExceptionally()) {
                failed(job.pos, job.work.exceptionNow());
                continue;
            }
            snapshots.putAndMoveToLast(job.pos.pack(), job.work);
            if (snapshots.size() > 512) snapshots.removeFirst();
            var raw = job.work.resultNow();
            if (raw == null || raw.light == null) continue;
            if (job.live) loaded++;
            else if (raw.generated && !job.generating) hits++; // Already lit tile snapshot.
            else if (raw.generated) generated++;
            else saved++;
            if (job.generating) {
                relit.addAndMoveToLast(job.pos.pack());
                if (relit.size() > 16384) relit.removeFirstLong();
                if (!job.live)
                    terrain.replace(job.pos.pack(), CompletableFuture.completedFuture(raw));
            }
        }
        for (var it = converting.long2ObjectEntrySet().fastIterator(); it.hasNext(); ) {
            var entry = it.next();
            var future = entry.getValue();
            if (!future.isDone()) continue;
            long key = entry.getLongKey();
            it.remove();
            int level = LodClipmap.level(key);
            if (level > 0) coarseJobs--;
            if (future.isCompletedExceptionally()) {
                if (level > 0 && !future.isCancelled())
                    failed(
                            new ChunkPos(SectionPos.x(key), SectionPos.z(key)),
                            future.exceptionNow());
                continue;
            }
            var section = future.resultNow();
            if (section == null) continue;
            install(section);
            dirty.remove(key);
            // Standalone previews are disposable. Mixed parents are written by fold().
            if (section.minimum() != LodQuality.PREVIEW) pyramid.stage(section);
        }
    }

    private void failed(ChunkPos pos, Throwable failure) {
        failures++;
        if (failures <= 3 || failures % 100 == 0)
            LOGGER.warn("LOD request failed for {} in {}", pos, storage.storageInfo(), failure);
    }

    private void discard(long key) {
        summaries.remove(key);
        var job = converting.remove(key);
        if (job != null && LodClipmap.level(key) > 0) {
            job.cancel(false);
            coarseJobs--;
        }
        var old = cache.remove(key);
        if (old != null) bytes -= cost(old);
    }

    void close() {
        closed = true;
        pending.values().forEach(job -> job.invalid = true);
        pending.clear();
        converting.clear();
        snapshots.clear();
        terrain.clear();
        generation.clear();
        relit.clear();
        cache.clear();
        summaries.clear();
        dirty.clear();
        refine.clear();
        pyramid.close();
        bytes = 0;
    }
}
