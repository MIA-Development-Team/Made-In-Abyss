package com.altnoir.mementoinabyss.impl.lod.client;

import it.unimi.dsi.fastutil.ints.IntArrays;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.Objects;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;

/** Fixed-width std430 records. The render thread uploads only records touched since the last draw. */
final class LodBuffer {
    final int stride;
    // Word range within the shared SSBO for this type of record.
    int base, capacity;
    final BitSet dirty = new BitSet();
    private final ArrayList<int @Nullable []> rows;
    private final BitSet free = new BitSet();
    private int firstFree, used;

    LodBuffer(int stride) {
        this(stride, 0);
    }

    LodBuffer(int stride, int capacity) {
        this.stride = stride;
        used = capacity;
        rows = new ArrayList<>(Collections.nCopies(capacity, null));
    }

    int required() {
        return Math.max(1, size()) * stride;
    }

    int size() {
        return rows.size();
    }

    int live() {
        return used;
    }

    // Immutable brick and tint rows may be shared across sections. Compare
    // contents, including light, so a hash collision cannot change the result.
    // Growing the table must not hash every resident 1.5 KiB brick again in one frame.
    private record Row(int[] words, int hash) {
        Row(int[] words) {
            this(words, Arrays.hashCode(words));
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(@Nullable Object other) {
            return other instanceof Row row && hash == row.hash && Arrays.equals(words, row.words);
        }
    }

    private final Object2IntOpenHashMap<Row> shared = new Object2IntOpenHashMap<>();
    private int[] references = IntArrays.EMPTY_ARRAY;

    int intern(int[] row) {
        var key = new Row(row);
        int slot = shared.getOrDefault(key, -1);
        if (slot < 0) {
            slot = allocate(row);
            shared.put(key, slot);
            references = IntArrays.grow(references, slot + 1);
        }
        references[slot]++;
        return slot;
    }

    int allocate() {
        return allocate(new int[stride]);
    }

    private int hole() {
        int slot = free.nextSetBit(firstFree);
        free.clear(slot);
        firstFree = slot + 1;
        return slot;
    }

    int allocate(int[] row) {
        int slot = used == rows.size() ? rows.size() : hole();
        if (slot == rows.size()) rows.add(null);
        used++;
        set(slot, row);
        return slot;
    }

    void release(int slot) {
        if (slot < references.length && references[slot] > 0) {
            if (--references[slot] != 0) return;
            shared.removeInt(new Row(get(slot)));
        }
        // No live descriptor references this row. It will be overwritten before reuse.
        rows.set(slot, null);
        dirty.clear(slot);
        free.set(slot);
        firstFree = Math.min(firstFree, slot);
        used--;
        if (slot == rows.size() - 1) trim(free.previousClearBit(slot) + 1);
    }

    private void trim(int size) {
        int end = rows.size();
        dirty.clear(size, end);
        free.clear(size, end);
        firstFree = Math.min(firstFree, size);
        rows.subList(size, end).clear();
    }

    // Fill the lowest holes first. Only a small tail needs to move in a frame.
    // The mapping starts at the new end of the array.
    int[] compact(int count) {
        int size = Math.max(used, rows.size() - count);
        int[] moved = new int[rows.size() - size];
        for (int i = size; i < rows.size(); i++) {
            int[] row = rows.get(i);
            if (row == null) continue;
            int dst = hole();
            set(dst, row);
            shared.put(new Row(row), dst);
            references[dst] = references[i];
            moved[i - size] = dst;
        }
        Arrays.fill(references, size, rows.size(), 0);
        trim(size);
        return moved;
    }

    void remap(Predicate<int[]> update) {
        for (int i = 0; i < rows.size(); i++) {
            if (i < references.length && references[i] > 0) continue;
            int[] row = rows.get(i);
            if (row != null && update.test(row)) dirty.set(i);
        }
    }

    void set(int slot, int @Nullable [] row) {
        rows.set(slot, row);
        dirty.set(slot);
    }

    int[] get(int slot) {
        return Objects.requireNonNull(rows.get(slot), "Unallocated LOD buffer slot");
    }

    int @Nullable [] getIfPresent(int slot) {
        return rows.get(slot);
    }
}
