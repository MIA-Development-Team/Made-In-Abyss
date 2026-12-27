package com.altnoir.mementoinabyss.impl.lod.client;

import com.altnoir.mementoinabyss.compat.iris.IrisRenderCompat;
import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import com.altnoir.mementoinabyss.impl.lod.LodLink;
import com.altnoir.mementoinabyss.impl.lod.LodPlanner;
import com.altnoir.mementoinabyss.impl.lod.LodView;
import com.altnoir.mementoinabyss.impl.lod.client.LodRaycaster.Layer;
import com.altnoir.mementoinabyss.impl.lod.client.LodRenderer.DebugStats;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload.Section;
import com.altnoir.mementoinabyss.impl.lod.network.LodCachePayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodReceiptPayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodViewPayload;
import com.mojang.blaze3d.textures.GpuTextureView;
import it.unimi.dsi.fastutil.longs.Long2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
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
    // Negative IDs are speculative. A positive ID belongs to the server stream.
    private static final long LOCAL = -1L;
    private static final int MAX_PENDING_PAYLOADS = 256;
    private static final int MAX_PENDING_PAYLOAD_BYTES = 2 * 1024 * 1024;
    private String linkId;
    private LodLink link;
    private LodCapture capture;
    private long coverageTick = -1;
    private Object materialModelSet;

    @Getter(AccessLevel.PACKAGE)
    private @Nullable LodBrickMap bricks;

    @Getter(AccessLevel.PACKAGE)
    private @Nullable LodCache cache;

    private LodMaterials materials = new LodMaterials();
    private @Nullable Lightmap sourceLightmap;
    private @Nullable EnvironmentAttributeSystem environment;
    private final LightmapRenderState lighting = new LightmapRenderState();

    private int serverViewRadius;
    private long receiveNanos;

    private final LodIngress INGRESS =
            new LodIngress(MAX_PENDING_PAYLOADS, MAX_PENDING_PAYLOAD_BYTES, 16 * 1024 * 1024);
    private final ArrayDeque<LodCachePayload> checks = new ArrayDeque<>();
    private final Long2LongOpenHashMap published = new Long2LongOpenHashMap();
    private long clientTick;

    private final Long2LongLinkedOpenHashMap retired = new Long2LongLinkedOpenHashMap();
    private long boundAt;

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
        if (cache == null) return;
        sections.removeIf(section -> !published.containsKey(section.key()));
        cache.store(sections);
    }

    void probe(LodCachePayload batch) {
        if (!INGRESS.begin(batch.epoch())) return;
        serverViewRadius = batch.radius();
        if (INGRESS.takeReset()) resetStream();
        if (cache == null) cache = new LodCache(link, batch.world(), Minecraft.getInstance());
        if (batch.requests().isEmpty()) return;
        if (batch.release()) {
            for (var request : batch.requests()) release(request.key());
            return;
        }
        for (var request : batch.requests()) {
            long key = request.key();
            retired.remove(key);
            published.put(key, batch.id());
            if (capture != null && LodClipmap.level(key) == 0) capture.invalidateSection(key);
        }
        // At most eight probes are active on the server. If it times out while
        // paused, discard the expired request rather than grow the inbox.
        if (checks.size() >= 8) checks.removeFirst();
        checks.addLast(batch);
        confirm();
    }

    private void release(long key) {
        published.remove(key);
        if (cache != null) cache.cancel(key);
        if (capture != null && LodClipmap.level(key) == 0) capture.invalidateSection(key);
        if (bricks != null && bricks.hasSection(key)) retire(key);
    }

    private void confirm() {
        var current = cache;
        if (current == null) return;
        // A batch waiting for a read slot must not block already available hashes.
        if (!checks.isEmpty()) checks.removeIf(batch -> current.check(batch, bricks, published));
        current.confirm(this);
    }

    // The handshake identifies the world and server radius. Everything else
    // needed to start a local read is already available from the camera.
    private void plan(Vec3 eye, LodViewPayload view) {
        if (cache == null || serverViewRadius == 0) return;
        var planner = cache.planner;
        planner.update(clientTick, eye, Math.min(serverViewRadius, view.radius()), view);
        if (planner.busy()) return;
        int limit = LodCachePayload.MAX_REQUESTS;
        while (planner.hasRemoved() && limit-- > 0) {
            long key = planner.remove();
            if (published.get(key) == LOCAL) release(key);
        }
        if (planner.hasRemoved()
                || planner.remaining() == 0
                || !cache.canPrefetch()
                || LodRenderer.full()) return;
        var keys = new LongArrayList(LodCachePayload.MAX_REQUESTS);
        while (planner.remaining() > 0 && limit > 0) {
            for (int level = 0; level < LodClipmap.LEVELS; level++) {
                int count = LodPlanner.weight(level);
                while (count-- > 0 && planner.hasNext(level) && limit > 0) {
                    limit--;
                    long key = planner.next(level);
                    if (published.putIfAbsent(key, LOCAL) != 0) continue;
                    retired.remove(key);
                    if (bricks == null || !bricks.hasSection(key)) keys.add(key);
                }
            }
        }
        if (!keys.isEmpty()) cache.prefetch(keys);
    }

    boolean hasPendingPages() {
        return cache != null && (cache.getOutstanding() > 0 || INGRESS.size() > 0);
    }

    boolean hasPendingReleases() {
        return !retired.isEmpty();
    }

    private void retire(long key) {
        retired.putIfAbsent(key, clientTick + 40);
    }

    void drainPayloads(long budget, @Nullable Vec3 eye, @Nullable LodViewPayload view) {
        long started = System.nanoTime();
        if (INGRESS.takeReset()) resetStream();
        if (eye != null && view != null) plan(eye, view);
        for (var rejected = INGRESS.pollRejected();
                rejected != null;
                rejected = INGRESS.pollRejected())
            if (rejected.linkId().equals(linkId)) ClientPacketDistributor.sendToServer(rejected);
        confirm();
        while (cache != null && !LodRenderer.full()) {
            boolean progress = !cache.full() && applyNextNetwork();
            if (cache == null) break;
            if (!cache.full() && capture != null)
                progress |= capture.publish(Minecraft.getInstance().level, this);
            // Check the clock between small groups, regardless of network packet size.
            for (int i = 0; i < 8 && cache.publish(this); i++) progress = true;
            if (!progress || System.nanoTime() - started >= budget) break;
        }
        if (cache != null) cache.flush();
        if (bricks != null && !retired.isEmpty()) {
            boolean pressure = LodRenderer.overBudget() || LodRenderer.full();
            long deadline = started + budget + 250_000L;
            for (int i = 0; i < 512 && !retired.isEmpty(); i++) {
                long key = retired.firstLongKey();
                if (!pressure && clientTick < retired.get(key)) break;
                retired.removeFirstLong();
                bricks.remove(key);
                if ((i & 31) == 31 && System.nanoTime() >= deadline) break;
            }
        }
        receiveNanos = System.nanoTime() - started;
    }

    private boolean applyNextNetwork() {
        var poll = INGRESS.poll();
        if (poll.reset()) resetStream();
        var payload = poll.payload();
        if (payload == null) return false;
        if (!linkId.equals(payload.linkId())) return true;
        var height = link.sourceHeight();
        if (cache == null) {
            ClientPacketDistributor.sendToServer(LodReceiptPayload.of(payload, false));
            return true;
        }
        for (var section : payload.sections()) {
            if (!section.validFor(height.minY() >> 4, height.height() / 16)) {
                ClientPacketDistributor.sendToServer(LodReceiptPayload.of(payload, false));
                return true;
            }
        }
        var updates = new ArrayList<Section>(payload.sections().size());
        for (var section : payload.sections()) {
            long key = section.key();
            long request = published.get(key);
            if (request <= 0 || request > payload.id()) continue;
            published.put(key, payload.id());
            if (capture != null && LodClipmap.level(key) == 0) capture.invalidateSection(key);
            updates.add(section);
        }
        cache.store(updates);
        ClientPacketDistributor.sendToServer(LodReceiptPayload.of(payload, true));
        return true;
    }

    void clientTick(Minecraft client) {
        clientTick++;
        refreshMaterialGeneration(client);
        confirm();
        if (capture != null && cache != null)
            capture.tick(client.level, client.player, published.keySet());
        if (bricks != null && clientTick - boundAt == 100)
            bricks.retire(this::retire, published::containsKey);
    }

    void missed(long key) {
        published.remove(key, LOCAL);
    }

    void publish(LodBrickPage page) {
        if (!published.containsKey(page.key)) return;
        var height = link.sourceHeight();
        if (bricks == null)
            bricks = new LodBrickMap(height.minY() >> 4, height.height(), materials.table);
        bricks.apply(page, materials);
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
        if (capture != null) capture.invalidateAll();
        boundAt = clientTick;
        checks.clear();
        published.clear();
        retired.clear();
    }

    @Nullable Layer prepare(Vec3 camera, LodView cameraView, Matrix4fc clip) {
        var minecraft = Minecraft.getInstance();
        var level = minecraft.level;
        if (level == null) return null;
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
                cameraView.projection().discovery(),
                lightmap);
    }

    // Use the source dimension's own clock tracks and lighting attributes, including when
    // looking back up at the overworld from a fixed-time dimension.
    private GpuTextureView lightmap(ClientLevel level, DimensionType source, Vec3 pos) {
        var mc = Minecraft.getInstance();
        // Pack shaders receive raw light and share Iris's active world lightmap.
        if (link.local() || IrisRenderCompat.shaders()) return mc.gameRenderer.levelLightmap();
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
