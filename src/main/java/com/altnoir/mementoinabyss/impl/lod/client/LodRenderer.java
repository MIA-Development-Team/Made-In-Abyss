package com.altnoir.mementoinabyss.impl.lod.client;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.foundation.concurrent.MiaExecutors;
import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import com.altnoir.mementoinabyss.impl.lod.LodLightLayers;
import com.altnoir.mementoinabyss.impl.lod.LodLink;
import com.altnoir.mementoinabyss.impl.lod.LodView;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodCachePayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodControlPayload;
import java.util.ArrayList;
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
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.client.network.ClientPacketDistributor;
import org.joml.Matrix4f;
import org.joml.Vector4f;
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
    private static long submitNanos;
    private static int budgetBase = LodClipmap.BASE, budgetCooldown;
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
                && MementoInAbyss.CONFIGS.graphsSection.crossDimensionLodEnabled.get();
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
        var client = Minecraft.getInstance();
        boolean enabled = synchronize(client);
        if (crossing != null && crossing.connection.hasClientLoaded()) crossing = null;
        if (enabled) {
            if (budgetCooldown > 0) budgetCooldown--;
            else if (raycaster != null && cameraView != null && raycaster.underPressure(MAPS)) {
                budgetBase = Math.max(LodClipmap.MIN_BASE, cameraView.base() - 64);
                budgetCooldown = 30;
            }
            for (var context : SOURCES.values()) context.clientTick(client, world);
        }
        if (client.getConnection() == null) reportedServerEnabled = null;
        else reportEnabled(enabled);
    }

    static void reportEnabled(boolean enabled) {
        if (reportedServerEnabled == null || reportedServerEnabled != enabled) {
            ClientPacketDistributor.sendToServer(new LodControlPayload(enabled));
            reportedServerEnabled = enabled;
        }
    }

    public static void render(RenderLevelStageEvent.AfterOpaqueBlocks event) {
        var client = Minecraft.getInstance();
        if (!synchronize(client)) return;
        var camera = event.getLevelRenderState().cameraRenderState;
        Matrix4f clip = new Matrix4f(camera.projectionMatrix).mul(camera.viewRotationMatrix);
        var planes = new ArrayList<LodView.Plane>(4);
        try {
            for (int plane :
                    new int[] {
                        Matrix4f.PLANE_NX, Matrix4f.PLANE_PX, Matrix4f.PLANE_NY, Matrix4f.PLANE_PY
                    }) {
                Vector4f value = clip.frustumPlane(plane, new Vector4f());
                planes.add(new LodView.Plane(value.x, value.y, value.z, value.w));
            }
            double scale =
                    Math.clamp(
                            Math.abs(camera.projectionMatrix.m11())
                                    * client.getMainRenderTarget().height
                                    * .5,
                            1,
                            16384);
            cameraView =
                    new LodView(
                            camera.pos.x,
                            camera.pos.y,
                            camera.pos.z,
                            Math.min(scale, budgetBase * LodView.TARGET_CELL_PIXELS * .5),
                            planes);
        } catch (IllegalArgumentException invalidProjection) {
            return;
        }
        submitNanos = 0;
        MAPS.clear();
        LAYERS.clear();
        try {
            for (var context : SOURCES.values()) {
                var layer = context.prepare(camera.pos, cameraView, clip);
                var map = context.getBricks();
                if (map != null) MAPS.add(map);
                if (layer != null) LAYERS.add(layer);
            }
            if (LAYERS.isEmpty()) return;
            long start = System.nanoTime();
            LAYERS.sort(Comparator.comparingInt(LodRaycaster.Layer::minY));
            if (raycaster == null) raycaster = new LodRaycaster();
            raycaster.render(MAPS, LAYERS, event.getModelViewMatrix(), camera.pos);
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
        budgetBase = LodClipmap.BASE;
        budgetCooldown = 0;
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
