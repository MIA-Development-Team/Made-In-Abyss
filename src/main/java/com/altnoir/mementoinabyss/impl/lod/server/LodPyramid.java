package com.altnoir.mementoinabyss.impl.lod.server;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import com.altnoir.mementoinabyss.impl.lod.LodDatabase;
import com.altnoir.mementoinabyss.impl.lod.LodQuality;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload.Section;
import com.mojang.serialization.JsonOps;
import it.unimi.dsi.fastutil.longs.*;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.storage.LevelResource;

/** Serializes reads, native changes and all their ancestors in the same SQLite transaction.
 * Only immutable pages cross the thread boundary. The server owns the staging collections. */
final class LodPyramid {
    private final LodDatabase db;
    private final LodVolume volume;
    private final int min;
    // Nonzero values are client digests. Zero requests a full read.
    private final Long2LongLinkedOpenHashMap queued = new Long2LongLinkedOpenHashMap();
    private final LongOpenHashSet reading = new LongOpenHashSet();
    private final LongLinkedOpenHashSet missing = new LongLinkedOpenHashSet();
    private final Long2ObjectOpenHashMap<Section> writes = new Long2ObjectOpenHashMap<>();
    private final LongOpenHashSet invalidated = new LongOpenHashSet();
    private final Queue<Runnable> completed = new ConcurrentLinkedQueue<>();
    private final LodBackend owner;
    private int batches;

    LodPyramid(ServerLevel level, UUID world, LodVolume volume, LodBackend owner) {
        this.volume = volume;
        this.owner = owner;
        min = level.getMinSectionY();
        var server = level.getServer();
        var generator = level.getChunkSource().getGenerator();
        var config = MementoInAbyss.CONFIGS.worldGenSection;
        var settings =
                ChunkGenerator.CODEC
                        .encodeStart(
                                level.registryAccess().createSerializationContext(JsonOps.INSTANCE),
                                generator)
                        .result()
                        .map(Object::toString)
                        .orElse(generator.getClass().getName());
        String namespace =
                level.getSeed()
                        + "/"
                        + server.getWorldGenSettings().options().generateStructures()
                        + "/"
                        + config.abyssRadius.get()
                        + "/"
                        + config.overworldAbyssEnabled.get()
                        + "/"
                        + config.abyssOuterSlope.get()
                        + "/"
                        + config.abyssSlopeBand.get()
                        + "/"
                        + settings;
        db =
                new LodDatabase(
                        server.getWorldPath(LevelResource.ROOT).resolve("data/mementoinabyss/lod"),
                        namespace,
                        world,
                        level.registryAccess(),
                        level.dimension().toString(),
                        level.getMinY(),
                        level.getHeight(),
                        false);
        db.getIo()
                .execute(
                        () -> {
                            try {
                                var keys = db.unfinished();
                                db.commit();
                                completed.add(
                                        () -> {
                                            for (long key : keys) owner.revisit(key);
                                        });
                            } catch (SQLException failure) {
                                db.disable(failure);
                            }
                        });
    }

    // True when a miss is known. The cache handshake and these reads run concurrently.
    boolean missed(long key) {
        return missed(key, 0);
    }

    boolean missed(long key, long hash) {
        if (missing.contains(key) || db.isDisabled()) return true;
        if (!reading.contains(key) && queued.size() < 8192) queued.putIfAbsent(key, hash);
        return false;
    }

    void invalidate(long key) {
        invalidated.add(key);
        writes.remove(key);
        queued.remove(key);
        reading.remove(key);
        missing.add(key);
    }

    void stage(Section page) {
        long key = page.key();
        writes.put(key, page);
        queued.remove(key);
        reading.remove(key);
        missing.remove(key);
    }

    boolean busy() {
        return batches >= 4;
    }

    boolean failed() {
        return db.isDisabled();
    }

    CompletableFuture<Void> checkpoint() {
        flush(false);
        return CompletableFuture.runAsync(() -> {}, db.getIo());
    }

    void drain() {
        for (Runnable next; (next = completed.poll()) != null; ) next.run();
        while (missing.size() > 131072) missing.removeFirstLong();
    }

    void flush(boolean closing) {
        if (!closing && busy()) return;
        int count = closing ? 0 : Math.min(queued.size(), 1024);
        if (count == 0 && writes.isEmpty() && invalidated.isEmpty()) return;
        var reads = new Long2LongOpenHashMap(count);
        for (int i = 0; i < count; i++) {
            long key = queued.firstLongKey();
            reads.put(key, queued.removeFirstLong());
            reading.add(key);
        }
        var pages = new ArrayList<>(writes.values());
        var dirty = invalidated.toLongArray();
        writes.clear();
        invalidated.clear();
        batches++;
        db.getIo().execute(() -> transact(reads, dirty, pages));
    }

    private void transact(Long2LongOpenHashMap reads, long[] dirty, List<Section> pages) {
        var loaded = new Long2ObjectOpenHashMap<Section>();
        var changed = new ArrayList<Section>();
        try {
            for (var check : reads.long2LongEntrySet()) {
                long key = check.getLongKey(), hash = check.getLongValue();
                if (hash != 0 && db.hash(key) == hash) continue;
                check.setValue(0L);
                var page = db.load(key);
                if (page != null) loaded.put(key, page);
            }
            db.dirty(dirty, true);
            update(pages, changed);
            db.commit();
        } catch (Exception failure) {
            changed.clear();
            db.disable(failure);
        } finally {
            completed.add(() -> publish(reads, loaded, changed));
        }
    }

    private void publish(
            Long2LongOpenHashMap reads,
            Long2ObjectOpenHashMap<Section> loaded,
            List<Section> changed) {
        batches--;
        for (var check : reads.long2LongEntrySet()) {
            long key = check.getLongKey();
            if (!reading.remove(key)) continue; // superseded by an edit
            if (check.getLongValue() != 0 && !db.isDisabled()) {
                owner.remember(key, check.getLongValue());
                continue;
            }
            var page = loaded.get(key);
            if (page == null) missing.add(key);
            else owner.restore(page, false);
        }
        for (var page : changed) {
            missing.remove(page.key());
            owner.restore(page, true);
        }
    }

    private void update(List<Section> pages, List<Section> changed) throws SQLException {
        var parents = new Long2ObjectOpenHashMap<Section[]>();
        var clean = new LongArrayList();
        for (var page : pages) {
            long key = page.key();
            var old = db.load(key);
            if (LodClipmap.level(key) > 0) {
                // A real child may arrive while a worker refines this page.
                // Reconcile against the committed octants in the same transaction.
                var merged = old == null ? page : LodVolume.upgrade(old, page);
                if (old == null || old.contentHash() != merged.contentHash()) db.put(merged);
                if (merged.contentHash() != page.contentHash()) changed.add(merged);
                continue;
            }
            clean.add(key);
            if (old != null && old.contentHash() == page.contentHash()) continue;
            if (old != null && old.minimum().compareTo(page.minimum()) > 0) {
                changed.add(old);
                continue;
            }
            db.put(page);
            // Predictions are sampled directly at each scale. Fold only real changes.
            if (page.minimum() != LodQuality.PREDICTED) fold(parents, page);
        }
        db.dirty(clean.toLongArray(), false);
        while (!parents.isEmpty()) {
            var next = new Long2ObjectOpenHashMap<Section[]>();
            for (var entry : parents.long2ObjectEntrySet()) {
                long key = entry.getLongKey();
                var old = db.load(key);
                var parent = volume.fold(key, old, entry.getValue());
                if (old != null && old.contentHash() == parent.contentHash()) continue;
                db.put(parent);
                changed.add(parent);
                fold(next, parent);
            }
            parents = next;
        }
    }

    private void fold(Long2ObjectOpenHashMap<Section[]> parents, Section child) {
        long key = child.key();
        if (LodClipmap.level(key) + 1 >= LodClipmap.LEVELS) return;
        int octant =
                (SectionPos.x(key) & 1)
                        | ((SectionPos.z(key) & 1) << 1)
                        | ((LodClipmap.y(key, min) & 1) << 2);
        parents.computeIfAbsent(LodClipmap.parent(key, min), (long ignored) -> new Section[8])[
                        octant] =
                child;
    }

    void close() {
        flush(true);
        db.close();
    }
}
