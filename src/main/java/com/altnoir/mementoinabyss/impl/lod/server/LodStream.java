package com.altnoir.mementoinabyss.impl.lod.server;

import com.altnoir.mementoinabyss.foundation.concurrent.MiaExecutors;
import com.altnoir.mementoinabyss.impl.lod.LodColumn;
import com.altnoir.mementoinabyss.impl.lod.LodLink;
import com.altnoir.mementoinabyss.impl.lod.LodView;
import com.altnoir.mementoinabyss.impl.lod.network.*;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload.Section;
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
    private final int byteLimit, batchLimit;
    private final Long2ObjectOpenHashMap<Column> columns = new Long2ObjectOpenHashMap<>();
    private final PriorityQueue<Column> queue =
            new PriorityQueue<>(Comparator.comparingDouble(Column::priority));
    private final PriorityQueue<Column> generationQueue = new PriorityQueue<>(queue.comparator());
    private final PriorityQueue<Column> probes = new PriorityQueue<>(queue.comparator());
    private final LinkedHashMap<Long, Check> checks = new LinkedHashMap<>();
    private final Deque<Column> deferred = new ArrayDeque<>();
    private final Set<Column> active = new LinkedHashSet<>();
    private final PriorityQueue<Column> retries =
            new PriorityQueue<>(Comparator.comparingLong(c -> c.retryAt));
    private long sequence, lastView = Long.MIN_VALUE / 2, nextId;
    private LodView view, planned;
    private int radius, requestedRadius;

    private record Check(long deadline, List<LodCachePayload.Request> requests) {}

    private record Prepared(long revision, List<Section> sections, long[] hashes) {}

    private final class Column {
        final long key;
        LodPlanner.Demand demand;
        List<Integer> confirmed = List.of(), sending = List.of();
        long confirmedId, probeId;
        List<Integer> checked = List.of();
        long[] hashes = new long[0];
        long[] sendingHashes;
        int failures, cursor;
        long revision, retryAt, deadline, transferId;
        boolean dirty, queued, needsGeneration;
        CompletionStage<@Nullable LodColumn> source;
        CompletableFuture<@Nullable Prepared> work;
        LodTransfer transfer;

        Column(long key) {
            this.key = key;
        }

        double priority() {
            return demand == null ? Double.MAX_VALUE : demand.priority();
        }

        void reset() {
            if (work != null && work.cancel(false)) backend.release(key, source);
            sending = List.of();
            sendingHashes = null;
            source = null;
            work = null;
            transfer = null;
            cursor = 0;
            deadline = 0;
        }
    }

    LodStream(
            LodLink link,
            LodBackend backend,
            boolean local,
            Consumer<CustomPacketPayload> outbound) {
        this.outbound = outbound;
        // Local packets still obey the per-packet size and the in-flight column window.
        byteLimit = local ? Integer.MAX_VALUE : MAX_BYTES;
        batchLimit = local ? Integer.MAX_VALUE : MAX_BATCHES;
        this.link = link;
        this.backend = backend;
    }

    void view(LodViewPayload update, long now, Vec3 anchor) {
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
        if (c.demand == null || c.probeId != 0 || c.queued || c.retryAt != 0 || active.contains(c))
            return;
        if (c.dirty || !c.confirmed.equals(c.demand.cells())) {
            c.queued = true;
            // A projection change during IO can expose sections outside the previous probe.
            // A miss is authoritative only for the layout the client actually looked up.
            if (c.failures == 0
                    && !c.checked.equals(c.demand.cells())
                    && (c.revision == 0 || c.demand.needsData(c.confirmed))) probes.add(c);
            else (c.needsGeneration ? generationQueue : queue).add(c);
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
        probes.clear();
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
        probe(now);
        send(now);
        schedule(generationQueue, generationSlots);
        if (backend.canRead()) {
            for (int i = 0; i < MAX_WORK && !deferred.isEmpty(); i++) queue.add(deferred.remove());
        }
        schedule(queue, MAX_WORK);
    }

    // Run ahead of the 48-column terrain window. A slow disk must not occupy a worldgen slot.
    private void probe(long now) {
        while (!checks.isEmpty()) {
            var first = checks.firstEntry();
            if (first.getValue().deadline > now) break;
            finishCheck(first.getKey(), List.of());
        }
        if (probes.isEmpty()) return;
        int batch = LodCachePayload.batchSize(link.sourceHeight().height() / 16);
        for (int i = 0; i < 4 && checks.size() < 8 && !probes.isEmpty(); i++) {
            long id = ++nextId;
            var requests = new ArrayList<LodCachePayload.Request>(batch);
            while (requests.size() < batch && !probes.isEmpty()) {
                var c = probes.remove();
                c.queued = false;
                c.probeId = id;
                requests.add(new LodCachePayload.Request(c.key, c.demand.cells()));
            }
            checks.put(id, new Check(now + 100, requests));
            outbound.accept(
                    new LodCachePayload(
                            link.id().toString(), backend.world, epoch, id, radius, requests));
        }
    }

    void receive(LodCachePayload.Reply reply) {
        if (reply.epoch() == epoch) finishCheck(reply.id(), reply.hashes());
    }

    private void finishCheck(long id, List<long[]> hashes) {
        var check = checks.remove(id);
        if (check == null) return;
        for (int i = 0; i < check.requests.size(); i++) {
            var request = check.requests.get(i);
            var c = columns.get(request.key());
            if (c == null || c.probeId != id) continue;
            c.probeId = 0;
            c.checked = request.cells();
            var offered = i < hashes.size() ? hashes.get(i) : null;
            if (offered != null && offered.length == request.cells().size()) {
                // The client already published this baseline. Only exact validated levels can
                // skip a read. Zero hashes force a patch for missing or coarse data.
                c.confirmedId = id;
                c.confirmed = request.cells();
                c.hashes = offered;
                c.revision = backend.validatedRevision(c.key, c.confirmed, offered);
                c.dirty = c.revision == 0;
                if (!c.dirty) c.needsGeneration = false;
                if (c.demand != null && !c.demand.cells().equals(c.confirmed)) planned = null;
            } else if (offered == null || offered.length != 0) {
                // Timeout or malformed reply: the client may have installed a different base.
                c.confirmedId = 0;
                c.confirmed = List.of();
                c.revision = 0;
                c.hashes = new long[0];
                c.dirty = true;
            }
            enqueue(c);
        }
    }

    private void schedule(Queue<Column> pending, int limit) {
        for (int i = 0; i < limit && active.size() < MAX_WORK && !pending.isEmpty(); i++) {
            Column c = pending.remove();
            var cells = c.demand.cells();
            var confirmed = c.confirmed;
            long acknowledged = c.revision;
            long[] hashes = Arrays.copyOf(c.hashes, cells.size());
            if (!c.dirty && !c.demand.needsData(confirmed)) {
                // Downgrades reuse the client's palette and light, without reading terrain again.
                for (int y = 0; y < cells.size(); y++)
                    if (!cells.get(y).equals(confirmed.get(y))) hashes[y] = 0;
                c.work =
                        CompletableFuture.completedFuture(
                                new Prepared(acknowledged, List.of(), hashes));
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
                                                                        acknowledged,
                                                                        hashes),
                                                                hashes),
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
        c.hashes = new long[0];
        c.checked = List.of();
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
        while (sent < batchLimit && bytes < byteLimit && !ready.isEmpty()) {
            int before = sent;
            for (var it = ready.iterator(); it.hasNext() && sent < batchLimit; ) {
                var item = it.next();
                Column c = item.column();
                Prepared data = item.data();
                c.source = null;
                if (c.transfer == null) {
                    backend.remember(c.key, data.revision, c.sending, data.hashes);
                    c.sendingHashes = data.hashes;
                    if (data.sections.isEmpty() && c.sending.equals(c.confirmed)) {
                        confirm(c, c.confirmedId, data.revision);
                        it.remove();
                        continue;
                    }
                    c.transfer =
                            new LodTransfer(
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
                }
                var packet =
                        LodBatchPayload.pack(
                                c.transfer, data.sections, c.cursor, byteLimit - bytes);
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

    void receive(LodReceiptPayload receipt, long now) {
        if (receipt.streamEpoch() != epoch) return;
        Column c = columns.get(ChunkPos.pack(receipt.chunkX(), receipt.chunkZ()));
        if (c == null || c.transfer == null || !receipt.matches(c.transfer)) return;
        if (receipt.status() == LodReceiptPayload.RESYNC) {
            active.remove(c);
            retry(c, now);
        } else if (c.deadline != 0) {
            confirm(c, receipt.transferId(), receipt.targetRevision());
        }
    }

    private void confirm(Column c, long id, long revision) {
        active.remove(c);
        c.confirmed = c.sending;
        c.confirmedId = id;
        c.revision = revision;
        c.hashes = c.sendingHashes;
        c.checked = List.of();
        c.failures = 0;
        c.reset();
        enqueue(c);
    }

    void debug() {
        outbound.accept(
                new LodDebugPayload(
                        link.id().toString(),
                        backend.loaded,
                        backend.saved,
                        backend.generated,
                        backend.hits,
                        backend.bytes,
                        backend.generating(),
                        backend.failures,
                        queue.size()
                                + generationQueue.size()
                                + deferred.size()
                                + probes.size()
                                + checks.values().stream()
                                        .mapToInt(check -> check.requests.size())
                                        .sum(),
                        active.size(),
                        retries.size()));
    }

    void close() {
        for (Column column : active) column.reset();
    }
}
