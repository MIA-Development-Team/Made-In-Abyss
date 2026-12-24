package com.altnoir.mementoinabyss.impl.lod.server;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.foundation.concurrent.MiaExecutors;
import com.altnoir.mementoinabyss.impl.lod.LodLink;
import com.altnoir.mementoinabyss.impl.lod.network.LodCachePayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodReceiptPayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodViewPayload;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.neoforged.neoforge.network.PacketDistributor;

/** Owns the dimension backends and viewer sessions. Changes from chunk workers enter via the server executor. */
public final class LodServer {
    private static final int MAX_GENERATING = 2;
    private static final Map<ServerLevel, LodBackend> backends = new LinkedHashMap<>();
    private static final Map<UUID, Viewer> viewers = new HashMap<>();
    private static final Set<UUID> disabled = new HashSet<>();
    private static long tick;
    private static int rotation;

    private static final class Viewer {
        final ServerPlayer player;
        final ServerLevel level;
        final Map<String, LodStream> streams = new LinkedHashMap<>();

        Viewer(ServerPlayer player) {
            this.player = player;
            level = player.level();
            for (var link : LodLink.forTargets(level)) {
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
                                player.connection.getConnection().isMemoryConnection(),
                                packet -> PacketDistributor.sendToPlayer(player, packet)));
            }
        }

        void close() {
            streams.values().forEach(LodStream::close);
        }
    }

    private static boolean active(ServerPlayer player) {
        return player.isAlive()
                && !disabled.contains(player.getUUID())
                && LodLink.activeAt(player.level(), player.getX(), player.getZ());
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
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            var viewer = viewers.get(player.getUUID());
            if (viewer == null) continue;
            if (viewer.player != player || viewer.level != player.level() || !active(player)) {
                remove(player);
                continue;
            }
            if (viewer.streams.isEmpty()) continue;
            if (tick % 20 == 0) viewer.streams.values().iterator().next().debug();
            var anchor = player.getCamera().position();
            for (var stream : viewer.streams.values())
                if (stream.hasView(tick, anchor)) ready.add(stream);
        }

        // Rotate the first viewer to share the source read budget under contention.
        if (!ready.isEmpty()) Collections.rotate(ready, rotation++);
        int slots = MAX_GENERATING;
        for (var backend : backends.values()) {
            backend.tick();
            slots -= backend.generating();
        }
        for (var stream : ready) {
            int before = stream.backend.generating();
            stream.tick(tick, config.crossDimensionLodViewDistance.get() * 16, slots);
            slots -= stream.backend.generating() - before;
        }
    }

    public static void markBlockDirty(ServerLevel level, BlockPos pos) {
        invalidate(level, ChunkPos.pack(pos), level.getSectionIndex(pos.getY()), true);
    }

    public static void markLightDirty(ServerLevel level, ChunkPos pos, int sectionY) {
        invalidate(
                level,
                pos.pack(),
                Math.clamp(sectionY - level.getMinSectionY(), 0, level.getSectionsCount() - 1),
                false);
    }

    public static void invalidate(ServerLevel level, ChunkPos pos) {
        invalidate(level, pos.pack(), -1, true);
    }

    private static void invalidate(ServerLevel level, long key, int index, boolean geometry) {
        var server = level.getServer();
        if (!server.isSameThread()) {
            server.execute(() -> invalidate(level, key, index, geometry));
            return;
        }
        var backend = backends.get(level);
        if (backend == null) return;
        backend.invalidate(key, index);
        refresh(backend, key);
        if (!geometry) return;
        var pos = ChunkPos.unpack(key);
        for (int dz = -1; dz <= 1; dz++)
            for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dz == 0) continue;
                long neighbor = ChunkPos.pack(pos.x() + dx, pos.z() + dz);
                if (backend.invalidateNeighbor(neighbor)) refresh(backend, neighbor);
            }
    }

    private static void refresh(LodBackend backend, long key) {
        for (var viewer : viewers.values())
            for (var stream : viewer.streams.values())
                if (stream.backend == backend) stream.invalidate(key);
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
        backends.values().forEach(LodBackend::close);
        backends.clear();
    }

    public static void stop() {
        clear();
        disabled.clear();
    }

    private LodServer() {}
}
