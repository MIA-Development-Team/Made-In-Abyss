package com.altnoir.mementoinabyss.impl.lod;

import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload.Section;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import lombok.Getter;
import lombok.experimental.Accessors;
import org.jspecify.annotations.Nullable;

/** A source column. Only a directly compared revision can be used as a delta baseline. */
@Accessors(fluent = true)
public final class LodColumn {
    private final LodSection[] sections;
    private final BitSet changed = new BitSet();
    @Getter private final long revision, bytes;
    private final long previousRevision;

    public LodColumn(long revision, @Nullable LodColumn previous, LodSection[] sections) {
        this.revision = revision;
        this.sections = sections.clone();
        if (previous != null && previous.sections.length != sections.length) previous = null;
        previousRevision = previous == null ? 0 : previous.revision;
        long total = 192L + sections.length * 8L;
        for (int i = 0; i < sections.length; i++) {
            var next = sections[i];
            if (previous != null && (next == null || previous.sections[i].sameContent(next)))
                this.sections[i] = previous.sections[i];
            else changed.set(i);
            total += this.sections[i].bytes();
        }
        bytes = total;
    }

    /** Transmit new, finer or invalidated sections. The client derives coarser levels locally. */
    public List<Section> updates(
            List<Integer> cells, List<Integer> confirmed, long acknowledged, long[] hashes) {
        if (cells.size() != sections.length
                || !confirmed.isEmpty() && confirmed.size() != sections.length)
            throw new IllegalArgumentException("Invalid LOD section layout");
        List<Section> result = new ArrayList<>();
        for (int i = 0; i < sections.length; i++) {
            int cell = cells.get(i);
            if (cell == 0) continue;
            int old = confirmed.isEmpty() ? 0 : confirmed.get(i);
            boolean stale =
                    acknowledged != revision
                            && (acknowledged != previousRevision || changed.get(i));
            if (old != cell) hashes[i] = 0;
            if (old == 0 || cell < old || stale || acknowledged == 0) {
                Section section = sections[i].level(cell).wire(i, revision);
                long hash = section.contentHash();
                if (hashes[i] != hash) result.add(section);
                hashes[i] = hash;
            }
        }
        return List.copyOf(result);
    }
}
