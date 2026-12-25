package com.altnoir.mementoinabyss.impl.lod.server;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.foundation.concurrent.MiaExecutors;
import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import com.altnoir.mementoinabyss.impl.lod.LodLightLayers;
import com.altnoir.mementoinabyss.impl.lod.LodLink;
import com.altnoir.mementoinabyss.impl.lod.network.LodCachePayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodDebugPayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodReceiptPayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodViewPayload;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.util.*;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.DimensionArgument;
import net.minecraft.commands.arguments.coordinates.ColumnPosArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Util;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.ServerLevelAccessor;
import net.neoforged.neoforge.network.PacketDistributor;
import org.jspecify.annotations.Nullable;

/** Owns the dimension backends and viewer sessions. Changes from chunk workers enter via the server executor. */
public final class LodServer {
    private static final Map<ServerLevel, LodBackend> backends = new LinkedHashMap<>();
    private static final Map<UUID, Viewer> viewers = new HashMap<>();
    private static final Set<UUID> disabled = new HashSet<>();
    private static long tick;
    private static int rotation;
    private static @Nullable LodPregen pregen;
    private static String lastStatus = "Idle";

    public static boolean isTemporary(ServerLevelAccessor level) {
        return level instanceof LodGenerator.TemporaryWorldGenRegion;
    }

    public static void registerCommands(CommandDispatcher<CommandSourceStack> dispatcher) {
        var radius =
                Commands.argument(
                                "chunkRadius",
                                IntegerArgumentType.integer(0, LodClipmap.MAX_CHUNKS))
                        .executes(LodServer::startPregen);
        var center = Commands.argument("center", ColumnPosArgument.columnPos()).then(radius);
        var target = Commands.argument("dimension", DimensionArgument.dimension()).then(center);
        var command =
                Commands.literal("pregen")
                        .requires(Commands.hasPermission(Commands.LEVEL_ADMINS))
                        .then(Commands.literal("start").then(target))
                        .then(
                                Commands.literal("status")
                                        .executes(context -> report(context.getSource())))
                        .then(
                                Commands.literal("stop")
                                        .executes(context -> stopPregen(context.getSource())));
        dispatcher.register(Commands.literal("mia").then(Commands.literal("lod").then(command)));
    }

    private static int startPregen(CommandContext<CommandSourceStack> context)
            throws CommandSyntaxException {
        var source = context.getSource();
        if (pregen != null
                || !MementoInAbyss.CONFIGS.graphsSection.crossDimensionLodEnabled.get()) {
            source.sendFailure(
                    Component.literal(
                            pregen == null ? "LOD disabled" : "LOD pregen already running"));
            return 0;
        }
        var level = DimensionArgument.getDimension(context, "dimension");
        var center = ColumnPosArgument.getColumnPos(context, "center").toChunkPos();
        int radius = IntegerArgumentType.getInteger(context, "chunkRadius");
        if (Math.max(Math.abs(center.x()), Math.abs(center.z())) + radius >= 1875000) {
            source.sendFailure(Component.literal("Outside world bounds"));
            return 0;
        }
        pregen =
                new LodPregen(
                        level, backends.computeIfAbsent(level, LodBackend::new), center, radius);
        return report(source);
    }

    private static int stopPregen(CommandSourceStack source) {
        if (pregen != null) {
            lastStatus = "Stopped " + pregen.status();
            pregen = null;
        }
        return report(source);
    }

    private static int report(CommandSourceStack source) {
        var message =
                Component.literal("LOD pregen: " + (pregen == null ? lastStatus : pregen.status()));
        source.sendSuccess(() -> message, false);
        return 1;
    }

    private static final class Viewer {
        final ServerPlayer player;
        final ServerLevel level;
        final Map<String, LodStream> streams = new LinkedHashMap<>();
        boolean connected;

        Viewer(ServerPlayer player) {
            this.player = player;
            level = player.level();
            updateLinks();
        }

        void updateLinks() {
            boolean adjacent = LodLink.activeAt(level, player.getX(), player.getZ());
            if (!streams.isEmpty() && connected == adjacent) return;
            connected = adjacent;
            if (!connected) {
                streams.values()
                        .removeIf(
                                stream -> {
                                    if (stream.link.local()) return false;
                                    stream.close();
                                    return true;
                                });
            }
            for (var link : LodLink.views(level, connected)) {
                if (streams.containsKey(link.id().toString())) continue;
                ServerLevel source = level.getServer().getLevel(link.source());
                if (source == null
                        || source.getMinY() != link.sourceHeight().minY()
                        || source.getHeight() != link.sourceHeight().height()) continue;
                var backend = backends.computeIfAbsent(source, LodBackend::new);
                streams.put(
                        link.id().toString(),
                        new LodStream(
                                link,
                                backend,
                                player,
                                packet -> PacketDistributor.sendToPlayer(player, packet)));
            }
        }

        void close() {
            streams.values().forEach(LodStream::close);
        }
    }

    private static boolean active(ServerPlayer player) {
        return player.isAlive() && !disabled.contains(player.getUUID());
    }

    // Bound speculation by actual demand. Queued relights can be waiting for
    // terrain, so their count alone does not tell us whether workers are busy.
    private static int window = 1;
    private static long resumeAt;

    private static int backgroundLimit(MinecraftServer server, int workers, int running) {
        long interval = server.tickRateManager().nanosecondsPerTick();
        if (interval <= 0 || tick < resumeAt) return 0;
        // The smoothed tick cost misses time spent waiting for CPU outside tickServer.
        double load =
                Math.max(
                        server.getCurrentSmoothedTickTime() * 1_000_000.0 / interval,
                        1.0 + (Util.getNanos() - server.getNextTickTime()) / (double) interval);
        var runtime = Runtime.getRuntime();
        boolean pressure = runtime.totalMemory() - runtime.freeMemory() > runtime.maxMemory() * .90;
        if (pressure || load >= 1) {
            window = Math.max(1, window / 2);
            resumeAt = tick + 10;
            return 0;
        }
        // A continuous stream of cheap previews is normal. Keep a small
        // native window while ticks are healthy, even if that queue never empties.
        if (MiaExecutors.backlogged()) {
            int floor = Math.max(1, workers / 2);
            if (tick % 10 == 0) window = Math.max(floor, window / 2);
            return Math.min(window, floor);
        }
        if (tick % 10 == 0) {
            if (load >= .96) window = Math.max(1, window - 1);
            else if (load < .90 && (window < workers || MiaExecutors.activeWorkers() < workers))
                window += load < .70 ? 2 : 1;
        }
        // Keep at most one worker pool's worth of spare work beyond running jobs.
        window = Math.min(window, running + workers);
        return window;
    }

    public static void tick(MinecraftServer server) {
        tick++;
        MiaExecutors.refreshThreadLimit();
        var config = MementoInAbyss.CONFIGS.graphsSection;
        if (!config.crossDimensionLodEnabled.get()) {
            if (!backends.isEmpty() || !viewers.isEmpty()) clear();
            return;
        }
        var ready = new ArrayList<LodStream>();
        var nativeSources = new HashSet<LodBackend>();
        int radius = config.crossDimensionLodViewDistance.get() * 16;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            var viewer = viewers.get(player.getUUID());
            if (viewer == null) continue;
            if (viewer.player != player || viewer.level != player.level() || !active(player)) {
                remove(player);
                continue;
            }
            viewer.updateLinks();
            if (viewer.streams.isEmpty()) continue;
            var anchor = player.getCamera().position();
            // Only this viewer's active dimensions share the coverage barrier.
            int first = ready.size(), stage = 0;
            for (var stream : viewer.streams.values()) {
                if (!stream.hasView(tick, anchor)) continue;
                stage = Math.max(stage, stream.plan(tick, radius, viewer.streams.values()));
                ready.add(stream);
            }
            for (int i = first; i < ready.size(); i++) {
                var stream = ready.get(i);
                stream.stage = stage;
                if (stage == 0) nativeSources.add(stream.backend);
            }
        }

        // Rotate the first viewer to share the source read budget under contention.
        if (!ready.isEmpty()) Collections.rotate(ready, rotation++);
        int workers = MiaExecutors.workerCount();
        int foreground = workers;
        int running = 0;
        for (var backend : backends.values()) {
            backend.tick();
            running += backend.generating();
            foreground -= backend.foreground();
        }
        // Foreground has its own admission budget. New requests never wait behind
        // an entire generation window when the camera moves.
        for (var backend : backends.values()) {
            int before = backend.generating();
            backend.maintain(Math.max(0, foreground), nativeSources.contains(backend));
            int added = backend.generating() - before;
            foreground -= added;
            running += added;
        }
        for (var stream : ready) stream.tick(tick);

        ready.removeIf(stream -> !stream.canImprove());
        int budget =
                ready.isEmpty() && pregen == null ? 0 : backgroundLimit(server, workers, running);
        if (budget > 0) improve(ready, budget, Math.max(0, budget - running));
        if (tick % 20 == 0 && !viewers.isEmpty()) debug(budget);
    }

    private static void improve(List<LodStream> ready, int budget, int spare) {
        int tiles = budget;
        int remaining = ready.size() + (pregen != null ? 1 : 0);
        // Rotate the manual pregen with automatic work even on a single worker.
        if (pregen != null && (tiles > 1 || ready.isEmpty() || tick % remaining == 0)) {
            var backend = pregen.backend;
            int before = backend.generating();
            int share = Math.min(pregen.remainingTiles(), Math.ceilDiv(tiles, remaining));
            var result = pregen.tick(Math.ceilDiv(spare, remaining), share);
            spare -= backend.generating() - before;
            tiles -= share;
            if (result != null) {
                lastStatus = result;
                pregen = null;
                MementoInAbyss.LOGGER.info("LOD pregen: {}", result);
            }
        }
        // Count native admissions in columns. Each stream can also refine
        // several small coarse pages without consuming native column slots.
        int columns = Math.max(0, Math.min(tiles, spare));
        remaining = ready.size();
        for (var stream : ready) {
            if (columns == 0) break;
            int share = Math.ceilDiv(columns, remaining--);
            int before = stream.backend.generating();
            stream.improve(share);
            columns -= stream.backend.generating() - before;
        }
    }

    private static long sampleStart;
    private static int sampleBase;
    private static float columnsPerSecond;

    private static void debug(int budget) {
        int columns = 0, tiles = 0, completed = 0;
        // Count each source once even if it is shared by multiple viewers.
        for (var backend : backends.values()) {
            columns += backend.generating();
            tiles += backend.pendingTiles();
            completed += backend.generated;
        }
        long now = Util.getNanos();
        if (sampleStart == 0 || now - sampleStart >= 5_000_000_000L) {
            columnsPerSecond =
                    sampleStart == 0
                            ? 0
                            : (completed - sampleBase) * 1_000_000_000f / (now - sampleStart);
            sampleBase = completed;
            sampleStart = now;
        }
        var stats =
                new LodDebugPayload.Generation(
                        columns,
                        tiles,
                        budget,
                        MiaExecutors.activeWorkers(),
                        MiaExecutors.workerCount(),
                        columnsPerSecond);
        for (var viewer : viewers.values())
            if (!viewer.streams.isEmpty()) viewer.streams.values().iterator().next().debug(stats);
    }

    public static void markBlockDirty(ServerLevel level, BlockPos pos) {
        invalidate(level, ChunkPos.pack(pos), level.getSectionIndex(pos.getY()), null);
    }

    public static void markLightDirty(
            ServerLevel level, ChunkPos pos, int sectionY, LightLayer layer) {
        invalidate(
                level,
                pos.pack(),
                Math.clamp(sectionY - level.getMinSectionY(), 0, level.getSectionsCount() - 1),
                layer);
    }

    public static void invalidate(ServerLevel level, ChunkPos pos) {
        invalidate(level, pos.pack(), -1, null);
    }

    private static void invalidate(
            ServerLevel level, long key, int index, @Nullable LightLayer layer) {
        var server = level.getServer();
        if (!server.isSameThread()) {
            server.execute(() -> invalidate(level, key, index, layer));
            return;
        }
        var backend = backends.get(level);
        if (backend == null) {
            // Edits made by a command, a machine or a player before the first camera
            // update must also invalidate the persistent pyramid.
            if (index < 0
                    || layer != null
                    || !server.isRunning()
                    || !MementoInAbyss.CONFIGS.graphsSection.crossDimensionLodEnabled.get()) return;
            backend = backends.computeIfAbsent(level, LodBackend::new);
        }
        int first = LodLightLayers.firstAffected(level, key, index, layer);
        backend.invalidate(key, first, index);
        refresh(backend, key, first, index);
        if (layer != null) return;
        var pos = ChunkPos.unpack(key);
        for (int dz = -1; dz <= 1; dz++)
            for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dz == 0) continue;
                long neighbor = ChunkPos.pack(pos.x() + dx, pos.z() + dz);
                if (backend.invalidateNeighbor(neighbor)) refresh(backend, neighbor, 0, -1);
            }
    }

    static void refreshParent(LodBackend backend, long key) {
        for (var viewer : viewers.values())
            for (var stream : viewer.streams.values())
                if (stream.backend == backend) stream.refresh(key);
    }

    private static void refresh(LodBackend backend, long key, int first, int last) {
        for (var viewer : viewers.values())
            for (var stream : viewer.streams.values())
                if (stream.backend == backend) stream.invalidate(key, first, last);
    }

    public static void receiveView(ServerPlayer player, LodViewPayload payload) {
        if (!MementoInAbyss.CONFIGS.graphsSection.crossDimensionLodEnabled.get() || !active(player))
            return;
        // The first camera update can arrive before the first server tick in this dimension.
        var viewer = viewers.get(player.getUUID());
        if (viewer == null || viewer.player != player || viewer.level != player.level()) {
            if (viewer != null) viewer.close();
            viewer = new Viewer(player);
            viewers.put(player.getUUID(), viewer);
        }
        viewer.updateLinks();
        var stream = viewer.streams.get(payload.linkId());
        if (stream != null) stream.view(payload, tick, player.getCamera().position());
    }

    public static void receiveCache(ServerPlayer player, LodCachePayload.Reply reply) {
        var viewer = viewers.get(player.getUUID());
        if (viewer == null || viewer.player != player || viewer.level != player.level()) return;
        var stream = viewer.streams.get(reply.linkId());
        if (stream != null) stream.receive(reply);
    }

    public static void receiveLodReceipt(ServerPlayer player, LodReceiptPayload receipt) {
        var viewer = viewers.get(player.getUUID());
        if (viewer == null || viewer.player != player || viewer.level != player.level()) return;
        var stream = viewer.streams.get(receipt.linkId());
        if (stream != null) stream.receive(receipt, tick);
    }

    public static void setClientActive(ServerPlayer player, boolean enabled) {
        if (enabled) disabled.remove(player.getUUID());
        else {
            disabled.add(player.getUUID());
            remove(player);
        }
    }

    private static void remove(ServerPlayer player) {
        var previous = viewers.remove(player.getUUID());
        if (previous != null) previous.close();
    }

    public static void onPlayerChangedDimension(ServerPlayer player) {
        remove(player);
    }

    public static void onPlayerLeft(ServerPlayer player) {
        remove(player);
        disabled.remove(player.getUUID());
    }

    private static void clear() {
        viewers.values().forEach(Viewer::close);
        viewers.clear();
        window = 1;
        resumeAt = 0;
        sampleStart = 0;
        backends.values().forEach(LodBackend::close);
        backends.clear();
        pregen = null;
        lastStatus = "Idle";
    }

    public static void stop() {
        clear();
        disabled.clear();
    }

    private LodServer() {}
}
