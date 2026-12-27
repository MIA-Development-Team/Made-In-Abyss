package com.altnoir.mementoinabyss.impl.lod.server;

import com.altnoir.mementoinabyss.foundation.concurrent.MiaExecutors;
import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import com.altnoir.mementoinabyss.impl.lod.LodLink;
import com.altnoir.mementoinabyss.impl.lod.LodView;
import com.altnoir.mementoinabyss.impl.lod.network.*;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload.Section;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import net.minecraft.SharedConstants;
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
    private static final int DELIVERY_TICKS = 8;
    private static long nextEpoch;
    private final long epoch = ++nextEpoch;
    final LodLink link;
    final LodBackend backend;
    private final ServerPlayer player;
    private final Consumer<CustomPacketPayload> outbound;
    private final int byteLimit, batchLimit;
    private final Long2ObjectOpenHashMap<Task> tasks = new Long2ObjectOpenHashMap<>();
    private final LinkedHashSet<Task> probes = new LinkedHashSet<>(),
            reads = new LinkedHashSet<>(),
            coarse = new LinkedHashSet<>();
    private final Set<Task> captured = new HashSet<>();
    private final LodPlanner planner = new LodPlanner();
    private final LinkedHashMap<Long, Batch> checks = new LinkedHashMap<>(),
            sent = new LinkedHashMap<>();
    private final Set<Task> active = new LinkedHashSet<>();
    private final PriorityQueue<Task> retries =
            new PriorityQueue<>(Comparator.comparingLong(t -> t.retryAt));
    private long nextId, lastReport, plannedAt = Long.MIN_VALUE / 2;
    private @Nullable Vec3 planned;
    private int radius, announcedRadius;
    private @Nullable LodViewPayload plannedView;
    private final int[] missing = new int[LodClipmap.LEVELS];
    private final int[] throughput = new int[LodClipmap.LEVELS];
    private final int[] cursor = new int[LodClipmap.LEVELS];
    private int unissued, removed, plannedRadius;
    private LongArrayList admitted = new LongArrayList();
    private LodPlanner.Plan plan = new LodPlanner.Plan();
    private @Nullable CompletableFuture<LodPlanner.Plan> planning;

    private record Batch(long deadline, List<Task> tasks) {}

    private static final class Task {
        final long key;
        final int level;
        int failures;
        boolean resident, checked, covered;
        long ticket, hash, retryAt;
        @Nullable LinkedHashSet<Task> queue;
        @Nullable CompletableFuture<@Nullable Section> work;

        Task(long key) {
            this.key = key;
            level = LodClipmap.level(key);
        }

        Section ready() {
            var future = Objects.requireNonNull(work);
            return Objects.requireNonNull(future.resultNow());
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
        // Start with one backend window each for L0 and the coarser levels.
        for (int i = 0; i < throughput.length; i++)
            throughput[i] = weight(i) * LodBackend.PAGE_WINDOW / 8;
    }

    private static int weight(int level) {
        return level == 0 ? 8 : level == 1 ? 2 : 1;
    }

    private static Task take(LinkedHashSet<Task> queue) {
        Task task = queue.removeFirst();
        task.queue = null;
        return task;
    }

    private static void queue(LinkedHashSet<Task> queue, Task task) {
        task.queue = queue;
        queue.add(task);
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
        missing[task.level]--;
        throughput[task.level]++;
    }

    void plan(long now, int maxRadius, LodViewPayload view) {
        // Decay the recent completion count once per tick, including planning ticks.
        for (int i = 0; i < throughput.length; i++) throughput[i] -= throughput[i] / DELIVERY_TICKS;
        radius = Math.min(maxRadius, view.radius());
        var center = player.getEyePosition();
        if (planning != null && planning.isDone()) {
            plan = planning.join();
            planning = null;
            removed = 0;
            unissued = plan.ordered().size();
            for (int i = 1; i < cursor.length; i++) cursor[i] = plan.ends()[i - 1];
            cursor[0] = 0;
        } else if (planning == null && removed == plan.removed().size() && now - plannedAt >= 2) {
            boolean fresh = view.sequence() > lastReport;
            lastReport = view.sequence();
            if (planned == null
                    || plannedView == null
                    || plannedRadius != radius
                    || plannedView.projection().detail() != view.projection().detail()
                    || !plannedView.projection().similar(view.projection())
                    || planned.distanceToSqr(center) >= 16 * 16) {
                // A fresh report remains useful in flight. Only a discontinuity
                // invalidates the last report, and it stays invalid until a new one arrives.
                if (!fresh && plannedView != null) {
                    view = plannedView;
                    if (planned != null
                            && planned.distanceToSqr(center)
                                    > LodView.FEEDBACK_RANGE * LodView.FEEDBACK_RANGE)
                        view =
                                new LodViewPayload(
                                        view.sequence(), radius, view.projection(), new long[0]);
                }
                requestPlan(now, center, radius, view);
            } else if (fresh) {
                var refined = plannedView.refine(view);
                if (refined != plannedView) requestPlan(now, planned, radius, refined);
            }
        }
        // The planner owns the admission snapshot until it returns. Already
        // admitted work keeps running through tick(), even during a long replan.
        if (planning == null) install();
    }

    private void requestPlan(long now, Vec3 center, int distance, LodViewPayload view) {
        for (var it = captured.iterator(); it.hasNext(); ) {
            Task task = it.next();
            if (!captured(task.key)) {
                it.remove();
                enqueue(task);
            }
        }
        plannedAt = now;
        plannedRadius = distance;
        plannedView = view;
        planned = center;
        var started = admitted;
        admitted = new LongArrayList();
        planning =
                CompletableFuture.supplyAsync(
                        () ->
                                planner.plan(
                                        center,
                                        distance,
                                        link,
                                        view.projection(),
                                        view.visibility(),
                                        started),
                        CPU);
    }

    // Admit a bounded window so movement can replace the unissued tail immediately.
    private void install() {
        long deadline = System.nanoTime() + 1_500_000L;
        // Release the very same pages the planner forgot. Client-side distance
        // eviction could otherwise leave a covered server task with no resident page.
        var release = new ArrayList<LodCachePayload.Request>();
        while (removed < plan.removed().size()) {
            var task = tasks.remove(plan.removed().getLong(removed++));
            if (task != null) {
                if (!task.covered) missing[task.level]--;
                dequeue(task);
                active.remove(task);
                captured.remove(task);
                if (task.retryAt != 0) retries.remove(task);
                release.add(new LodCachePayload.Request(task.key));
            }
            if (release.size() == LodCachePayload.MAX_REQUESTS) {
                release(release);
                release.clear();
            }
            if ((removed & 255) == 0 && System.nanoTime() >= deadline) break;
        }
        if (!release.isEmpty()) release(release);
        if (removed < plan.removed().size() || unissued == 0) return;
        // A cache miss takes two round trips: the probe and the data ACK.
        int ping = Math.clamp(player.connection.latency(), 0, 5000);
        int ticks = DELIVERY_TICKS + 2 * Math.ceilDiv(ping, SharedConstants.MILLIS_PER_TICK);
        // Independent, bounded windows. Interleave probes so a never-ending
        // supply of L0 work cannot consume every cache or network slot.
        while (unissued > 0) {
            int before = unissued;
            for (int level = 0; level < cursor.length; level++) {
                int weight = weight(level);
                // Follow recent delivery speed while leaving room to restart an idle level.
                int window = weight * 2 + throughput[level] * ticks / DELIVERY_TICKS;
                int room = Math.min(weight * LodBackend.PAGE_WINDOW, window) - missing[level];
                int count = Math.min(weight, room);
                for (int i = 0; i < count && cursor[level] < plan.ends()[level]; i++) {
                    long key = plan.ordered().getLong(cursor[level]++);
                    var task = new Task(key);
                    tasks.put(key, task);
                    admitted.add(key);
                    missing[level]++;
                    unissued--;
                    enqueue(task);
                }
            }
            if (before == unissued || System.nanoTime() >= deadline) break;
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
            return;
        }
        if (task.queue != null
                || task.ticket != 0
                || task.work != null
                || task.retryAt != 0
                || captured.contains(task)) return;
        queue(!task.checked ? probes : task.level > 0 ? coarse : reads, task);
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
        scheduleReads();
        var deferred = new ArrayList<Task>();
        int limit = LodBackend.PAGE_WINDOW;
        for (int i = 0; i < limit && !coarse.isEmpty() && active.size() < MAX_WORK + limit; i++) {
            var task = take(coarse);
            if (!start(task, true)) deferred.add(task);
        }
        for (var task : deferred) queue(coarse, task);
    }

    private void release(List<LodCachePayload.Request> batch) {
        outbound.accept(
                new LodCachePayload(
                        link.id().toString(), backend.world, epoch, ++nextId, radius, true, batch));
    }

    private void probe(long now) {
        // A smaller server cap or a radius change within a ring may only remove
        // keys. Announce it even when there is nothing new to validate or send.
        if (announcedRadius != radius) {
            if (probes.isEmpty())
                outbound.accept(
                        new LodCachePayload(
                                link.id().toString(),
                                backend.world,
                                epoch,
                                ++nextId,
                                radius,
                                false,
                                List.of()));
            announcedRadius = radius;
        }
        for (int i = 0; i < 4 && checks.size() < 8 && !probes.isEmpty(); i++) {
            long id = ++nextId;
            var batch = new ArrayList<Task>();
            var requests = new ArrayList<LodCachePayload.Request>();
            while (!probes.isEmpty() && requests.size() < LodCachePayload.MAX_REQUESTS) {
                var task = take(probes);
                task.ticket = id;
                batch.add(task);
                backend.prefetch(task.key);
                requests.add(new LodCachePayload.Request(task.key));
            }
            checks.put(id, new Batch(now + 100, batch));
            outbound.accept(
                    new LodCachePayload(
                            link.id().toString(),
                            backend.world,
                            epoch,
                            id,
                            radius,
                            false,
                            requests));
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
            if (cached != null) backend.refine(cached, tasks::containsKey);
            enqueue(task);
        }
    }

    private void scheduleReads() {
        // A full source window can still serve cached sections and join an existing read.
        var deferred = new ArrayList<Task>();
        var joined = new LongOpenHashSet();
        while (!reads.isEmpty() && active.size() < MAX_WORK && deferred.size() < 256) {
            var task = take(reads);
            if (captured(task.key)) {
                cover(task);
                captured.add(task);
                continue;
            }
            int x = SectionPos.x(task.key), z = SectionPos.z(task.key);
            if (!start(task, true)) {
                deferred.add(task);
                continue;
            }
            if (!joined.add(ChunkPos.pack(x, z))) continue;
            int low = link.sourceHeight().minY() >> 4;
            int high = low + link.sourceHeight().height() / 16;
            for (int y = low; y < high && active.size() < MAX_WORK / 2; y++) {
                Task other = tasks.get(SectionPos.asLong(x, y, z));
                if (other != null && other.queue != null && other.checked && !other.resident)
                    start(other, false);
            }
        }
        for (var task : deferred) queue(reads, task);
    }

    private boolean start(Task task, boolean allowStart) {
        var work = backend.request(task.key, LodBackend.Mode.STREAM, allowStart);
        if (work == null) return false;
        task.resident = false;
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
                enqueue(task);
                continue;
            }
            if (task.hash == section.contentHash()) {
                if (!task.covered) backend.refine(section, tasks::containsKey);
                backend.remember(section);
                it.remove();
                task.work = null;
                task.resident = true;
                enqueue(task);
            } else ready.add(task);
        }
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
                                + unissued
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
