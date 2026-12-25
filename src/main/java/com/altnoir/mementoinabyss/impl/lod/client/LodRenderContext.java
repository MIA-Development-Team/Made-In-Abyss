package com.altnoir.mementoinabyss.impl.lod.client;

import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import com.altnoir.mementoinabyss.impl.lod.LodLink;
import com.altnoir.mementoinabyss.impl.lod.LodView;
import com.altnoir.mementoinabyss.impl.lod.client.LodRaycaster.Layer;
import com.altnoir.mementoinabyss.impl.lod.client.LodRenderer.DebugStats;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload.Section;
import com.altnoir.mementoinabyss.impl.lod.network.LodCachePayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodReceiptPayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodViewPayload;
import com.mojang.blaze3d.textures.GpuTextureView;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import java.util.List;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.Lightmap;
import net.minecraft.client.renderer.state.LightmapRenderState;
import net.minecraft.core.SectionPos;
import net.minecraft.util.ARGB;
import net.minecraft.world.attribute.EnvironmentAttributeSystem;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.network.ClientPacketDistributor;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;

/** One resident BrickMap per source, independent of the current network stream. Only the ingress mailbox is touched off-thread. */
final class LodRenderContext {
    private static final int RECEIVE_ITEMS_PER_FRAME = 32;
    private static final long PAYLOAD_DRAIN_BUDGET_NANOS = 1_000_000L;
    private static final int MAX_PENDING_PAYLOADS = 256;
    private static final int MAX_PENDING_PAYLOAD_BYTES = 2 * 1024 * 1024;
    private String linkId;
    private LodLink link;
    private LodCapture capture;
    private long coverageTick = -1;
    private Object materialModelSet;

    @Getter(AccessLevel.PACKAGE)
    private @Nullable LodBrickMap bricks;

    private @Nullable LodCache cache;
    private LodMaterials materials = new LodMaterials();
    private @Nullable Lightmap sourceLightmap;
    private @Nullable EnvironmentAttributeSystem environment;
    private final LightmapRenderState lighting = new LightmapRenderState();

    private int serverViewRadius;
    private long receiveNanos;

    private final LodIngress INGRESS =
            new LodIngress(MAX_PENDING_PAYLOADS, MAX_PENDING_PAYLOAD_BYTES, 16 * 1024 * 1024);
    private final Long2LongOpenHashMap published = new Long2LongOpenHashMap();
    private long lastReceiveNanos;
    private long clientTick;

    private @Nullable LodView reportedView;
    private long viewSequence, lastViewTick = Long.MIN_VALUE / 2;
    private int reportedViewRadius;

    DebugStats debugStats(long storageBytes, long submitNanos) {
        return new DebugStats(
                bricks == null ? 0 : bricks.getCount(),
                bricks == null ? 0 : bricks.getCoarseCount(),
                bricks == null ? 0 : bricks.tints.live(),
                bricks == null ? 0 : bricks.mixed.live(),
                storageBytes,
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

    void bind(LodLink next) {
        if (link != null && !link.sourceHeight().equals(next.sourceHeight())) disconnect();
        INGRESS.clear();
        resetStream();
        reportedView = null;
        reportedViewRadius = 0;
        lastViewTick = Long.MIN_VALUE / 2;
        if (bricks != null && !next.local()) bricks.clearCoverage();
        link = next;
        linkId = next.id().toString();
        capture = next.local() ? new LodCapture() : null;
        coverageTick = -1;
        if (serverViewRadius == 0) serverViewRadius = LodLink.CAPTURE_RADIUS * 16;
    }

    void invalidate(long key, int first, int last) {
        if (capture != null) capture.invalidate(key, first, last);
    }

    void captured(List<Section> sections) {
        for (var section : sections) apply(section);
        if (cache != null) cache.store(sections);
    }

    void probe(LodCachePayload batch) {
        if (!INGRESS.begin(batch.epoch())) return;
        serverViewRadius = batch.radius();
        if (INGRESS.takeReset()) resetStream();
        if (cache == null) cache = new LodCache(link, batch.world(), Minecraft.getInstance());
        if (!batch.requests().isEmpty()) cache.request(batch, bricks);
    }

    void seed(long id, Section section) {
        // A slow disk response must never overwrite a newer network packet.
        if (published.get(section.key()) < id) publish(id, section);
    }

    private void drainPayloads(LodLink activeLink) {
        long started = System.nanoTime();
        lastReceiveNanos = started;
        if (INGRESS.takeReset()) resetStream();
        for (int i = 0; i < RECEIVE_ITEMS_PER_FRAME; i++) {
            var rejected = INGRESS.pollRejected();
            if (rejected == null) break;
            if (rejected.linkId().equals(activeLink.id().toString()))
                ClientPacketDistributor.sendToServer(rejected);
        }
        for (int i = 0; i < RECEIVE_ITEMS_PER_FRAME; i++) {
            boolean local = cache != null && cache.publish(this);
            boolean packet = applyNextNetwork(activeLink);
            boolean captured =
                    capture != null && capture.publish(Minecraft.getInstance().level, this);
            if ((!local && !packet && !captured)
                    || System.nanoTime() - started >= PAYLOAD_DRAIN_BUDGET_NANOS) break;
        }
        receiveNanos = System.nanoTime() - started;
    }

    private boolean applyNextNetwork(LodLink link) {
        var poll = INGRESS.poll();
        if (poll.reset()) resetStream();
        var payload = poll.payload();
        if (payload == null) return false;
        if (!linkId.equals(payload.linkId())) return true;
        var height = link.sourceHeight();
        for (var section : payload.sections()) {
            if (!section.validFor(height.minY() >> 4, height.height() / 16)) {
                ClientPacketDistributor.sendToServer(LodReceiptPayload.of(payload, false));
                return true;
            }
        }
        for (var section : payload.sections()) publish(payload.id(), section);
        if (cache != null) cache.store(payload.sections());
        ClientPacketDistributor.sendToServer(LodReceiptPayload.of(payload, true));
        return true;
    }

    void clientTick(Minecraft client, @Nullable UUID world) {
        clientTick++;
        refreshMaterialGeneration(client);
        if (capture != null) {
            if (world != null && cache == null) {
                cache = new LodCache(link, world, client);
                capture.invalidateAll();
            }
            if (reportedView != null)
                capture.tick(
                        client.level,
                        client.player.chunkPosition(),
                        reportedView,
                        Math.min(reportedViewRadius, reportedView.base()));
        }
        if (System.nanoTime() - lastReceiveNanos >= 50_000_000L) drainPayloads(link);
        if (bricks != null && clientTick % 20 == 0)
            evictFarSections(client.player.position(), link);
    }

    private void publish(long id, Section section) {
        published.put(section.key(), id);
        apply(section);
        if (capture != null && LodClipmap.level(section.key()) == 0)
            capture.invalidateSection(section.key());
    }

    private void apply(Section section) {
        var height = link.sourceHeight();
        if (bricks == null)
            bricks = new LodBrickMap(height.minY() >> 4, height.height(), materials.table);
        bricks.apply(section, materials, Minecraft.getInstance().level);
        if (link.local() && LodClipmap.level(section.key()) == 0) coverageTick = -1;
    }

    void disconnect() {
        INGRESS.clear();
        resetStream();
        capture = null;
        if (sourceLightmap != null) sourceLightmap.close();
        sourceLightmap = null;
        environment = null;
        bricks = null;
        serverViewRadius = 0;
        materials = new LodMaterials();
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
    }

    private void resetStream() {
        if (cache != null) cache.close();
        cache = null;
        published.clear();
    }

    @Nullable Layer prepare(Vec3 camera, LodView cameraView, Matrix4fc clip) {
        var minecraft = Minecraft.getInstance();
        var level = minecraft.level;
        if (level == null) return null;
        reportView(cameraView);
        drainPayloads(link);
        if (bricks == null || bricks.getCount() == 0) return null;
        int radius = Math.min(serverViewRadius, LodRenderer.requestedRadius());
        if (link.local() && coverageTick != clientTick) {
            bricks.updateCoverage(
                    minecraft.player,
                    minecraft.levelRenderer,
                    minecraft.options.getEffectiveRenderDistance());
            coverageTick = clientTick;
        }
        var height = link.sourceHeight();
        int offset = link.displayYOffset();
        int minY = height.minY() + offset, maxY = height.maxY() + offset;
        if (!cameraView.seesLayer(minY, maxY, radius) || !facesLayer(clip, camera.y, minY, maxY))
            return null;
        materials.prepare(level, link.sourceType().cardinalLightType().get());
        var lightmap =
                lightmap(
                        level,
                        link.sourceType(),
                        new Vec3(camera.x, link.sourceY(camera.y), camera.z));
        return new Layer(
                bricks,
                minY,
                height.height(),
                radius,
                cameraView.base(),
                link.detailRadius(camera.x, camera.z),
                lightmap);
    }

    // Use the source dimension's own clock tracks and lighting attributes, including when
    // looking back up at the overworld from a fixed-time dimension.
    private GpuTextureView lightmap(ClientLevel level, DimensionType source, Vec3 pos) {
        var mc = Minecraft.getInstance();
        var current = mc.gameRenderer.getGameRenderState().lightmapRenderState;
        if (sourceLightmap == null || environment == null) {
            var builder =
                    EnvironmentAttributeSystem.builder().addConstantLayer(source.attributes());
            var clocks = level.clockManager();
            source.timelines().forEach(timeline -> builder.addTimelineLayer(timeline, clocks));
            environment = builder.build();
            sourceLightmap = new Lightmap();
        } else if (!current.needsUpdate) return sourceLightmap.getTextureView();
        environment.invalidateTickCache();
        lighting.skyLightColor =
                ARGB.vector3fFromRGB24(
                        environment.getValue(EnvironmentAttributes.SKY_LIGHT_COLOR, pos));
        lighting.skyFactor = environment.getValue(EnvironmentAttributes.SKY_LIGHT_FACTOR, pos);
        lighting.blockLightTint =
                ARGB.vector3fFromRGB24(
                        environment.getValue(EnvironmentAttributes.BLOCK_LIGHT_TINT, pos));
        lighting.ambientColor =
                ARGB.vector3fFromRGB24(
                        environment.getValue(EnvironmentAttributes.AMBIENT_LIGHT_COLOR, pos));
        lighting.needsUpdate = true;
        lighting.blockFactor = current.blockFactor;
        lighting.brightness = current.brightness;
        lighting.darknessEffectScale = current.darknessEffectScale;
        lighting.nightVisionEffectIntensity = current.nightVisionEffectIntensity;
        lighting.nightVisionColor =
                ARGB.vector3fFromRGB24(
                        environment.getValue(EnvironmentAttributes.NIGHT_VISION_COLOR, pos));
        lighting.bossOverlayWorldDarkening = current.bossOverlayWorldDarkening;
        sourceLightmap.render(lighting);
        return sourceLightmap.getTextureView();
    }

    // A horizontal layer behind all four corner rays can still be in the prefetch window.
    // Keep streaming it without copying scene depth or dispatching a fullscreen pass.
    private static boolean facesLayer(Matrix4fc clip, double y, int minY, int maxY) {
        if (y >= minY - 1 && y <= maxY + 1) return true;
        int side = y < minY ? 1 : -1;
        var direction = new Vector3f();
        for (int i = 0; i < 4; i++) {
            clip.frustumRayDir(i & 1, i >> 1, direction);
            if (side * direction.y >= -1e-5f) return true;
        }
        return false;
    }

    private void evictFarSections(Vec3 camera, LodLink link) {
        int minY = link.sourceHeight().minY();
        double cy = link.sourceY(camera.y) - minY;
        int radius = Math.min(serverViewRadius, LodRenderer.requestedRadius());
        int base = reportedView == null ? LodClipmap.BASE : reportedView.base();
        int detail = link.detailRadius(camera.x, camera.z);
        bricks.retain(
                key -> {
                    int level = LodClipmap.level(key);
                    if (level >= LodClipmap.levels(radius, base)) return false;
                    int span = LodClipmap.span(level);
                    double reach = LodClipmap.reach(radius, base, level) + Math.max(96, span * 3);
                    double dx = (SectionPos.x(key) + .5) * span - camera.x;
                    double dy = (LodClipmap.y(key, minY >> 4) + .5) * span - cy;
                    double dz = (SectionPos.z(key) + .5) * span - camera.z;
                    if (LodClipmap.inDetail(
                            detail,
                            span,
                            (SectionPos.x(key) + .5) * span,
                            (SectionPos.z(key) + .5) * span))
                        reach = radius + Math.max(96, span * 3);
                    return dx * dx + dy * dy + dz * dz <= reach * reach;
                });
        published.keySet().removeIf((long key) -> !bricks.hasSection(key));
    }

    private void reportView(LodView cameraView) {
        if (clientTick - lastViewTick < 2) return;
        int radius = LodRenderer.requestedRadius();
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

    boolean approaching(ChunkPos pos, double y) {
        if (bricks == null || link.local()) return false;
        double local = link.sourceY(y);
        if (local < link.sourceHeight().minY() - 16 || local > link.sourceHeight().maxY() + 16)
            return false;
        int sectionY =
                Math.clamp(
                        (int) Math.floor(local / 16),
                        link.sourceHeight().minY() >> 4,
                        (link.sourceHeight().maxY() - 1) >> 4);
        for (int dx = -1; dx <= 1; dx++)
            for (int dz = -1; dz <= 1; dz++)
                if (bricks.hasSection(SectionPos.asLong(pos.x() + dx, sectionY, pos.z() + dz)))
                    return true;
        return false;
    }
}
