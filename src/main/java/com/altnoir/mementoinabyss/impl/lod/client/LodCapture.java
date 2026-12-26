package com.altnoir.mementoinabyss.impl.lod.client;

import static com.altnoir.mementoinabyss.impl.lod.LodLink.CAPTURE_RADIUS;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.foundation.concurrent.MiaExecutors;
import com.altnoir.mementoinabyss.impl.lod.LodLightLayers;
import com.altnoir.mementoinabyss.impl.lod.LodSection;
import com.altnoir.mementoinabyss.impl.lod.LodView;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload.Section;
import com.altnoir.mementoinabyss.infrastructure.worldgen.lighting.RegionalSkyLight;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

/** Refresh nearby LOD from the client. Leaving this window does not evict the column. No worker touches a live chunk. */
final class LodCapture {
    private static final int MAX_JOBS = 6;
    private static final Executor CPU =
            MiaExecutors.executor(MiaExecutors.Priority.REAL_CHUNK_CAPTURE);
    // A vanilla snapshot can serve several requested heights. Only those heights are converted.
    private final Long2ObjectOpenHashMap<BitSet> captured = new Long2ObjectOpenHashMap<>();
    private final List<Job> jobs = new ArrayList<>();
    private int minSection;

    private record Job(LevelChunk chunk, BitSet owner, CompletableFuture<List<Section>> result) {}

    void invalidate(long key, int first, int last) {
        if (last < 0) {
            captured.remove(key);
            return;
        }
        var seen = captured.get(key);
        if (seen != null) seen.clear(first, last + 1);
    }

    void invalidateSection(long key) {
        var seen = captured.get(ChunkPos.pack(SectionPos.x(key), SectionPos.z(key)));
        if (seen != null) seen.clear(SectionPos.y(key) - minSection);
    }

    void invalidateAll() {
        captured.clear();
    }

    // Publish under the same frame budget as cache hits and network data.
    boolean publish(ClientLevel level, LodRenderContext context) {
        for (var it = jobs.iterator(); it.hasNext(); ) {
            var job = it.next();
            if (!job.result.isDone()) continue;
            it.remove();
            var pos = job.chunk.getPos();
            if (job.result.isCompletedExceptionally()) {
                captured.remove(pos.pack(), job.owner);
                MementoInAbyss.LOGGER.warn(
                        "Failed to capture native LOD sections {}", pos, job.result.exceptionNow());
                continue;
            }
            if (captured.get(pos.pack()) != job.owner
                    || level.getChunkSource().getChunk(pos.x(), pos.z(), false) != job.chunk)
                continue;
            context.captured(job.result.resultNow());
            return true;
        }
        return false;
    }

    void tick(ClientLevel level, LocalPlayer player, int radius) {
        var center = player.chunkPosition();
        var position = player.position();
        minSection = level.getMinSectionY();
        captured.keySet()
                .removeIf(
                        (long key) ->
                                Math.abs(ChunkPos.getX(key) - center.x()) > CAPTURE_RADIUS
                                        || Math.abs(ChunkPos.getZ(key) - center.z())
                                                > CAPTURE_RADIUS);
        for (int r = 0; r <= CAPTURE_RADIUS; r++) {
            for (int dx = -r; dx <= r; dx++)
                for (int dz = -r; dz <= r; dz++) {
                    if (jobs.size() >= MAX_JOBS) return;
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                    var chunk =
                            level.getChunkSource()
                                    .getChunk(center.x() + dx, center.z() + dz, false);
                    if (chunk == null) continue;
                    var pos = chunk.getPos();
                    long key = pos.pack();
                    if (!level.getLightEngine()
                            .lightOnInColumn(SectionPos.asLong(pos.x(), 0, pos.z()))) continue;
                    if (jobs.stream().anyMatch(job -> job.chunk == chunk)) continue;
                    var seen = captured.computeIfAbsent(key, unused -> new BitSet());
                    double x = pos.getMinBlockX(),
                            z = pos.getMinBlockZ(),
                            reach = radius + LodView.GUARD_BLOCKS;
                    double offsetX = Math.max(0, Math.abs(position.x - x - 8) - 8);
                    double offsetZ = Math.max(0, Math.abs(position.z - z - 8) - 8);
                    double remaining = reach * reach - offsetX * offsetX - offsetZ * offsetZ;
                    BitSet wanted = new BitSet();
                    for (int i = seen.nextClearBit(0);
                            i < level.getSectionsCount();
                            i = seen.nextClearBit(i + 1)) {
                        int y = (minSection + i) * 16;
                        double dy = Math.max(0, Math.abs(position.y - y - 8) - 8);
                        if (dy * dy <= remaining) wanted.set(i);
                    }
                    if (wanted.isEmpty()) continue;
                    seen.or(wanted);
                    jobs.add(snapshot(level, chunk, seen, wanted));
                }
        }
    }

    private static Job snapshot(ClientLevel level, LevelChunk chunk, BitSet owner, BitSet wanted) {
        int minSection = level.getMinSectionY();
        var pos = chunk.getPos();
        var region = RegionalSkyLight.resolve(level);
        boolean sky =
                level.dimensionType().hasSkyLight()
                        && (region == null || region.intersectsChunk(pos.x(), pos.z()));
        var palettes = level.palettedContainerFactory();
        var light = LodLightLayers.capture(level.getLightEngine(), pos, level);
        var blocks = new LevelChunkSection[level.getSectionsCount()];
        for (int i = 0; i < blocks.length; i++) {
            if (!wanted.get(i) && (i == 0 || !wanted.get(i - 1))) continue;
            var section = chunk.getSection(i);
            if (!section.hasOnlyAir()) blocks[i] = section.copy();
        }
        return new Job(
                chunk,
                owner,
                CompletableFuture.supplyAsync(
                        () -> {
                            var result = new ArrayList<Section>(wanted.cardinality());
                            for (int i = wanted.nextSetBit(0);
                                    i >= 0;
                                    i = wanted.nextSetBit(i + 1)) {
                                var data =
                                        LodSection.fromSnapshot(
                                                blocks,
                                                i,
                                                palettes,
                                                light.pack(i, sky, region, pos));
                                var wire =
                                        data.wire(
                                                SectionPos.asLong(
                                                        pos.x(), minSection + i, pos.z()));
                                wire.contentHash();
                                result.add(wire);
                            }
                            return result;
                        },
                        CPU));
    }
}
