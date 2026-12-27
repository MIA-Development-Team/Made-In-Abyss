package com.altnoir.mementoinabyss.impl.lod.client;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.impl.lod.LodLink;
import com.altnoir.mementoinabyss.impl.lod.LodView;
import com.altnoir.mementoinabyss.impl.lod.network.LodDebugPayload;
import java.util.Locale;
import net.minecraft.client.gui.components.debug.DebugScreenDisplayer;
import net.minecraft.client.gui.components.debug.DebugScreenEntry;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jetbrains.annotations.Nullable;

/** Compact F3 diagnostics that identify generation, streaming, and rendering stalls independently. */
public final class LodDebugEntry implements DebugScreenEntry {
    public static final LodDebugEntry INSTANCE = new LodDebugEntry();
    private static volatile LodDebugPayload serverState;
    private static volatile long receivedAtNanos;

    public static void accept(LodDebugPayload payload) {
        serverState = payload;
        receivedAtNanos = System.nanoTime();
    }

    public static void clear() {
        serverState = null;
        receivedAtNanos = 0L;
    }

    @Override
    public void display(
            DebugScreenDisplayer displayer,
            @Nullable Level level,
            @Nullable LevelChunk clientChunk,
            @Nullable LevelChunk serverChunk) {
        if (level == null) return;
        var link = LodLink.local(level);
        if (LodRaycaster.unavailableReason != null) {
            displayer.addLine("MIA LOD disabled (" + LodRaycaster.unavailableReason + ")");
            return;
        }

        var client = LodRenderer.debugStats();
        displayer.addLine(
                String.format(
                        Locale.ROOT,
                        "MIA LOD: %s (%s, radius %d)",
                        link.id(),
                        MementoInAbyss.CONFIGS.graphsSection.crossDimensionLodEnabled.get()
                                ? "on"
                                : "off",
                        client.viewRadius()));
        displayer.addLine(
                String.format(
                        Locale.ROOT,
                        "HDDA: %d sections, %d coarse, %d tint grids, %d mixed bricks, %.1f MiB"
                                + " SSBO",
                        client.sections(),
                        client.coarse(),
                        client.tintGrids(),
                        client.mixed(),
                        client.storageBytes() / 1048576.0));
        displayer.addLine(
                String.format(
                        Locale.ROOT,
                        "Client queues: batch %d (%d KiB wire, %d KiB arrays), materials %d",
                        client.pendingPayloads(),
                        client.pendingPayloadBytes() / 1024,
                        client.pendingArrayBytes() / 1024,
                        client.pendingMaterials()));
        displayer.addLine(LodRenderer.cacheStatus());
        var view = LodRenderer.getCameraView();
        if (view != null)
            displayer.addLine(
                    String.format(
                            Locale.ROOT,
                            "LOD view [%.1f, %.1f, %.1f]  focal %.0f px  target %.0f px  stream"
                                    + " %d%%  budget %.0f MiB",
                            view.x(),
                            view.y(),
                            view.z(),
                            view.pixelScale(),
                            LodView.TARGET_CELL_PIXELS,
                            view.projection().detail(),
                            LodRenderer.budgetBytes() / 1048576.0));
        displayer.addLine(
                String.format(
                        Locale.ROOT,
                        "LOD CPU ms: receive %.2f, submit %.2f",
                        millis(client.receiveNanos()),
                        millis(client.submitNanos())));

        LodDebugPayload state = serverState;
        if (state == null || !state.linkId().equals(link.id().toString())) {
            displayer.addLine("Server: waiting for debug state");
            return;
        }
        double ageSeconds = (System.nanoTime() - receivedAtNanos) / 1_000_000_000.0;
        displayer.addLine(
                String.format(
                        Locale.ROOT,
                        "Sources: live %d, saved %d, generated %d, hits %d (%.1f MiB)",
                        state.loaded(),
                        state.saved(),
                        state.generated(),
                        state.hits(),
                        state.cacheBytes() / 1048576.0));
        displayer.addLine(
                String.format(
                        Locale.ROOT,
                        "Local stream: queued %d, active %d, retry %d, errors %d (%.1fs ago)",
                        state.queued(),
                        state.active(),
                        state.retrying(),
                        state.failures(),
                        ageSeconds));
        var gen = state.generation();
        displayer.addLine(
                String.format(
                        Locale.ROOT,
                        "Native LOD: generating %d columns (%d local), %d tiles, %.1f chunks/s",
                        gen.columns(),
                        state.generating(),
                        gen.tiles(),
                        gen.columnsPerSecond()));
        displayer.addLine(
                String.format(
                        Locale.ROOT,
                        "MIA workers: %d/%d busy, %s",
                        gen.activeWorkers(),
                        gen.workers(),
                        gen.budget() == 0
                                ? "no new background jobs"
                                : "LOD window " + gen.budget()));
    }

    @Override
    public boolean isAllowed(boolean reducedDebugInfo) {
        return true;
    }

    private static double millis(long nanos) {
        return nanos / 1_000_000.0;
    }

    private LodDebugEntry() {}
}
