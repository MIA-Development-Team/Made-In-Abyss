package com.altnoir.mementoinabyss.impl.lod.client;

import com.altnoir.mementoinabyss.impl.lod.LodDatabase;
import com.altnoir.mementoinabyss.impl.lod.LodLink;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload.Section;
import com.altnoir.mementoinabyss.impl.lod.network.LodCachePayload;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.Minecraft;
import net.neoforged.neoforge.client.network.ClientPacketDistributor;
import org.jspecify.annotations.Nullable;

/** One SQLite connection per link. Reads and writes share one worker and use a transaction per batch. */
final class LodCache implements AutoCloseable {
    private final LodDatabase db;
    private final AtomicInteger writes = new AtomicInteger();
    private final Queue<Read> ready = new ConcurrentLinkedQueue<>();
    private int outstanding;
    private volatile boolean closed;

    private record Read(LodCachePayload batch, List<Section> hits, long[] hashes) {}

    private int cursor;

    LodCache(LodLink link, UUID world, Minecraft client) {
        var server = client.getCurrentServer();
        String address = server == null ? "local" : "remote/" + server.ip;
        var registries = Objects.requireNonNull(client.level).registryAccess();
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

    void request(LodCachePayload batch, @Nullable LodBrickMap bricks) {
        if (outstanding >= 16) return;
        // A retained BrickMap can answer immediately after a dimension switch.
        var hashes = new long[batch.requests().size()];
        if (bricks != null) {
            for (int i = 0; i < hashes.length; i++) {
                var request = batch.requests().get(i);
                hashes[i] = bricks.residentHash(request.key());
            }
        }
        outstanding++;
        db.getIo()
                .execute(
                        () -> {
                            if (closed) return;
                            var hits = new ArrayList<Section>();

                            if (!db.isDisabled())
                                try {
                                    int i = 0;
                                    for (var request : batch.requests()) {
                                        if (closed) return;
                                        if (hashes[i] != 0) {
                                            i++;
                                            continue;
                                        }
                                        var section = db.load(request.key());
                                        if (section != null) {
                                            hits.add(section);
                                            hashes[i] = section.contentHash();
                                        }
                                        i++;
                                    }
                                    db.commit();
                                } catch (SQLException failure) {
                                    db.disable(failure);
                                }
                            ready.add(new Read(batch, hits, hashes));
                        });
    }

    // Bound the render-thread work even when the whole cache batch hits.
    boolean publish(LodRenderContext context) {
        var read = ready.peek();
        if (read == null) return false;
        var batch = read.batch;
        int end = Math.min(cursor + 16, read.hits.size());
        while (cursor < end) context.publish(batch.id(), read.hits.get(cursor++));
        if (cursor == read.hits.size()) {
            ClientPacketDistributor.sendToServer(
                    new LodCachePayload.Reply(
                            batch.linkId(), batch.epoch(), batch.id(), read.hashes));
            ready.remove();
            outstanding--;
            cursor = 0;
        }
        return true;
    }

    void store(List<Section> updates) {
        if (updates.isEmpty() || writes.get() >= 8192) return;
        writes.addAndGet(updates.size());
        db.getIo()
                .execute(
                        () -> {
                            try {
                                if (db.isDisabled()) return;
                                for (var section : updates) db.put(section);
                                db.commit();
                            } catch (Exception failure) {
                                db.disable(failure);
                            } finally {
                                writes.addAndGet(-updates.size());
                            }
                        });
    }

    @Override
    public void close() {
        closed = true;
        db.close();
    }
}
