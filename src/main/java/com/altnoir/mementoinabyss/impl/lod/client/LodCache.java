package com.altnoir.mementoinabyss.impl.lod.client;

import com.altnoir.mementoinabyss.impl.lod.LodDatabase;
import com.altnoir.mementoinabyss.impl.lod.LodLink;
import com.altnoir.mementoinabyss.impl.lod.LodPlanner;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload.Section;
import com.altnoir.mementoinabyss.impl.lod.network.LodCachePayload;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import lombok.AccessLevel;
import lombok.Getter;
import net.minecraft.client.Minecraft;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.biome.Biome;
import net.neoforged.neoforge.client.network.ClientPacketDistributor;
import org.jspecify.annotations.Nullable;

/** One ordered worker per source. The render thread owns tickets and GPU residency.
 * A probe can join a speculative read or an update without waiting for GPU installation. */
final class LodCache implements AutoCloseable {
    private static final int MAX_PENDING = 2048;
    final LodPlanner planner;
    private final LodDatabase db;
    private final Registry<Biome> biomes;
    private final int minSection, count;
    private final Long2ObjectOpenHashMap<Load> pending = new Long2ObjectOpenHashMap<>();
    private final Queue<Load> ready = new ConcurrentLinkedQueue<>();
    private final Queue<Load> misses = new ConcurrentLinkedQueue<>();
    private final Queue<LodCachePayload.Reply> replies = new ConcurrentLinkedQueue<>();
    @Getter(AccessLevel.PACKAGE)
    private volatile long hits, reads;

    @Getter(AccessLevel.PACKAGE)
    private int outstanding;

    private boolean writesPending;
    private volatile boolean closed;

    private static final class Load {
        final long key;
        @Nullable LodBrickPage page;

        Load(long key) {
            this.key = key;
        }
    }

    LodCache(LodLink link, UUID world, Minecraft client) {
        planner = new LodPlanner(link);
        var server = client.getCurrentServer();
        String address = server == null ? "local" : "remote/" + server.ip;
        var registries = Objects.requireNonNull(client.level).registryAccess();
        biomes = registries.lookupOrThrow(Registries.BIOME);
        minSection = link.sourceHeight().minY() >> 4;
        count = link.sourceHeight().height() >> 4;
        Path root = client.gameDirectory.toPath().resolve("cache/mementoinabyss/lod");
        db =
                new LodDatabase(
                        root,
                        address,
                        world,
                        registries,
                        link.source().toString(),
                        link.sourceHeight().minY(),
                        link.sourceHeight().height(),
                        true);
    }

    boolean full() {
        return outstanding >= MAX_PENDING;
    }

    boolean canPrefetch() {
        return !db.isDisabled() && outstanding < MAX_PENDING / 2;
    }

    private Load reserve(long key) {
        var load = new Load(key);
        pending.put(key, load);
        outstanding++;
        return load;
    }

    void cancel(long key) {
        pending.remove(key);
    }

    void prefetch(LongArrayList keys) {
        var loads = new Load[keys.size()];
        for (int i = 0; i < loads.length; i++) loads[i] = reserve(keys.getLong(i));
        db.getIo()
                .execute(
                        () -> {
                            for (var load : loads) {
                                if (closed) return;
                                read(load);
                            }
                            commit();
                        });
    }

    boolean check(LodCachePayload batch, @Nullable LodBrickMap bricks, Long2LongMap published) {
        // A full staging queue only blocks NEW reads. Resident or in-flight
        // hashes can still be acknowledged while the renderer is under pressure.
        if (full() && !db.isDisabled()) {
            for (var request : batch.requests()) {
                long key = request.key();
                if (published.get(key) == batch.id()
                        && !pending.containsKey(key)
                        && (bricks == null || !bricks.hasSection(key))) return false;
            }
        }
        int n = batch.requests().size();
        var hashes = new long[n];
        var waiting = new Load[n];
        var requested = new Load[n];
        int size = 0;
        boolean async = false;
        for (int i = 0; i < n; i++) {
            long key = batch.requests().get(i).key();
            if (published.get(key) != batch.id()) continue;
            var load = pending.get(key);
            if (load == null) {
                if (bricks != null) hashes[i] = bricks.residentHash(key);
                if (hashes[i] != 0 || db.isDisabled()) continue;
                requested[size++] = load = reserve(key);
            }
            waiting[i] = load;
            async = true;
        }
        if (!async) {
            reply(batch, hashes);
            return true;
        }
        // Earlier jobs on this connection have populated all joined tickets by now.
        int count = size;
        db.getIo()
                .execute(
                        () -> {
                            if (closed) return;
                            for (int i = 0; i < count; i++) read(requested[i]);
                            for (int i = 0; i < n; i++) {
                                var load = waiting[i];
                                if (load != null && load.page != null) hashes[i] = load.page.hash;
                            }
                            reply(batch, hashes);
                            if (count > 0) commit();
                        });
        return true;
    }

    private void reply(LodCachePayload batch, long[] hashes) {
        replies.add(new LodCachePayload.Reply(batch.linkId(), batch.epoch(), batch.id(), hashes));
    }

    void confirm(LodRenderContext context) {
        for (var reply = replies.poll(); reply != null; reply = replies.poll())
            ClientPacketDistributor.sendToServer(reply);
        // A cold scan can miss hundreds of pages at once. Retire the tickets
        // without spending any of the installation slots on empty results.
        for (var miss = misses.poll(); miss != null; miss = misses.poll()) {
            if (finish(miss)) context.missed(miss.key);
        }
    }

    private void read(Load load) {
        try {
            reads++;
            var page =
                    db.load(
                            load.key,
                            (buf, hash) -> {
                                var decoded = LodBrickPage.read(buf, load.key, hash);
                                decoded.tint(biomes);
                                return decoded;
                            });
            if (page != null) {
                hits++;
                load.page = page;
            }
        } catch (SQLException failure) {
            db.disable(failure);
        }
        if (load.page == null) misses.add(load);
        else ready.add(load);
    }

    // A newer server edit or a fresh native capture replaces an outstanding disk read.
    // Serialize the palette-relative page before the render thread remaps it in place.
    void store(List<Section> sections) {
        if (sections.isEmpty()) return;
        writesPending = true;
        var loads = new Load[sections.size()];
        for (int i = 0; i < loads.length; i++) loads[i] = reserve(sections.get(i).key());
        db.getIo()
                .execute(
                        () -> {
                            for (int i = 0; i < loads.length; i++) {
                                var page = LodBrickPage.prepare(sections.get(i), minSection, count);
                                try {
                                    db.put(page.key, page.hash, page::write);
                                } catch (SQLException | RuntimeException failure) {
                                    db.disable(failure);
                                }
                                if (!closed) {
                                    page.tint(biomes);
                                    loads[i].page = page;
                                    ready.add(loads[i]);
                                }
                            }
                        });
    }

    // Several wire batches can arrive in a frame. Queue one commit behind
    // their writes so the packet size does not determine the transaction size.
    void flush() {
        if (!writesPending) return;
        writesPending = false;
        db.getIo().execute(this::commit);
    }

    private void commit() {
        try {
            db.commit();
        } catch (SQLException failure) {
            db.disable(failure);
        }
    }

    private boolean finish(Load load) {
        outstanding--;
        return pending.remove(load.key, load);
    }

    boolean publish(LodRenderContext context) {
        for (var load = ready.poll(); load != null; load = ready.poll()) {
            if (!finish(load)) continue;
            context.publish(Objects.requireNonNull(load.page));
            return true;
        }
        return false;
    }

    @Override
    public void close() {
        closed = true;
        planner.close();
        flush();
        db.close();
    }
}
