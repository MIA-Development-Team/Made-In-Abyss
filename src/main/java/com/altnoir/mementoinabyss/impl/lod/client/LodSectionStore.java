package com.altnoir.mementoinabyss.impl.lod.client;

import com.altnoir.mementoinabyss.impl.lod.LodSection;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload.Section;
import com.altnoir.mementoinabyss.impl.lod.network.LodReceiptPayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodTransfer;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.LongPredicate;
import org.jspecify.annotations.Nullable;

/** Client-thread transactional section store. No Minecraft, model or GPU access. */
final class LodSectionStore {
    private static final int MAX_STAGING = 64;
    private static final long STAGING_TIMEOUT_TICKS = 200;
    private final Long2ObjectOpenHashMap<Column> columns = new Long2ObjectOpenHashMap<>();
    private long epoch;
    private int stagingCount;
    private String link;

    private boolean selectStream(LodTransfer t) {
        if (t.streamEpoch() < epoch) return false;
        if (t.streamEpoch() > epoch) {
            clear();
            epoch = t.streamEpoch();
            link = t.linkId();
        }
        return t.linkId().equals(link);
    }

    List<Section> snapshot(LodTransfer t) {
        Column column = columns.get(t.chunkKey());
        return column != null && t.equals(column.applied)
                ? Arrays.stream(column.sections).filter(Objects::nonNull).toList()
                : List.of();
    }

    Result accept(LodBatchPayload payload, long now) {
        return apply(payload.transfer(), payload.sections(), payload.commit(), now);
    }

    boolean seed(LodTransfer t, List<Section> sections) {
        if (!selectStream(t)) return false;
        var previous = columns.get(t.chunkKey());
        if (previous != null && previous.latestId >= t.transferId()) return false;
        var column = new Column();
        column.sections = new Section[t.sectionCount()];
        for (var section : sections) column.sections[section.sectionY()] = section;
        column.applied = t;
        column.latestId = t.transferId();
        if (previous != null && previous.pending != null) stagingCount--;
        columns.put(t.chunkKey(), column);
        return true;
    }

    private Result apply(LodTransfer t, List<Section> updates, boolean commit, long now) {
        if (!selectStream(t)) return Result.NONE;
        Column column = columns.computeIfAbsent(t.chunkKey(), ignored -> new Column());
        if (t.transferId() < column.latestId) return Result.NONE;
        if (column.applied != null && t.transferId() == column.applied.transferId()) {
            return commit && t.equals(column.applied)
                    ? new Result(List.of(), LodReceiptPayload.of(t, LodReceiptPayload.APPLIED))
                    : Result.NONE;
        }
        if (t.transferId() == column.latestId && column.blocked) return Result.NONE;
        if (t.transferId() > column.latestId) {
            column.latestId = t.transferId();
            column.blocked = false;
            if (column.pending != null) stagingCount--;
            column.pending = null;
            if (column.applied != null && t.targetRevision() < column.applied.targetRevision())
                return reject(column, t);
            if (!t.replacement()
                    && (column.applied == null
                            || column.applied.transferId() != t.baseTransferId()
                            || !sameBounds(t, column.applied))) return reject(column, t);
            if (stagingCount >= MAX_STAGING) return reject(column, t);
            column.pending = new Pending(t, now);
            stagingCount++;
        }
        Pending pending = column.pending;
        if (pending == null || !pending.transfer.equals(t)) return reject(column, t);
        pending.commit |= commit;
        for (var section : updates) {
            var previous = pending.sections[section.sectionY()];
            if (previous != null && !previous.sameContent(section)) return reject(column, t);
            if (previous == null) {
                pending.sections[section.sectionY()] = section;
                pending.received++;
            }
        }
        if (pending.received > t.updateCount()) return reject(column, t);
        if (!pending.commit || pending.received != t.updateCount()) return Result.NONE;
        var sections = t.replacement() ? new Section[t.sectionCount()] : column.sections.clone();
        List<Section> changed = new ArrayList<>(pending.received);
        for (int i = 0; i < sections.length; i++) {
            int cell = t.cells().get(i);
            var update = pending.sections[i];
            if (update == null) {
                var old = sections[i];
                if (old == null && cell == 0) continue;
                if (old == null || cell < old.cellSize()) return reject(column, t);
                if (cell == old.cellSize()) continue;
                update = old;
                while (update.cellSize() < cell) update = LodSection.coarser(update);
            }
            sections[i] = update;
            changed.add(update);
        }
        column.sections = sections;
        column.applied = t;
        column.pending = null;
        stagingCount--;
        return new Result(changed, LodReceiptPayload.of(t, LodReceiptPayload.APPLIED));
    }

    private static boolean sameBounds(LodTransfer a, LodTransfer b) {
        return a.minY() == b.minY()
                && a.sectionCount() == b.sectionCount()
                && a.displayYOffset() == b.displayYOffset();
    }

    private Result reject(Column column, LodTransfer transfer) {
        if (column.pending != null) stagingCount--;
        column.pending = null;
        column.blocked = true;
        return new Result(List.of(), LodReceiptPayload.of(transfer, LodReceiptPayload.RESYNC));
    }

    List<LodReceiptPayload> expire(long now) {
        List<LodReceiptPayload> receipts = new ArrayList<>();
        for (Column column : columns.values()) {
            if (column.pending != null && now - column.pending.started >= STAGING_TIMEOUT_TICKS) {
                receipts.add(reject(column, column.pending.transfer).receipt());
            }
        }
        return receipts;
    }

    void retain(LongPredicate keep) {
        var iterator = columns.long2ObjectEntrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            if (!keep.test(entry.getLongKey())) {
                if (entry.getValue().pending != null) stagingCount--;
                iterator.remove();
            }
        }
    }

    void clear() {
        columns.clear();
        stagingCount = 0;
        epoch = 0;
        link = null;
    }

    record Result(List<Section> changed, @Nullable LodReceiptPayload receipt) {
        private static final Result NONE = new Result(List.of(), null);
    }

    private static final class Column {
        long latestId;
        boolean blocked;
        LodTransfer applied;
        Section[] sections;
        Pending pending;
    }

    private static final class Pending {
        final LodTransfer transfer;
        final Section[] sections;
        final long started;
        int received;
        boolean commit;

        Pending(LodTransfer transfer, long now) {
            this.transfer = transfer;
            this.started = now;
            this.sections = new Section[transfer.sectionCount()];
        }
    }
}
