package com.altnoir.mementoinabyss.impl.lod.server;

import com.altnoir.mementoinabyss.foundation.concurrent.MiaExecutors;
import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import com.altnoir.mementoinabyss.impl.lod.LodLink;
import com.altnoir.mementoinabyss.impl.lod.LodQuality;
import com.altnoir.mementoinabyss.impl.lod.LodView;
import com.altnoir.mementoinabyss.impl.lod.network.*;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload.Section;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/** A viewer's section requests for one source dimension. Mutated only by the server thread. */
final class LodStream {
    private static final Executor CPU =
            MiaExecutors.executor(MiaExecutors.Priority.REAL_CHUNK_CAPTURE);
    private static final int MAX_WORK = 1536, MAX_PACKETS = 48;
    private static long nextEpoch;
    private final long epoch = ++nextEpoch;
    final LodLink link;
    final LodBackend backend;
    private final ServerPlayer player;
    private final Consumer<CustomPacketPayload> outbound;
    private final int byteLimit, batchLimit;
    private final Long2ObjectOpenHashMap<Task> tasks = new Long2ObjectOpenHashMap<>();
    private final WorkQueue probes = new WorkQueue(),
            reads = new WorkQueue(),
            generation = new WorkQueue(),
            coarse = new WorkQueue(),
            improvements = new WorkQueue();
    private final Set<Task> captured = new HashSet<>();
    private final LodPlanner planner = new LodPlanner();
    private final LinkedHashMap<Long, Batch> checks = new LinkedHashMap<>(),
            sent = new LinkedHashMap<>();
    private final Set<Task> active = new LinkedHashSet<>();
    private final PriorityQueue<Task> retries =
            new PriorityQueue<>(Comparator.comparingLong(t -> t.retryAt));
    private long retryImprovement;
    private final List<LodPregen> improving = new ArrayList<>();
    private long sequence, lastView = Long.MIN_VALUE / 2, nextId, plannedAt = Long.MIN_VALUE / 2;
    private LodView view;
    private @Nullable LodView planned;
    private int radius, requestedRadius, announcedRadius;
    private Iterator<LodPlanner.Demand> changes = Collections.emptyIterator();
    private @Nullable CompletableFuture<List<LodPlanner.Demand>> planning;

    private record Batch(long deadline, List<Task> tasks) {}

    private static final class Task implements Comparable<Task> {
        final long key;
        int sector, failures;
        boolean resident, checked, covered;
        // A later cache reply can add another Y slice while this stack is running.
        long scheduledBy;
        int quality;
        double priority;
        long ticket, hash, retryAt;
        boolean generate;
        @Nullable NavigableSet<Task> queue;
        @Nullable CompletableFuture<@Nullable Section> work;

        Task(long key) {
            this.key = key;
        }

        Section ready() {
            var future = Objects.requireNonNull(work);
            return Objects.requireNonNull(future.resultNow());
        }

        @Override
        public int compareTo(Task other) {
            int order = Double.compare(priority, other.priority);
            return order != 0 ? order : Long.compare(key, other.key);
        }
    }

    LodStream(
            LodLink link,
            LodBackend backend,
            ServerPlayer player,
            Consumer<CustomPacketPayload> outbound) {
        this.link = link;
        this.backend = backend;
        this.player = player;
        this.outbound = outbound;
        boolean local = player.connection.getConnection().isMemoryConnection();
        byteLimit = local ? Integer.MAX_VALUE : 128 * 1024;
        batchLimit = local ? Integer.MAX_VALUE : 16;
    }

    void view(LodViewPayload update, long now, Vec3 anchor) {
        if (update.sequence() <= sequence || !update.view().near(anchor.x, anchor.y, anchor.z, 64))
            return;
        // Reprioritize moving views immediately. The next plan drops obsolete roots.
        view = update.view();
        for (int i = 0; i < 8; i++) {
            double x = view.x() + Math.cos(i * Math.PI / 4) * 256;
            double z = view.z() + Math.sin(i * Math.PI / 4) * 256;
            weights[i] =
                    view.band(x - 64, view.y() - 256, z - 64, x + 64, view.y() + 256, z + 64) == 0
                            ? 1
                            : 3;
        }
        sequence = update.sequence();
        lastView = now;
        requestedRadius = update.radius();
    }

    boolean hasView(long now, Vec3 anchor) {
        return view != null && now - lastView <= 40 && view.near(anchor.x, anchor.y, anchor.z, 64);
    }

    // A turn only changes which of eight queue heads we prefer. No task scan or reheap.
    private final class WorkQueue {
        private final List<NavigableSet<Task>> bins = new ArrayList<>(8);

        WorkQueue() {
            for (int i = 0; i < 8; i++) bins.add(new TreeSet<>());
        }

        void add(Task task) {
            task.queue = bins.get(task.sector);
            task.queue.add(task);
        }

        int size() {
            int count = 0;
            for (var bin : bins) count += bin.size();
            return count;
        }

        Task remove() {
            Task best = null;
            double score = Double.POSITIVE_INFINITY;
            for (var bin : bins) {
                if (bin.isEmpty()) continue;
                var task = bin.first();
                double priority = task.priority * weights[task.sector];
                if (priority < score) {
                    best = task;
                    score = priority;
                }
            }
            var selected = Objects.requireNonNull(best);
            dequeue(selected);
            return selected;
        }
    }

    private final double[] weights = new double[8];

    private static void dequeue(Task task) {
        if (task.queue != null) {
            task.queue.remove(task);
            task.queue = null;
        }
    }

    private void updatePlan(int distance, long now) {
        radius = distance;
        if (planning != null) {
            if (!planning.isDone()) return;
            changes = planning.join().iterator();
            planning = null;
        }
        // Bound initial installation and long teleports as well as ordinary motion.
        long deadline = System.nanoTime() + 1_500_000L;
        int handled = 0;
        while (changes.hasNext()) {
            change(changes.next());
            if ((++handled & 127) == 0 && (handled >= 4096 || System.nanoTime() >= deadline))
                return;
        }
        if (now - plannedAt < 2
                || (planned != null
                        && plannedRadius == distance
                        && planned.base() == view.base()
                        && planned.near(view.x(), view.y(), view.z(), 16)
                        && Math.abs(planned.pixelScale() - view.pixelScale())
                                <= view.pixelScale() * .05)) return;
        for (var it = captured.iterator(); it.hasNext(); ) {
            Task task = it.next();
            if (!captured(task.key)) {
                it.remove();
                enqueue(task);
            }
        }
        double lead = planned == null ? 0 : Math.min(5., 20. / Math.max(1, now - plannedAt));
        double aheadX =
                planned == null ? 0 : Math.clamp((view.x() - planned.x()) * lead, -128, 128);
        double aheadY =
                planned == null ? 0 : Math.clamp((view.y() - planned.y()) * lead, -128, 128);
        double aheadZ =
                planned == null ? 0 : Math.clamp((view.z() - planned.z()) * lead, -128, 128);
        plannedAt = now;
        plannedRadius = distance;
        var camera = view;
        planned = camera;
        planning =
                CompletableFuture.supplyAsync(
                        () -> planner.plan(camera, distance, link, aheadX, aheadY, aheadZ), CPU);
    }

    private int plannedRadius;

    private void change(LodPlanner.Demand demand) {
        long key = demand.key();
        if (demand.rank() == 0) {
            Task task = tasks.remove(key);
            if (task != null) {
                if (task.scheduledBy == key && key != 0)
                    improving.removeIf(
                            job -> {
                                if (job.root != key) return false;
                                markStack(job, false);
                                return true;
                            });
                dequeue(task);
                active.remove(task);
                captured.remove(task);
                if (task.retryAt != 0) retries.remove(task);
            }
            return;
        }
        var task = tasks.computeIfAbsent(key, (long k) -> new Task(k));
        dequeue(task);
        task.sector = demand.rank() & 7;
        task.priority = demand.rank() >> 3;
        enqueue(task);
    }

    private boolean captured(long key) {
        if (!link.local()) return false;
        int x = SectionPos.x(key), z = SectionPos.z(key);
        var center = player.chunkPosition();
        return Math.abs(x - center.x()) <= LodLink.CAPTURE_RADIUS
                && Math.abs(z - center.z()) <= LodLink.CAPTURE_RADIUS
                && player.getChunkTrackingView().isInViewDistance(x, z)
                && !player.connection.chunkSender.isPending(ChunkPos.pack(x, z));
    }

    private void enqueue(Task task) {
        if (task.resident) {
            task.covered = true;
            if (task.queue == null
                    && task.scheduledBy == 0
                    && LodClipmap.level(task.key) > 0
                    && LodQuality.minimum(task.quality) == LodQuality.PREDICTED)
                improvements.add(task);
            return;
        }
        if (task.queue != null
                || task.ticket != 0
                || task.work != null
                || task.retryAt != 0
                || captured.contains(task)) return;
        (!task.checked
                        ? probes
                        : LodClipmap.level(task.key) > 0
                                ? coarse
                                : task.generate ? generation : reads)
                .add(task);
    }

    void refresh(long key) {
        var task = tasks.get(key);
        if (task == null) return;
        dequeue(task);
        if (task.work != null) {
            active.remove(task);
            task.work = null;
        }
        if (task.ticket != 0 && sent.containsKey(task.ticket)) {
            task.ticket = 0;
            task.hash = 0;
        }
        task.resident = false;
        enqueue(task);
    }

    void invalidate(long chunk, int first, int last) {
        int low = link.sourceHeight().minY() >> 4;
        int end = last < 0 ? link.sourceHeight().height() / 16 : last + 1;
        for (int i = first; i < end; i++) {
            Task task =
                    tasks.get(
                            SectionPos.asLong(ChunkPos.getX(chunk), low + i, ChunkPos.getZ(chunk)));
            if (task == null) continue;
            if (task.work != null) {
                active.remove(task);
                task.work = null;
            }
            if (task.retryAt != 0) {
                retries.remove(task);
                task.retryAt = 0;
            }
            dequeue(task);
            task.generate = false;
            task.resident = false;
            // A probe can still report the installed hash. An old data ACK cannot validate a new
            // edit.
            if (task.ticket != 0 && sent.containsKey(task.ticket)) {
                task.ticket = 0;
                task.hash = 0;
            }
            enqueue(task);
        }
    }

    void tick(long now, int maxRadius, int generationSlots) {
        updatePlan(Math.min(maxRadius, requestedRadius), now);
        while (!retries.isEmpty() && retries.peek().retryAt <= now) {
            var task = retries.remove();
            task.retryAt = 0;
            enqueue(task);
        }
        while (!checks.isEmpty() && checks.firstEntry().getValue().deadline <= now)
            finishCheck(checks.firstEntry().getKey(), new long[0]);
        while (!sent.isEmpty() && sent.firstEntry().getValue().deadline <= now)
            receipt(sent.firstEntry().getKey(), false, now);
        probe(now);
        send(now);
        schedule(generation, generationSlots);
        schedule(reads, Integer.MAX_VALUE);
        var deferred = new ArrayList<Task>();
        // Reserve a bounded share for parents even when native reads are busy.
        for (int i = 0; i < 96 && coarse.size() > 0 && active.size() < MAX_WORK + 96; i++) {
            var task = coarse.remove();
            if (!start(task, true)) {
                deferred.add(task);
                continue;
            }
            // Join other heights while their four backing columns are resident.
            if (LodClipmap.level(task.key) == 1) {
                int count = Math.ceilDiv(link.sourceHeight().height(), 32);
                for (int y = 0; y < count && i < 95 && active.size() < MAX_WORK + 96; y++) {
                    var other =
                            tasks.get(
                                    LodClipmap.key(
                                            1,
                                            SectionPos.x(task.key),
                                            y,
                                            SectionPos.z(task.key),
                                            0));
                    if (other == null || other.resident || other.queue == null || !other.checked)
                        continue;
                    if (!start(other, true)) break;
                    i++;
                }
            }
        }
        for (var task : deferred) coarse.add(task);
    }

    private void probe(long now) {
        // A smaller server cap or a radius change within a ring may only remove
        // keys. Announce it even when there is nothing new to validate or send.
        if (announcedRadius != radius) {
            if (probes.size() == 0)
                outbound.accept(
                        new LodCachePayload(
                                link.id().toString(),
                                backend.world,
                                epoch,
                                ++nextId,
                                radius,
                                List.of()));
            announcedRadius = radius;
        }
        for (int i = 0; i < 4 && checks.size() < 8 && probes.size() > 0; i++) {
            long id = ++nextId;
            var batch = new ArrayList<Task>();
            var requests = new ArrayList<LodCachePayload.Request>();
            while (probes.size() > 0 && requests.size() < LodCachePayload.MAX_REQUESTS) {
                var task = probes.remove();
                task.ticket = id;
                batch.add(task);
                backend.prefetch(task.key);
                requests.add(new LodCachePayload.Request(task.key));
            }
            checks.put(id, new Batch(now + 100, batch));
            outbound.accept(
                    new LodCachePayload(
                            link.id().toString(), backend.world, epoch, id, radius, requests));
        }
    }

    void receive(LodCachePayload.Reply reply) {
        if (reply.epoch() == epoch) finishCheck(reply.id(), reply.hashes());
    }

    private void finishCheck(long id, long[] hashes) {
        var batch = checks.remove(id);
        if (batch == null) return;
        for (int i = 0; i < batch.tasks.size(); i++) {
            var task = batch.tasks.get(i);
            if (task.ticket != id || tasks.get(task.key) != task) continue;
            task.ticket = 0;
            task.hash = hashes.length == batch.tasks.size() ? hashes[i] : 0;
            task.checked = true;
            var cached = backend.match(task.key, task.hash);
            task.resident = cached != null;
            if (cached != null) {
                task.quality = cached.quality();
                backend.refine(cached);
            }
            enqueue(task);
        }
    }

    private void schedule(WorkQueue queue, int slots) {
        // A full source window can still serve cached sections and join an existing read.
        var deferred = new ArrayList<Task>();
        var joined = new LongOpenHashSet();
        boolean generate = queue == generation;
        int limit = generate ? backend.generating() + slots : Integer.MAX_VALUE;
        while (queue.size() > 0 && active.size() < MAX_WORK && deferred.size() < 256) {
            var task = queue.remove();
            if (captured(task.key)) {
                task.covered = true;
                captured.add(task);
                continue;
            }
            int x = SectionPos.x(task.key), z = SectionPos.z(task.key);
            if (generate
                    && link.local()
                    && player.getChunkTrackingView().isInViewDistance(x, z)
                    && player.level().getChunkSource().getChunkNow(x, z) == null) {
                deferred.add(task);
                continue;
            }
            if (!start(task, !generate || backend.generating() < limit)) {
                deferred.add(task);
                continue;
            }
            if (!joined.add(ChunkPos.pack(x, z))) continue;
            int low = link.sourceHeight().minY() >> 4;
            int high = low + link.sourceHeight().height() / 16;
            for (int y = low; y < high && active.size() < MAX_WORK / 2; y++) {
                Task other = tasks.get(SectionPos.asLong(x, y, z));
                if (other != null
                        && other.queue != null
                        && other.checked
                        && other.generate == generate
                        && other.priority <= task.priority + 4) start(other, false);
            }
        }
        for (var task : deferred) queue.add(task);
    }

    private boolean start(Task task, boolean allowStart) {
        var work = backend.request(task.key, task.generate, allowStart);
        if (work == null) return false;
        task.generate = false;
        dequeue(task);
        task.work = work;
        active.add(task);
        return true;
    }

    private void retry(Task task, long now) {
        task.retryAt = now + Math.min(200L, 20L << Math.min(4, task.failures++));
        retries.add(task);
    }

    private void send(long now) {
        var ready = new ArrayList<Task>();
        for (var it = active.iterator(); it.hasNext(); ) {
            var task = it.next();
            var work = Objects.requireNonNull(task.work);
            if (!work.isDone()) continue;
            if (work.isCompletedExceptionally()) {
                it.remove();
                task.work = null;
                retry(task, now);
                continue;
            }
            var section = work.resultNow();
            if (section == null) {
                it.remove();
                task.work = null;
                task.generate = true;
                enqueue(task);
                continue;
            }
            task.quality = section.quality();
            if (task.hash == section.contentHash()) {
                if (!task.covered) backend.refine(section);
                backend.remember(section);
                it.remove();
                task.work = null;
                task.resident = true;
                enqueue(task);
            } else ready.add(task);
        }
        ready.sort(Comparator.comparingDouble(task -> task.priority));
        String linkId = link.id().toString();
        int header = LodBatchPayload.headerSize(linkId, radius, LodBatchPayload.MAX_SECTIONS);
        int remaining = byteLimit, offset = 0;
        for (int n = 0; offset < ready.size() && n < batchLimit && sent.size() < MAX_PACKETS; n++) {
            long id = ++nextId;
            int bytes = header;
            var batch = new ArrayList<Task>();
            var updates = new ArrayList<Section>();
            while (offset < ready.size() && updates.size() < LodBatchPayload.MAX_SECTIONS) {
                var task = ready.get(offset);
                var section = task.ready();
                if (bytes + section.encodedSize()
                        > Math.min(remaining, LodBatchPayload.MAX_ENCODED_BYTES)) break;
                if (!task.covered) backend.refine(section);
                bytes += section.encodedSize();
                backend.remember(section);
                task.checked = true;
                task.hash = section.contentHash();
                task.ticket = id;
                task.work = null;
                active.remove(task);
                updates.add(section);
                batch.add(task);
                offset++;
            }
            if (batch.isEmpty()) break;
            var packet = new LodBatchPayload(linkId, epoch, id, radius, updates);
            sent.put(id, new Batch(now + 100, batch));
            outbound.accept(packet);
            remaining -= packet.encodedSize();
        }
    }

    void receive(LodReceiptPayload receipt, long now) {
        if (receipt.epoch() == epoch) receipt(receipt.id(), receipt.accepted(), now);
    }

    private void receipt(long id, boolean accepted, long now) {
        var batch = sent.remove(id);
        if (batch == null) return;
        for (var task : batch.tasks) {
            if (task.ticket != id || tasks.get(task.key) != task) continue;
            task.ticket = 0;
            if (accepted) {
                task.resident = true;
                task.failures = 0;
                enqueue(task);
            } else {
                task.hash = 0;
                retry(task, now);
            }
        }
    }

    boolean canImprove(long now) {
        return (!improving.isEmpty() || improvements.size() != 0)
                && now >= retryImprovement
                && !backend.pyramid.busy()
                && !backend.pyramid.failed();
    }

    private void markStack(LodPregen job, boolean schedule) {
        long key = job.root;
        int level = LodClipmap.level(key), min = link.sourceHeight().minY() >> 4;
        int count = Math.ceilDiv(link.sourceHeight().height(), LodClipmap.span(level));
        for (int y = 0; y < count; y++) {
            var task =
                    tasks.get(LodClipmap.key(level, SectionPos.x(key), y, SectionPos.z(key), min));
            if (task == null) continue;
            if (schedule) {
                if (!task.resident
                        || task.scheduledBy != 0
                        || LodQuality.minimum(task.quality) != LodQuality.PREDICTED) continue;
                dequeue(task);
                job.include(y, task.quality);
                task.scheduledBy = key;
            } else if (task.scheduledBy == key) {
                task.scheduledBy = 0;
                enqueue(task);
            }
        }
    }

    void improve(long now, int slots, int window) {
        // Give independent roots a turn before expanding a distant root that
        // can span thousands of tiles.
        while (improving.size() < window && improvements.size() > 0) {
            var root = improvements.remove();
            var job = new LodPregen(backend, view, root.key);
            markStack(job, true);
            improving.add(job);
        }
        int remaining = improving.size();
        int limit = backend.generating() + slots;
        for (var it = improving.iterator(); it.hasNext() && window > 0; ) {
            var job = it.next();
            int share = Math.ceilDiv(limit - backend.generating(), remaining);
            int width = Math.min(Math.ceilDiv(window, remaining--), job.remainingTiles());
            var result = job.tick(share, width);
            window -= width;
            if (result == null) continue;
            it.remove();
            if (!job.complete()) {
                markStack(job, false);
                retryImprovement = now + 200;
                return;
            }
        }
    }

    void debug(LodDebugPayload.Generation generationStats) {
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
                        probes.size()
                                + coarse.size()
                                + reads.size()
                                + generation.size()
                                + checks.values().stream().mapToInt(b -> b.tasks.size()).sum(),
                        active.size() + sent.values().stream().mapToInt(b -> b.tasks.size()).sum(),
                        retries.size(),
                        generationStats));
    }

    void close() {
        if (planning != null) planning.cancel(false);
        // Source work is bounded and shared with other viewers. The detached stream owns no
        // callbacks.
    }
}
