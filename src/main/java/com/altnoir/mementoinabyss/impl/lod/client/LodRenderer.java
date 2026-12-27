package com.altnoir.mementoinabyss.impl.lod.client;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.compat.iris.IrisRenderCompat;
import com.altnoir.mementoinabyss.foundation.concurrent.MiaExecutors;
import com.altnoir.mementoinabyss.impl.lod.LodLightLayers;
import com.altnoir.mementoinabyss.impl.lod.LodLink;
import com.altnoir.mementoinabyss.impl.lod.LodView;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodCachePayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodControlPayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodViewPayload;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import lombok.AccessLevel;
import lombok.Getter;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.client.network.ClientPacketDistributor;
import org.joml.Matrix4f;
import org.jspecify.annotations.Nullable;

/** Ownership follows the source dimension. Link IDs only route packets for the current viewer. */
public final class LodRenderer {
    private static final Map<ResourceKey<Level>, LodRenderContext> SOURCES = new LinkedHashMap<>();
    private static final Map<String, LodRenderContext> ROUTES = new ConcurrentHashMap<>();
    private static final LodRenderContext EMPTY = new LodRenderContext();
    private static Boolean reportedServerEnabled;
    private static ClientLevel viewer;
    private static boolean connected;
    private static boolean failed;
    private static @Nullable LodRaycaster raycaster;
    private static long submitNanos, lastFrame, lastDrain;
    private static long frameNanos = 16_666_667L;
    private static int detail = 100, quietTicks, firstSource;
    private static long tick, sequence, reportedAt;
    private static @Nullable LodViewPayload reported;
    private static @Nullable LodView lastView;
    private static final List<LodBrickMap> MAPS = new ArrayList<>(LodRaycaster.MAX_LAYERS);
    private static final List<LodRaycaster.Layer> LAYERS = new ArrayList<>(LodRaycaster.MAX_LAYERS);

    @Getter(AccessLevel.PACKAGE)
    private static @Nullable LodView cameraView;

    private static LocalPlayer crossing;
    private static boolean positioned;
    private static UUID world;
    private static LodRenderContext local;
    private static List<LodLink> links = List.of();

    private static boolean enabled() {
        return !failed
                && LodRaycaster.unavailableReason == null
                && MementoInAbyss.CONFIGS.graphsSection.crossDimensionLodEnabled.get()
                && (!IrisRenderCompat.shaders() || IrisRenderCompat.lod() != null);
    }

    public static boolean isActive() {
        return local != null && viewer == Minecraft.getInstance().level && enabled();
    }

    public static int requestedRadius() {
        return MementoInAbyss.CONFIGS.graphsSection.crossDimensionLodViewDistance.get() * 16;
    }

    private static boolean synchronize(Minecraft client) {
        var level = client.level;
        var player = client.player;
        if (level == null
                || player == null
                || player.level() != level
                || client.getConnection() == null) return false;
        if (!enabled()) {
            if (viewer != null) clear();
            return false;
        }
        boolean adjacent = LodLink.activeAt(level, player.getX(), player.getZ());
        if (viewer != level || connected != adjacent) {
            boolean changedLevel = viewer != level;
            if (changedLevel && raycaster != null) raycaster.invalidate();
            reported = null;
            viewer = level;
            connected = adjacent;
            links = LodLink.views(level, connected);
            ROUTES.clear();
            var needed = new HashSet<ResourceKey<Level>>();
            for (var link : links) {
                needed.add(link.source());
                var source =
                        SOURCES.computeIfAbsent(link.source(), ignored -> new LodRenderContext());
                if (changedLevel || !link.local()) source.bind(link);
                ROUTES.put(link.id().toString(), source);
            }
            local = SOURCES.get(level.dimension());
            SOURCES.entrySet()
                    .removeIf(
                            entry -> {
                                if (needed.contains(entry.getKey())) return false;
                                entry.getValue().disconnect();
                                return true;
                            });
        }
        return local != null;
    }

    private static LodRenderContext primary() {
        return local == null ? EMPTY : local;
    }

    public static DebugStats debugStats() {
        return primary().debugStats(raycaster == null ? 0 : raycaster.storageBytes(), submitNanos);
    }

    static String cacheStatus() {
        long hits = 0, reads = 0;
        int staged = 0;
        for (var context : SOURCES.values()) {
            var cache = context.getCache();
            if (cache == null) continue;
            hits += cache.getHits();
            reads += cache.getReads();
            staged += cache.getOutstanding();
        }
        return "LOD disk cache (all sources) "
                + hits
                + "/"
                + reads
                + " hits, "
                + staged
                + " pending";
    }

    public static void accept(LodBatchPayload payload, boolean memoryConnection) {
        var context = ROUTES.get(payload.linkId());
        if (context != null) context.accept(payload, memoryConnection);
    }

    public static void probe(LodCachePayload batch) {
        var context = ROUTES.get(batch.linkId());
        if (context == null || viewer != Minecraft.getInstance().level) return;
        if (world == null) world = batch.world();
        if (world.equals(batch.world())) context.probe(batch);
    }

    // Minecraft has installed the destination level, but handleRespawn still owns the old player.
    public static boolean switchingSource() {
        var client = Minecraft.getInstance();
        return viewer != null
                && client.level != null
                && client.level != viewer
                && client.player != null
                && client.player.level() == viewer
                && client.level.dimension() != viewer.dimension()
                && SOURCES.containsKey(client.level.dimension());
    }

    // Called while vanilla still has the old player, immediately before its forced loading frame.
    public static boolean beginCrossing(
            LocalPlayer next, @Nullable ResourceKey<Level> from, @Nullable ResourceKey<Level> to) {
        crossing = null;
        positioned = false;
        var old = Minecraft.getInstance().player;
        if (old == null
                || viewer == null
                || old.level() != viewer
                || from != viewer.dimension()
                || to == null) return false;
        var context = SOURCES.get(to);
        if (context == null || !context.approaching(old.chunkPosition(), old.getY())) return false;
        for (var link : links) {
            if (link.source() != to) continue;
            next.setPos(old.getX(), link.sourceY(old.getY()), old.getZ());
            next.setOldPosAndRot(next.position(), old.getYRot(), old.getXRot());
            crossing = next;
            return true;
        }
        return false;
    }

    public static void positioned(@Nullable LocalPlayer player) {
        if (player != null && player == crossing) positioned = true;
    }

    public static boolean isCrossing(LocalPlayer player) {
        return player == crossing;
    }

    public static boolean collisionReady(LocalPlayer player) {
        if (!positioned) return false;
        // Never use the reduced voxel palette for collision. Check the next swept player bounds.
        var bounds = player.getBoundingBox().expandTowards(player.getDeltaMovement()).inflate(.01);
        int x0 = (int) Math.floor(bounds.minX) >> 4, x1 = (int) Math.floor(bounds.maxX) >> 4;
        int z0 = (int) Math.floor(bounds.minZ) >> 4, z1 = (int) Math.floor(bounds.maxZ) >> 4;
        if (x1 - x0 > 2 || z1 - z0 > 2) return false;
        for (int x = x0; x <= x1; x++)
            for (int z = z0; z <= z1; z++)
                if (player.level().getChunkSource().getChunk(x, z, false) == null) return false;
        return true;
    }

    public static void changed(ClientLevel level, long key, int index, @Nullable LightLayer layer) {
        var client = Minecraft.getInstance();
        if (!client.isSameThread()) {
            client.execute(() -> changed(level, key, index, layer));
            return;
        }
        if (viewer == level && local != null)
            local.invalidate(key, LodLightLayers.firstAffected(level, key, index, layer), index);
    }

    public static void clientTick() {
        MiaExecutors.refreshThreadLimit();
        IrisRenderCompat.syncLodConfig();
        var client = Minecraft.getInstance();
        boolean enabled = synchronize(client);
        if (crossing != null && crossing.connection.hasClientLoaded()) crossing = null;
        if (enabled) {
            tick++;
            if (raycaster != null) updateDetail(raycaster.pressure(MAPS));
            for (var context : SOURCES.values()) context.clientTick(client);
            // Continue servicing a stream behind loading screens without charging
            // a second budget on normal frames.
            if (System.nanoTime() - lastDrain > 100_000_000L) drain(1_000_000L, null);
        }
        if (client.getConnection() == null) reportedServerEnabled = null;
        else reportEnabled(enabled);
    }

    // Use spare frame time when capped and keep draining at a lower rate when
    // busy. Clamp pauses and share a single time allowance across dimensions.
    private static long frameBudget(Minecraft client) {
        long now = System.nanoTime();
        if (lastFrame != 0) {
            long interval = Math.clamp(now - lastFrame, 4_000_000L, 50_000_000L);
            frameNanos += (interval - frameNanos) / 8;
        }
        lastFrame = now;
        long spare = Math.max(0L, frameNanos - client.getFrameTimeNs());
        // Reserve 1.25% of the frame plus 2.5% of the slack for the CPU side.
        // Uploading the resulting dirty ranges still costs time later in the frame.
        return Math.clamp(frameNanos / 80 + spare / 40, 250_000L, 2_000_000L);
    }

    private static void drain(long budget, @Nullable Vec3 eye) {
        lastDrain = System.nanoTime();
        // Rotate only the service order. The shared GPU buffer layout stays stable.
        int size = links.size(), pending = 0;
        for (var context : SOURCES.values()) if (context.hasPendingPages()) pending++;
        for (int i = 0; i < size; i++) {
            var link = links.get((firstSource + i) % size);
            var context = SOURCES.get(link.source());
            // Idle sources still update their plans but need no reserved share.
            int shares = Math.max(1, pending);
            if (context.hasPendingPages()) pending--;
            long start = System.nanoTime();
            context.drainPayloads(Math.max(0, budget) / shares, eye, reported);
            budget -= System.nanoTime() - start;
        }
        if (++firstSource >= size) firstSource = 0;
    }

    private static void updateDetail(double load) {
        if (quietTicks < 0) {
            quietTicks++;
        } else if (load > 1) {
            // Drain released pages first. A burst of retirements during travel
            // should not lower the quality of the entire active view.
            boolean draining =
                    SOURCES.values().stream().anyMatch(LodRenderContext::hasPendingReleases);
            if (!draining) detail = Math.max(1, (int) (detail * .80));
            quietTicks = draining ? -1 : -30;
        } else if (detail < 100 && load < .65) {
            if (++quietTicks >= 40) {
                detail = Math.min(100, detail + 10);
                quietTicks = 0;
            }
        } else quietTicks = 0;
    }

    static void reportEnabled(boolean enabled) {
        if (reportedServerEnabled == null || reportedServerEnabled != enabled) {
            ClientPacketDistributor.sendToServer(new LodControlPayload(enabled));
            reportedServerEnabled = enabled;
        }
    }

    static long budgetBytes() {
        return raycaster == null ? 0 : raycaster.budgetBytes();
    }

    static boolean overBudget() {
        return quietTicks < 0 || (raycaster != null && raycaster.overBudget());
    }

    static boolean full() {
        if (raycaster == null) return false;
        long bricks = 0, directory = 0, tints = 0;
        for (var context : SOURCES.values()) {
            var map = context.getBricks();
            if (map == null) continue;
            bricks += (long) map.mixed.live() * map.mixed.stride;
            directory += (long) map.directory.live() * map.directory.stride;
            tints += (long) map.tints.live() * map.tints.stride;
        }
        return raycaster.full(4L * Math.max(bricks, Math.max(directory, tints)));
    }

    private static void reportView(LodView view) {
        if (reported != null && tick - reportedAt < 2) return;
        int radius = requestedRadius();
        var sample = raycaster == null ? null : raycaster.visibility();
        long[] visible = null;
        // The GPU reports the previous frame. Keep its camera rows with its
        // depth bands, even when the player has already turned away.
        if (sample != null
                && sample.view().projection().detail() == detail
                && sample.view().within(view, LodView.FEEDBACK_RANGE)) {
            view = sample.view();
            visible = sample.bands();
        }
        if (reported != null && lastView != null) {
            boolean sameView = view.near(lastView, 32);
            // A turn can get here before the asynchronous depth sample. Wait for the
            // matching mask instead of sending a discovery-only view on every turn.
            if (radius == reported.radius()
                    && detail == reported.projection().detail()
                    && tick - reportedAt < 20
                    && (visible == null
                            || (sameView && Arrays.equals(visible, reported.visibility())))) return;
            if (visible == null && sameView) visible = reported.visibility();
        }
        if (visible == null) visible = new long[0];
        reportEnabled(true);
        reported = new LodViewPayload(++sequence, radius, view.projection(), visible);
        ClientPacketDistributor.sendToServer(reported);
        reportedAt = tick;
        lastView = view;
    }

    public static void render(RenderLevelStageEvent.AfterOpaqueBlocks event) {
        if (IrisRenderCompat.shadowPass()) return;
        var client = Minecraft.getInstance();
        if (!synchronize(client)) return;
        var camera = event.getLevelRenderState().cameraRenderState;
        Matrix4f clip = new Matrix4f(camera.projectionMatrix).mul(camera.viewRotationMatrix);
        try {
            var target = client.getMainRenderTarget();
            double scale =
                    .5
                            * Math.max(
                                    Math.abs(camera.projectionMatrix.m00()) * target.width,
                                    Math.abs(camera.projectionMatrix.m11()) * target.height);
            var projection =
                    new LodView.Projection(
                            new Vec3(clip.m00(), clip.m10(), clip.m20()),
                            new Vec3(clip.m01(), clip.m11(), clip.m21()),
                            new Vec3(clip.m03(), clip.m13(), clip.m23()),
                            (float) scale,
                            detail);
            cameraView = new LodView(camera.pos.x, camera.pos.y, camera.pos.z, projection);
        } catch (IllegalArgumentException invalidProjection) {
            if (raycaster != null) raycaster.invalidate();
            return;
        }
        submitNanos = 0;
        MAPS.clear();
        LAYERS.clear();
        try {
            reportView(cameraView);
            drain(frameBudget(client), camera.pos);
            for (var context : SOURCES.values()) {
                var layer = context.prepare(camera.pos, cameraView, clip);
                var map = context.getBricks();
                if (map != null) MAPS.add(map);
                if (layer != null) LAYERS.add(layer);
            }
            if (LAYERS.isEmpty()) {
                if (raycaster != null) raycaster.invalidate();
                return;
            }
            long start = System.nanoTime();
            LAYERS.sort(Comparator.comparingInt(LodRaycaster.Layer::minY));
            if (raycaster == null) raycaster = new LodRaycaster();
            raycaster.render(MAPS, LAYERS, event.getModelViewMatrix(), camera.pos, cameraView);
            submitNanos = System.nanoTime() - start;
        } catch (IllegalStateException failure) {
            MementoInAbyss.LOGGER.error("Disabling LOD", failure);
            failed = true;
            clear();
        }
    }

    private static void clear() {
        if (raycaster != null) raycaster.close();
        raycaster = null;
        submitNanos = 0;
        MAPS.clear();
        LAYERS.clear();
        ROUTES.clear();
        for (var context : SOURCES.values()) context.disconnect();
        SOURCES.clear();
        crossing = null;
        local = null;
        cameraView = null;
        detail = 100;
        lastFrame = lastDrain = 0;
        firstSource = 0;
        frameNanos = 16_666_667L;
        quietTicks = 0;
        reported = null;
        lastView = null;
        viewer = null;
        links = List.of();
    }

    public static void disconnect() {
        failed = false;
        reportedServerEnabled = null;
        world = null;
        clear();
    }

    public static void onResourceReload() {
        failed = false;
        for (var context : SOURCES.values()) context.onResourceReload();
    }

    public record DebugStats(
            int sections,
            int coarse,
            int tintGrids,
            int mixed,
            long storageBytes,
            int pendingPayloads,
            int pendingPayloadBytes,
            int pendingArrayBytes,
            int pendingMaterials,
            int viewRadius,
            long receiveNanos,
            long submitNanos) {}

    private LodRenderer() {}
}
