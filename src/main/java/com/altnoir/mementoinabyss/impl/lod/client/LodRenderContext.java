package com.altnoir.mementoinabyss.impl.lod.client;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.impl.lod.LodLink;
import com.altnoir.mementoinabyss.impl.lod.LodView;
import com.altnoir.mementoinabyss.impl.lod.client.LodRenderer.DebugStats;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload.Section;
import com.altnoir.mementoinabyss.impl.lod.network.LodCachePayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodReceiptPayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodTransfer;
import com.altnoir.mementoinabyss.impl.lod.network.LodViewPayload;
import java.util.ArrayList;
import java.util.List;
import lombok.AccessLevel;
import lombok.Getter;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.client.network.ClientPacketDistributor;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.jspecify.annotations.Nullable;

/** One independent stream per vertical link. Only the ingress mailbox is touched off-thread. */
final class LodRenderContext {
    private static final int RECEIVE_ITEMS_PER_FRAME = 32;
    private static final long PAYLOAD_DRAIN_BUDGET_NANOS = 1_000_000L;
    private static final int MAX_PENDING_PAYLOADS = 256;
    private static final int MAX_PENDING_PAYLOAD_BYTES = 2 * 1024 * 1024;
    private final String linkId;
    private @Nullable LodLink activeRenderLink;
    private Object materialModelSet;
    private LodBrickMap bricks;
    private @Nullable LodCache cache;
    private LodMaterials materials = new LodMaterials();
    private LodRaycaster raycaster;
    private int serverViewRadius;
    private long receiveNanos, submitNanos, frame;
    private boolean failed;

    private final LodIngress INGRESS =
            new LodIngress(MAX_PENDING_PAYLOADS, MAX_PENDING_PAYLOAD_BYTES, 16 * 1024 * 1024);
    private final LodSectionStore SECTION_STORE = new LodSectionStore();
    private long lastReceiveNanos, lastExpiryTick = -1;
    private long clientTick;

    @Getter(AccessLevel.PACKAGE)
    private @Nullable LodView cameraView;

    private @Nullable LodView reportedView;
    private long viewSequence, lastViewTick = Long.MIN_VALUE / 2;
    private int reportedViewRadius;

    DebugStats debugStats() {
        return new DebugStats(
                bricks == null ? 0 : bricks.getCount(),
                bricks == null ? 0 : bricks.stacks.live(),
                bricks == null ? 0 : bricks.mixed.live(),
                raycaster == null ? 0 : raycaster.storageBytes(),
                INGRESS.size(),
                INGRESS.bytes(),
                INGRESS.retainedBytes(),
                materials.pending(),
                serverViewRadius,
                receiveNanos,
                submitNanos);
    }

    public void accept(LodBatchPayload payload, boolean local) {
        INGRESS.offer(payload, local);
    }

    void probe(LodCachePayload batch) {
        var client = Minecraft.getInstance();
        var link = synchronizeLink(client);
        if (link == null || !INGRESS.begin(batch.epoch())) return;
        if (INGRESS.takeReset()) resetStreamData();
        if (cache == null) cache = new LodCache(link, batch.world(), client);
        cache.request(batch);
    }

    boolean seed(LodTransfer transfer, List<Section> sections) {
        if (!SECTION_STORE.seed(transfer, sections)) return false;
        serverViewRadius = transfer.radius();
        publish(transfer, sections);
        return true;
    }

    private void drainPayloads(LodLink activeLink) {
        long started = System.nanoTime();
        lastReceiveNanos = started;
        if (INGRESS.takeReset()) resetStreamData();
        for (int i = 0; i < RECEIVE_ITEMS_PER_FRAME; i++) {
            var rejected = INGRESS.pollRejected();
            if (rejected == null) break;
            if (rejected.linkId().equals(activeLink.id().toString()))
                ClientPacketDistributor.sendToServer(rejected);
        }
        for (int i = 0; i < RECEIVE_ITEMS_PER_FRAME; i++) {
            boolean local = cache != null && cache.publish(this);
            if ((!applyNextNetwork(activeLink) && !local)
                    || System.nanoTime() - started >= PAYLOAD_DRAIN_BUDGET_NANOS) break;
        }
        if (lastExpiryTick != clientTick) {
            lastExpiryTick = clientTick;
            for (var receipt : SECTION_STORE.expire(clientTick))
                ClientPacketDistributor.sendToServer(receipt);
        }
        receiveNanos = System.nanoTime() - started;
    }

    private boolean applyNextNetwork(LodLink link) {
        var poll = INGRESS.poll();
        if (poll.reset()) resetStreamData();
        var payload = poll.payload();
        if (payload == null) return false;
        if (!linkId.equals(payload.transfer().linkId())) return true;
        var t = payload.transfer();
        var height = link.sourceHeight();
        if (t.minY() != height.minY()
                || t.sectionCount() * 16 != height.height()
                || t.displayYOffset() != link.displayYOffset()) {
            ClientPacketDistributor.sendToServer(LodReceiptPayload.of(t, LodReceiptPayload.RESYNC));
            return true;
        }
        serverViewRadius = t.radius();
        var result = SECTION_STORE.accept(payload, clientTick);
        publish(t, result.changed());
        if (cache != null && t.updateCount() > 0 && !result.changed().isEmpty())
            cache.store(t.chunkKey(), result.changed());
        if (result.receipt() != null) ClientPacketDistributor.sendToServer(result.receipt());
        return true;
    }

    private void clearPendingPayloads() {
        INGRESS.clear();
    }

    public void clientTick() {
        clientTick++;
        Minecraft minecraft = Minecraft.getInstance();
        refreshMaterialGeneration(minecraft);
        var link = synchronizeLink(minecraft);
        if (link != null) {
            // Normally serviced once per rendered frame; keep ACK/timeouts alive when rendering is
            // suspended.
            if (System.nanoTime() - lastReceiveNanos >= 50_000_000L) drainPayloads(link);
        } else {
            clearPendingPayloads();
        }
    }

    private void publish(LodTransfer t, List<Section> changes) {
        if (changes.isEmpty()) return;
        if (bricks == null) bricks = new LodBrickMap(t.sectionCount() * 16);
        // A teleport can reuse a directory slot before the corresponding CPU baseline expires.
        if (!t.replacement() && !bricks.contains(t.chunkX(), t.chunkZ()))
            changes = SECTION_STORE.snapshot(t);
        bricks.apply(t.chunkX(), t.chunkZ(), t.replacement(), changes, materials::id);
    }

    private void clearResources(boolean clearIngress) {
        activeRenderLink = null;
        cameraView = reportedView = null;
        reportedViewRadius = serverViewRadius = 0;
        lastViewTick = Long.MIN_VALUE / 2;
        if (clearIngress) clearPendingPayloads();
        resetStreamData();
        receiveNanos = submitNanos = 0;
        materialModelSet = null;
    }

    private @Nullable LodLink synchronizeLink(Minecraft minecraft) {
        var link = currentLink(minecraft);
        if (activeRenderLink != null && !activeRenderLink.equals(link))
            clearResources(link == null);
        activeRenderLink = link;
        return link;
    }

    public void disconnect() {
        failed = false;
        clearResources(true);
    }

    private void refreshMaterialGeneration(Minecraft minecraft) {
        Object currentModelSet = minecraft.getModelManager().getBlockStateModelSet();
        if (materialModelSet == null) {
            materialModelSet = currentModelSet;
        } else if (materialModelSet != currentModelSet) {
            materialModelSet = currentModelSet;
            onResourceReload();
        }
    }

    public void onResourceReload() {
        materials.reload();
        failed = false;
    }

    private void resetStreamData() {
        if (cache != null) cache.close();
        cache = null;
        SECTION_STORE.clear();
        if (raycaster != null) raycaster.close();
        raycaster = null;
        bricks = null;
        materials = new LodMaterials();
    }

    private @Nullable LodLink currentLink(Minecraft minecraft) {
        var level = minecraft.level;
        var player = minecraft.player;
        if (minecraft.getConnection() == null
                || LodRaycaster.unavailableReason != null
                || failed
                || !lodEnabled()
                || level == null
                || player == null
                || !LodLink.activeAt(level, player.getX(), player.getZ())) return null;
        for (var link : LodLink.forTargets(level))
            if (link.id().toString().equals(linkId)) return link;
        return null;
    }

    void render(RenderLevelStageEvent.AfterOpaqueBlocks event) {
        var minecraft = Minecraft.getInstance();
        var level = minecraft.level;
        var link = synchronizeLink(minecraft);
        if (level == null || link == null) return;
        Vec3 camera = event.getLevelRenderState().cameraRenderState.pos;
        updateCameraView(event);
        drainPayloads(link);
        submitNanos = 0;
        if (bricks == null) return;
        if (++frame % 20 == 0) evictFarColumns(camera, link);
        if (bricks.getCount() == 0) return;
        var height = link.sourceHeight();
        int offset = link.displayYOffset();
        if (cameraView != null
                && !cameraView.seesLayer(
                        height.minY() + offset, height.maxY() + offset, serverViewRadius)) return;
        long start = System.nanoTime();
        materials.prepare(level, link.sourceType().cardinalLightType().get());
        try {
            if (raycaster == null) raycaster = new LodRaycaster(bricks, materials);
            raycaster.render(level, link, event.getModelViewMatrix(), camera, serverViewRadius);
        } catch (IllegalStateException failure) {
            MementoInAbyss.LOGGER.error("Disabling cross-dimension LOD for {}", linkId, failure);
            failed = true;
            clearResources(true);
        }
        submitNanos = System.nanoTime() - start;
    }

    private void evictFarColumns(Vec3 camera, LodLink link) {
        double radius = serverViewRadius + 10 * 16;
        double y = link.sourceHeight().minY() + link.displayYOffset();
        double dy =
                Math.max(0, Math.max(y - camera.y, camera.y - y - link.sourceHeight().height()));
        SECTION_STORE.retain(
                key -> {
                    int x = ChunkPos.getX(key), z = ChunkPos.getZ(key);
                    double dx = Math.max(0, Math.abs(x * 16.0 + 8 - camera.x) - 8);
                    double dz = Math.max(0, Math.abs(z * 16.0 + 8 - camera.z) - 8);
                    if (dx * dx + dy * dy + dz * dz <= radius * radius) return true;
                    bricks.remove(x, z);
                    return false;
                });
    }

    private void updateCameraView(RenderLevelStageEvent.AfterOpaqueBlocks event) {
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
                                    * Minecraft.getInstance().getMainRenderTarget().height
                                    * .5,
                            1,
                            16384);
            cameraView = new LodView(camera.pos.x, camera.pos.y, camera.pos.z, scale, planes);
        } catch (IllegalArgumentException invalidProjection) {
            return; // An invalid transient camera matrix must never enter the network selection
            // state.
        }
        if (clientTick - lastViewTick < 2) return;
        int radius = MementoInAbyss.CONFIGS.graphsSection.crossDimensionLodViewDistance.get() * 16;
        if (radius != reportedViewRadius
                || cameraView.materiallyDifferent(reportedView)
                || clientTick - lastViewTick >= 20) {
            LodRenderer.reportEnabled(true);
            ClientPacketDistributor.sendToServer(
                    new LodViewPayload(linkId, ++viewSequence, radius, cameraView));
            reportedViewRadius = radius;
            reportedView = cameraView;
            lastViewTick = clientTick;
        }
    }

    private boolean lodEnabled() {
        return MementoInAbyss.CONFIGS.graphsSection.crossDimensionLodEnabled.get();
    }

    LodRenderContext(String linkId) {
        this.linkId = linkId;
    }

    boolean running() {
        return activeRenderLink != null;
    }
}
