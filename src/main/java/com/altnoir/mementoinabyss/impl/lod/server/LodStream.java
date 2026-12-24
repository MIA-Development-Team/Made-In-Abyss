package com.altnoir.mementoinabyss.impl.lod.server;

import com.altnoir.mementoinabyss.foundation.concurrent.MiaExecutors;
import com.altnoir.mementoinabyss.impl.lod.LodColumn;
import com.altnoir.mementoinabyss.impl.lod.LodLink;
import com.altnoir.mementoinabyss.impl.lod.LodView;
import com.altnoir.mementoinabyss.impl.lod.network.*;
import com.altnoir.mementoinabyss.impl.lod.network.CrossDimensionLodBatchPayload.Section;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/** Server-thread state for a single viewer and vertical link. Workers only prepare immutable updates. */
final class LodStream {
    private static final int MAX_BYTES = 128 * 1024, MAX_BATCHES = 16;
    // Keep room for cache hits even when every read slot is occupied.
    private static final int MAX_WORK = LodBackend.MAX_READS + MAX_BATCHES;
    private static final Executor CPU = MiaExecutors.executor(MiaExecutors.Priority.LOD_LOAD);
    private static long nextEpoch;
    private final long epoch = ++nextEpoch;
    final LodLink link;
    final LodBackend backend;
    private final Consumer<CustomPacketPayload> outbound;
    private final Long2ObjectOpenHashMap<Column> columns = new Long2ObjectOpenHashMap<>();
    private final PriorityQueue<Column> queue =
            new PriorityQueue<>(Comparator.comparingDouble(Column::priority));
    private final PriorityQueue<Column> generationQueue = new PriorityQueue<>(queue.comparator());
    private final Deque<Column> deferred = new ArrayDeque<>();
    private final Set<Column> active = new LinkedHashSet<>();
    private final PriorityQueue<Column> retries =
            new PriorityQueue<>(Comparator.comparingLong(c -> c.retryAt));
    private long sequence, lastView = Long.MIN_VALUE / 2, nextId;
    private LodView view, planned;
    private int radius, requestedRadius;

    private record Prepared(long revision, List<Section> sections) {}

    private final class Column {
        final long key;
        LodPlanner.Demand demand;
        List<Integer> confirmed = List.of(), sending = List.of();
        long confirmedId;
        int failures, cursor;
        long revision, retryAt, deadline, transferId;
        boolean dirty, queued, needsGeneration;
        CompletionStage<@Nullable LodColumn> source;
        CompletableFuture<@Nullable Prepared> work;
        CrossDimensionLodTransfer transfer;

        Column(long key) {
            this.key = key;
        }

        double priority() {
            return demand == null ? Double.MAX_VALUE : demand.priority();
        }

        void reset() {
            if (work != null && work.cancel(false)) backend.release(key, source);
            sending = List.of();
            source = null;
            work = null;
            transfer = null;
            cursor = 0;
            deadline = 0;
        }
    }

    LodStream(LodLink link, LodBackend backend, Consumer<CustomPacketPayload> outbound) {
        this.outbound = outbound;
        this.link = link;
        this.backend = backend;
    }

    void view(CrossDimensionLodViewPayload update, long now, Vec3 anchor) {
        if (update.sequence() <= sequence
                || now - lastView < 2
                || !update.view().near(anchor.x, anchor.y, anchor.z, 64)) return;
        view = update.view();
        sequence = update.sequence();
        lastView = now;
        requestedRadius = update.radius();
    }

    boolean hasView(long now, Vec3 anchor) {
        return view != null && now - lastView <= 40 && view.near(anchor.x, anchor.y, anchor.z, 64);
    }

    private void enqueue(Column c) {
        if (c.demand == null || c.queued || c.retryAt != 0 || active.contains(c)) return;
        if (c.dirty || !c.confirmed.equals(c.demand.cells())) {
            c.queued = true;
            (c.needsGeneration ? generationQueue : queue).add(c);
        }
    }

    void invalidate(long key) {
        Column c = columns.get(key);
        if (c == null) return;
        c.dirty = true;
        if (c.needsGeneration) {
            c.needsGeneration = false;
            if (generationQueue.remove(c)) c.queued = false;
        }
        if (c.retryAt != 0) {
            retries.remove(c);
            c.retryAt = 0;
        }
        // A committed transfer must be acknowledged before its successor can use it as a baseline.
        if (c.deadline == 0 && active.remove(c)) c.reset();
        enqueue(c);
    }

    private List<Integer> residentCells(long key) {
        var column = columns.get(key);
        if (column == null) return List.of();
        return column.sending.isEmpty() ? column.confirmed : column.sending;
    }

    private void plan(int distance) {
        planned = view;
        radius = distance;
        int minY = link.sourceHeight().minY() + link.displayYOffset();
        int maxY = link.sourceHeight().maxY() + link.displayYOffset();
        double keep = radius + 128.0;
        queue.clear();
        generationQueue.clear();
        deferred.clear();
        for (var it = columns.values().iterator(); it.hasNext(); ) {
            Column c = it.next();
            c.queued = false;
            c.demand = null;
            double x = ChunkPos.getX(c.key) * 16.0, z = ChunkPos.getZ(c.key) * 16.0;
            if (view.distanceSquared(x, minY, z, x + 16, maxY, z + 16) > keep * keep) {
                active.remove(c);
                if (c.retryAt != 0) retries.remove(c);
                c.reset();
                it.remove();
            }
        }
        for (var demand : LodPlanner.plan(view, radius, minY, maxY, this::residentCells)) {
            Column c = columns.computeIfAbsent(demand.key(), Column::new);
            c.demand = demand;
            enqueue(c);
        }
        active.removeIf(
                c -> {
                    // Finish a partially sent batch even when its section has left the frustum.
                    if (c.demand != null || c.deadline != 0 || c.cursor != 0) return false;
                    c.dirty = true;
                    c.reset();
                    return true;
                });
    }

    void tick(long now, int maxRadius, int generationSlots) {
        int distance = Math.min(maxRadius, requestedRadius);
        if (distance != radius || view.materiallyDifferent(planned)) plan(distance);
        while (!retries.isEmpty() && retries.peek().retryAt <= now) {
            var c = retries.remove();
            c.retryAt = 0;
            enqueue(c);
        }
        send(now);
        schedule(generationQueue, generationSlots);
        if (backend.canRead()) {
            for (int i = 0; i < MAX_WORK && !deferred.isEmpty(); i++) queue.add(deferred.remove());
        }
        schedule(queue, MAX_WORK);
    }

    private void schedule(Queue<Column> pending, int limit) {
        for (int i = 0; i < limit && active.size() < MAX_WORK && !pending.isEmpty(); i++) {
            Column c = pending.remove();
            var cells = c.demand.cells();
            var confirmed = c.confirmed;
            long acknowledged = c.revision;
            if (!c.dirty && !c.demand.needsData(confirmed)) {
                // Downgrades reuse the client's palette and light, without reading terrain again.
                c.work = CompletableFuture.completedFuture(new Prepared(acknowledged, List.of()));
            } else {
                var source = backend.request(ChunkPos.unpack(c.key), c.needsGeneration);
                if (source == null) {
                    deferred.add(c);
                    continue;
                }
                c.source = source;
                c.work =
                        source.thenApplyAsync(
                                        column ->
                                                column == null
                                                        ? null
                                                        : new Prepared(
                                                                column.revision(),
                                                                column.updates(
                                                                        cells,
                                                                        confirmed,
                                                                        acknowledged)),
                                        CPU)
                                .toCompletableFuture();
            }
            c.needsGeneration = false;
            c.queued = false;
            c.dirty = false;
            c.transferId = ++nextId;
            c.sending = cells;
            active.add(c);
        }
    }

    private void retry(Column c, long now) {
        c.reset();
        c.confirmed = List.of();
        c.confirmedId = 0;
        c.revision = 0;
        c.retryAt = now + Math.min(200L, 20L << Math.min(4, c.failures++));
        retries.add(c);
    }

    private void send(long now) {
        record Ready(Column column, Prepared data) {}

        int sent = 0, bytes = 0;
        var ready = new ArrayList<Ready>();
        for (var it = active.iterator(); it.hasNext(); ) {
            Column c = it.next();
            if (c.work != null && !c.work.isDone()) continue;
            if (c.deadline > 0 && now >= c.deadline
                    || c.work != null && c.work.isCompletedExceptionally()) {
                it.remove();
                retry(c, now);
            } else if (c.work != null) {
                var data = c.work.resultNow();
                if (data == null) {
                    // A missing region column waits for generation without occupying a stream slot.
                    it.remove();
                    c.reset();
                    c.dirty = true;
                    c.needsGeneration = true;
                    enqueue(c);
                } else ready.add(new Ready(c, data));
            }
        }
        ready.sort(Comparator.comparingDouble(item -> item.column().priority()));
        while (sent < MAX_BATCHES && bytes < MAX_BYTES && !ready.isEmpty()) {
            int before = sent;
            for (var it = ready.iterator(); it.hasNext() && sent < MAX_BATCHES; ) {
                var item = it.next();
                Column c = item.column();
                Prepared data = item.data();
                c.source = null;
                if (c.transfer == null)
                    c.transfer =
                            new CrossDimensionLodTransfer(
                                    link.id().toString(),
                                    link.displayYOffset(),
                                    radius,
                                    epoch,
                                    c.transferId,
                                    c.confirmedId,
                                    data.revision,
                                    ChunkPos.getX(c.key),
                                    ChunkPos.getZ(c.key),
                                    link.sourceHeight().minY(),
                                    c.sending,
                                    data.sections.size());
                var packet =
                        CrossDimensionLodBatchPayload.pack(
                                c.transfer, data.sections, c.cursor, MAX_BYTES - bytes);
                if (packet == null) continue;
                outbound.accept(packet);
                sent++;
                bytes += packet.encodedSize();
                c.cursor += packet.sections().size();
                if (packet.commit()) {
                    c.deadline = now + 100;
                    c.work = null;
                    it.remove();
                }
            }
            if (sent == before) break;
        }
    }

    void receive(CrossDimensionLodReceiptPayload receipt, long now) {
        if (receipt.streamEpoch() != epoch) return;
        Column c = columns.get(ChunkPos.pack(receipt.chunkX(), receipt.chunkZ()));
        if (c == null || c.transfer == null || !receipt.matches(c.transfer)) return;
        if (receipt.status() == CrossDimensionLodReceiptPayload.RESYNC) {
            active.remove(c);
            retry(c, now);
        } else if (c.deadline != 0) {
            active.remove(c);
            c.confirmed = c.sending;
            c.confirmedId = receipt.transferId();
            c.revision = receipt.targetRevision();
            c.failures = 0;
            c.reset();
            enqueue(c);
        }
    }

    void debug() {
        outbound.accept(
                new CrossDimensionLodDebugPayload(
                        link.id().toString(),
                        backend.loaded,
                        backend.saved,
                        backend.generated,
                        backend.hits,
                        backend.bytes,
                        backend.generating(),
                        backend.failures,
                        queue.size() + generationQueue.size() + deferred.size(),
                        active.size(),
                        retries.size()));
    }

    void close() {
        for (Column column : active) column.reset();
    }
}
