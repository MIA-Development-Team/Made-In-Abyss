package com.altnoir.mementoinabyss.impl.lod.server;

import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import com.altnoir.mementoinabyss.impl.lod.LodQuality;
import com.altnoir.mementoinabyss.impl.lod.LodView;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload.Section;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;

/** Constant-space square spiral. First establish a coarse view, then fill native 4x4 tiles. */
final class LodPregen {
    final LodBackend backend;
    private final ServerLevel source;
    private final int cx, cz, radius, minX, minZ, maxX, maxZ;
    // Manual pregen covers every height. Automatic jobs only descend predicted octants
    // of the requested vertical stack. Each native tile can finish independently.
    private final int parentLevel;
    private final int[] predicted;
    final long root;
    private final ArrayList<Long2ObjectLinkedOpenHashMap<CompletableFuture<@Nullable Section>>>
            pending = new ArrayList<>();
    private int scale, x, z, dx = 1, dz, done, total, queued;
    private @Nullable CompletableFuture<Void> checkpoint;

    LodPregen(ServerLevel source, LodBackend backend, ChunkPos center, int radius) {
        this.backend = backend;
        this.source = source;
        this.cx = center.x();
        this.cz = center.z();
        this.radius = radius;
        minX = cx - radius;
        maxX = cx + radius;
        minZ = cz - radius;
        maxZ = cz + radius;
        parentLevel = 0;
        predicted = new int[0];
        root = 0;
        int level = 1;
        while (level + 1 < LodClipmap.LEVELS && (16 << level) < radius) level++;
        reset(level);
    }

    LodPregen(LodBackend backend, LodView view, long key) {
        this.backend = backend;
        source = backend.sourceLevel();
        root = key;
        parentLevel = LodClipmap.level(key);
        int size = 1 << parentLevel;
        minX = SectionPos.x(key) * size;
        minZ = SectionPos.z(key) * size;
        maxX = minX + size - 1;
        maxZ = minZ + size - 1;
        cx = Math.clamp((int) Math.floor(view.x() / 16), minX, maxX);
        cz = Math.clamp((int) Math.floor(view.z() / 16), minZ, maxZ);
        radius = size / 2;
        predicted = new int[Math.ceilDiv(source.getSectionsCount(), size)];
        reset(0);
    }

    void include(int y, int quality) {
        for (int i = 0; i < 8; i++)
            if (((quality >> (2 * i)) & 3) == LodQuality.PREDICTED.ordinal())
                predicted[y] |= 1 << i;
    }

    private boolean needed(int x, int y, int z) {
        if (parentLevel == 0) return true;
        int shift = parentLevel - 1;
        int octant = ((x >> shift) & 1) | (((z >> shift) & 1) << 1) | (((y >> shift) & 1) << 2);
        return (predicted[y >> parentLevel] & (1 << octant)) != 0;
    }

    private void reset(int level) {
        scale = level;
        x = z = dz = done = queued = 0;
        dx = 1;
        int shift = level == 0 ? 2 : level;
        total = ((maxX >> shift) - (minX >> shift) + 1) * ((maxZ >> shift) - (minZ >> shift) + 1);
    }

    boolean complete() {
        return scale == 0 && done == total && checkpoint == null;
    }

    String status() {
        String phase =
                checkpoint != null ? "committing" : scale == 0 ? "native" : "prediction L" + scale;
        return "%s (%d, %d) r=%d chunks, %s %d/%d tiles"
                .formatted(source.dimension().identifier(), cx, cz, radius, phase, done, total);
    }

    int remainingTiles() {
        return Math.max(1, total - done);
    }

    private void next() {
        int shift = scale == 0 ? 2 : scale;
        int size = 1 << shift;
        int ax = ((cx >> shift) + x) << shift, az = ((cz >> shift) + z) << shift;
        if (x == z && x != 0 || x < 0 && x == -z || x > 0 && x == 1 - z) {
            int t = dx;
            dx = -dz;
            dz = t;
        }
        x += dx;
        z += dz;
        if (ax > maxX || az > maxZ || ax + size <= minX || az + size <= minZ) return;
        queued++;
        var batch = new Long2ObjectLinkedOpenHashMap<CompletableFuture<@Nullable Section>>();
        int count = Math.ceilDiv(source.getSectionsCount(), 1 << scale);
        for (int bx = ax; bx < ax + size; bx += 1 << scale)
            for (int bz = az; bz < az + size; bz += 1 << scale) {
                if (scale == 0 && (bx < minX || bx > maxX || bz < minZ || bz > maxZ)) continue;
                if (bx < -1875000 || bx >= 1875000 || bz < -1875000 || bz >= 1875000) continue;
                for (int y = 0; y < count; y++) {
                    if (!needed(bx, y, bz)) continue;
                    long key =
                            LodClipmap.key(
                                    scale, bx >> scale, y, bz >> scale, source.getMinSectionY());
                    backend.prefetch(key);
                    batch.put(key, null);
                }
            }
        if (batch.isEmpty()) done++;
        else pending.add(batch);
    }

    // The manual command waits for the final parent transaction before reporting completion.
    @Nullable String tick(int slots, int window) {
        if (backend.pyramid.failed()) return "Storage failure, see server log";
        if (checkpoint != null) {
            if (!checkpoint.isDone()) return null;
            checkpoint = null;
            return "Completed " + status();
        }
        if (backend.pyramid.busy()) return null;
        if (done == total) {
            if (scale == 0) {
                // Automatic updates use the normal batched commit. Only the manual
                // command needs a durable completion notification.
                if (parentLevel != 0) return "Completed";
                checkpoint = backend.pyramid.checkpoint();
                return null;
            }
            reset(0);
        }
        // Bound the spiral walk over already complete octants. Prediction tiles
        // are small and can share a single database round trip.
        int width = scale == 0 ? window : 128;
        for (int walked = 0; queued < total && pending.size() < width && walked < 128; walked++)
            next();
        int left = pending.size();
        int limit = backend.generating() + slots;
        for (var batches = pending.iterator(); batches.hasNext(); ) {
            var batch = batches.next();
            // Share the available column relights between tiles. A slow tile
            // cannot consume the whole window or hold up ready neighbours.
            int running = backend.generating();
            int target = running + Math.ceilDiv(limit - running, left--);
            for (var it = batch.long2ObjectEntrySet().fastIterator(); it.hasNext(); ) {
                var entry = it.next();
                var work = entry.getValue();
                if (work == null) {
                    work = backend.prepare(entry.getLongKey(), backend.generating() < target, true);
                    entry.setValue(work);
                }
                if (work == null || !work.isDone()) continue;
                if (work.isCompletedExceptionally()) {
                    if (!work.isCancelled())
                        return "Generation failed at " + entry.getLongKey() + ", see server log";
                    entry.setValue(null);
                } else if (work.resultNow() == null || !backend.published(work.resultNow()))
                    entry.setValue(null);
                else it.remove();
            }
            if (batch.isEmpty()) {
                batches.remove();
                done++;
            }
        }
        return null;
    }
}
