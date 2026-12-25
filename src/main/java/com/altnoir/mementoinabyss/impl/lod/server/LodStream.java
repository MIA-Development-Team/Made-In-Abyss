package com.altnoir.mementoinabyss.impl.lod.server;

import com.altnoir.mementoinabyss.foundation.concurrent.MiaExecutors;
import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import com.altnoir.mementoinabyss.impl.lod.LodLink;
import com.altnoir.mementoinabyss.impl.lod.LodQuality;
import com.altnoir.mementoinabyss.impl.lod.LodView;
import com.altnoir.mementoinabyss.impl.lod.network.*;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload.Section;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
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
    private static final int MAX_PENDING = 8 * LodCachePayload.MAX_REQUESTS;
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
    private long sequence, lastView = Long.MIN_VALUE / 2, nextId, plannedAt = Long.MIN_VALUE / 2;
    private LodView view;
    private @Nullable LodView planned;
    private int radius, requestedRadius, announcedRadius;
    private final int[] missing = new int[LodClipmap.LEVELS];
    int stage = LodClipmap.LEVELS - 1;
    private int plannedStage = -1;
    private double focus = Double.POSITIVE_INFINITY;
    private int cursor, removed, plannedRadius;
    private LongArrayList received = new LongArrayList();
    private LodPlanner.Plan plan = new LodPlanner.Plan(new LongArrayList(), new LongArrayList());
    private @Nullable CompletableFuture<LodPlanner.Plan> planning;

    private record Batch(long deadline, List<Task> tasks) {}

    private static final class Task implements Comparable<Task> {
        final long key;
        final int level;
        int priority, failures;
        boolean resident, checked, covered, parked;
        boolean preview;
        long ticket, hash, retryAt;
        boolean generate;
        @Nullable NavigableSet<Task> queue;
        @Nullable CompletableFuture<@Nullable Section> work;

        Task(long key) {
            this.key = key;
            level = LodClipmap.level(key);
        }

        Section ready() {
            var future = Objects.requireNonNull(work);
            return Objects.requireNonNull(future.resultNow());
        }

        @Override
        public int compareTo(Task other) {
            int order = Integer.compare(other.level, level);
            if (order == 0) order = Integer.compare(priority, other.priority);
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
        view = update.view();
        sequence = update.sequence();
        lastView = now;
        requestedRadius = update.radius();
    }

    boolean hasView(long now, Vec3 anchor) {
        return view != null && now - lastView <= 40 && view.near(anchor.x, anchor.y, anchor.z, 64);
    }

    private final class WorkQueue {
        private final NavigableSet<Task> tasks = new TreeSet<>();

        void add(Task task) {
            task.queue = tasks;
            tasks.add(task);
        }

        // Yield unstarted work to the new spiral. Keep the cache handshake
        // and disk-miss state so looking around never repeats either operation.
        void rewind() {
            for (var it = tasks.iterator(); it.hasNext(); ) {
                var task = it.next();
                if (task.covered) continue;
                it.remove();
                task.queue = null;
                task.parked = true;
                missing[task.level]--;
            }
        }

        int size() {
            return tasks.size();
        }

        boolean available() {
            return !tasks.isEmpty() && tasks.first().level >= stage;
        }

        Task remove() {
            Task task = tasks.first();
            dequeue(task);
            return task;
        }
    }

    private static void dequeue(Task task) {
        if (task.queue != null) {
            task.queue.remove(task);
            task.queue = null;
        }
    }

    // Only count first coverage. Refreshes leave a usable page on the client.
    private void cover(Task task) {
        if (task.covered) return;
        task.covered = true;
        received.add(task.key);
        missing[task.level]--;
    }

    int plan(long now, int maxRadius, Collection<LodStream> sources) {
        radius = Math.min(maxRadius, requestedRadius);
        if (planning != null && planning.isDone()) {
            plan = planning.join();
            planning = null;
            cursor = removed = 0;
            probes.rewind();
            coarse.rewind();
            reads.rewind();
            generation.rewind();
            // Always admit one window before replanning during a continuous turn.
        } else if (planning == null && removed == plan.removed().size()) {
            boolean moved =
                    planned == null
                            || plannedRadius != radius
                            || planned.base() != view.base()
                            || !planned.near(view.x(), view.y(), view.z(), 16);
            // Same ~3 degree threshold as the client frustum updates.
            boolean turned =
                    planned != null
                            && planned != view
                            && planned.centerRay().dot(view.centerRay()) < .99875;
            // Recheck depth after the parents arrive, even if the camera stayed still.
            if (stage != plannedStage || (now - plannedAt >= 2 && (moved || turned))) {
                double hit = Double.POSITIVE_INFINITY;
                for (var source : sources)
                    hit = source.backend.focus(view, source.link, radius, hit);
                plannedStage = stage;
                if (moved || turned || Math.abs(hit - focus) >= LodClipmap.span(stage) * .5)
                    requestPlan(
                            now,
                            hit,
                            !moved
                                    && planned != null
                                    && planned.near(view.x(), view.y(), view.z(), 0));
            }
        }
        if (planning == null) install();
        // An unfinished plan must not let another dimension skip a level.
        int pending =
                cursor < plan.ordered().size()
                        ? LodClipmap.level(plan.ordered().getLong(cursor))
                        : 0;
        if (planning != null && tasks.isEmpty())
            pending = LodClipmap.levels(radius, view.base()) - 1;
        for (int level = missing.length - 1; level > pending; level--)
            if (missing[level] != 0) return level;
        return pending;
    }

    private void requestPlan(long now, double hit, boolean reorderOnly) {
        for (var it = captured.iterator(); it.hasNext(); ) {
            Task task = it.next();
            if (!captured(task.key)) {
                it.remove();
                enqueue(task);
            }
        }
        plannedAt = now;
        plannedRadius = radius;
        var camera = view;
        planned = camera;
        focus = hit;
        int distance = radius;
        var completed = received;
        received = new LongArrayList();
        planning =
                CompletableFuture.supplyAsync(
                        () -> planner.plan(camera, distance, link, completed, hit, reorderOnly),
                        CPU);
    }

    // Admit a bounded window in spiral order. A new plan can replace the unissued
    // tail immediately, even if native terrain takes minutes to finish.
    private void install() {
        long deadline = System.nanoTime() + 1_500_000L;
        while (removed < plan.removed().size()) {
            var task = tasks.remove(plan.removed().getLong(removed++));
            if (task != null) {
                if (!task.covered && !task.parked) missing[task.level]--;
                dequeue(task);
                active.remove(task);
                captured.remove(task);
                if (task.retryAt != 0) retries.remove(task);
            }
            if ((removed & 255) == 0 && System.nanoTime() >= deadline) return;
        }
        while (cursor < plan.ordered().size()) {
            long key = plan.ordered().getLong(cursor);
            int level = LodClipmap.level(key);
            if (level < stage) return;
            Task task = tasks.get(key);
            if (task == null || task.parked) {
                if (missing[level] >= MAX_PENDING) return;
                missing[level]++;
                if (task == null) {
                    task = new Task(key);
                    tasks.put(key, task);
                }
                task.parked = false;
                task.priority = cursor;
                enqueue(task);
            } else if (task.priority != cursor) {
                var queue = task.queue;
                if (queue != null) queue.remove(task);
                task.priority = cursor;
                if (queue != null) queue.add(task);
            }
            if ((++cursor & 255) == 0 && System.nanoTime() >= deadline) return;
        }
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
            cover(task);
            if (task.queue == null && task.preview) improvements.add(task);
            return;
        }
        if (task.parked
                || task.queue != null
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

    void tick(long now) {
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
        schedule(reads, Integer.MAX_VALUE);
        var deferred = new ArrayList<Task>();
        int limit = LodBackend.PAGE_WINDOW;
        for (int i = 0; i < limit && coarse.available() && active.size() < MAX_WORK + limit; i++) {
            var task = coarse.remove();
            if (!start(task, true)) deferred.add(task);
        }
        for (var task : deferred) coarse.add(task);
    }

    private void probe(long now) {
        // A smaller server cap or a radius change within a ring may only remove
        // keys. Announce it even when there is nothing new to validate or send.
        if (announcedRadius != radius) {
            if (!probes.available())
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
        for (int i = 0; i < 4 && checks.size() < 8 && probes.available(); i++) {
            long id = ++nextId;
            var batch = new ArrayList<Task>();
            var requests = new ArrayList<LodCachePayload.Request>();
            while (probes.available() && requests.size() < LodCachePayload.MAX_REQUESTS) {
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
                task.preview = cached.minimum() == LodQuality.PREVIEW;
                backend.refine(cached, tasks::containsKey);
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
        while (queue.available() && active.size() < MAX_WORK && deferred.size() < 256) {
            var task = queue.remove();
            if (captured(task.key)) {
                cover(task);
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
                        && !other.resident
                        && other.generate == generate) start(other, false);
            }
        }
        for (var task : deferred) queue.add(task);
    }

    private boolean start(Task task, boolean allowStart) {
        var work =
                backend.request(
                        task.key, task.generate || task.resident, allowStart, task.generate);
        if (work == null) return false;
        task.resident = false;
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
            task.preview = section.minimum() == LodQuality.PREVIEW;
            if (task.hash == section.contentHash()) {
                if (!task.covered) backend.refine(section, tasks::containsKey);
                backend.remember(section);
                it.remove();
                task.work = null;
                task.resident = true;
                enqueue(task);
            } else ready.add(task);
        }
        ready.sort(null);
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
                if (!task.covered) backend.refine(section, tasks::containsKey);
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

    boolean canImprove() {
        return (generation.available() || canRefine()) && !backend.pyramid.busy();
    }

    private boolean canRefine() {
        // Don't compete with the first pass at this scale.
        return !improvements.tasks.isEmpty() && improvements.tasks.first().level > stage;
    }

    void improve(int slots) {
        schedule(generation, slots);
        for (int i = 0; i < slots * 8 && canRefine() && active.size() < MAX_WORK; i++) {
            var task = improvements.remove();
            if (!start(task, true)) {
                improvements.add(task);
                break;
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
                                + improvements.size()
                                + plan.ordered().size()
                                - cursor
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
