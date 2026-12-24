package com.altnoir.mementoinabyss.impl.lod.client;

import com.altnoir.mementoinabyss.foundation.concurrent.MiaExecutors;
import com.altnoir.mementoinabyss.impl.lod.LodLink;
import com.altnoir.mementoinabyss.impl.lod.LodView;
import com.altnoir.mementoinabyss.impl.lod.network.CrossDimensionLodBatchPayload;
import com.altnoir.mementoinabyss.impl.lod.network.CrossDimensionLodControlPayload;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.client.Minecraft;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.client.network.ClientPacketDistributor;
import org.jspecify.annotations.Nullable;

/** Routes independent source streams to per-link render contexts. */
public final class CrossDimensionLodRenderer {
    private static final Map<String, CrossDimensionLodRenderContext> CONTEXTS =
            new ConcurrentHashMap<>();
    private static final CrossDimensionLodRenderContext EMPTY =
            new CrossDimensionLodRenderContext("");
    private static Boolean reportedServerEnabled;

    private static CrossDimensionLodRenderContext context(String linkId) {
        return CONTEXTS.computeIfAbsent(linkId, CrossDimensionLodRenderContext::new);
    }

    private static void ensureContexts() {
        var level = Minecraft.getInstance().level;
        if (level != null) for (var link : LodLink.forTargets(level)) context(link.id().toString());
    }

    private static CrossDimensionLodRenderContext primary() {
        var level = Minecraft.getInstance().level;
        if (level == null) return EMPTY;
        return LodLink.forTarget(level).map(link -> context(link.id().toString())).orElse(EMPTY);
    }

    public static DebugStats debugStats() {
        return primary().debugStats();
    }

    static @Nullable LodView cameraView() {
        return primary().getCameraView();
    }

    /** Network callback: route without touching Minecraft or GPU state. */
    public static void accept(CrossDimensionLodBatchPayload payload) {
        context(payload.transfer().linkId()).accept(payload);
    }

    public static void clientTick() {
        MiaExecutors.refreshThreadLimit();
        ensureContexts();
        boolean enabled = false;
        for (var context : CONTEXTS.values()) {
            context.clientTick();
            enabled |= context.running();
        }
        if (Minecraft.getInstance().getConnection() == null) {
            reportedServerEnabled = null;
            return;
        }
        reportEnabled(enabled);
    }

    static void reportEnabled(boolean enabled) {
        if (reportedServerEnabled == null || reportedServerEnabled != enabled) {
            ClientPacketDistributor.sendToServer(new CrossDimensionLodControlPayload(enabled));
            reportedServerEnabled = enabled;
        }
    }

    public static void render(RenderLevelStageEvent.AfterOpaqueBlocks event) {
        ensureContexts();
        for (var context : CONTEXTS.values()) context.render(event);
    }

    public static void disconnect() {
        reportedServerEnabled = null;
        for (var context : CONTEXTS.values()) context.disconnect();
    }

    public static void onResourceReload() {
        for (var context : CONTEXTS.values()) context.onResourceReload();
    }

    public record DebugStats(
            int columns,
            int stacks,
            int mixed,
            long storageBytes,
            int pendingPayloads,
            int pendingPayloadBytes,
            int pendingArrayBytes,
            int pendingMaterials,
            int viewRadius,
            long receiveNanos,
            long submitNanos) {}

    private CrossDimensionLodRenderer() {}
}
