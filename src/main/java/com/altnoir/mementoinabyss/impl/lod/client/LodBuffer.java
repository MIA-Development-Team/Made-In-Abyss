package com.altnoir.mementoinabyss.impl.lod.client;

import it.unimi.dsi.fastutil.ints.IntArrays;
import it.unimi.dsi.fastutil.objects.Object2IntOpenCustomHashMap;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/** Fixed-width std430 records. The render thread uploads only records touched since the last draw. */
final class LodBuffer {
    final int stride;
    // Word range within the shared SSBO for this type of record.
    int base, capacity;
    final BitSet dirty = new BitSet();
    private final ArrayList<int @Nullable []> rows;
    private final ArrayDeque<Integer> free = new ArrayDeque<>();

    LodBuffer(int stride) {
        this(stride, 0);
    }

    LodBuffer(int stride, int capacity) {
        this.stride = stride;
        rows = new ArrayList<>(Collections.nCopies(capacity, null));
    }

    int required() {
        return Math.max(1, size()) * stride;
    }

    int size() {
        return rows.size();
    }

    int live() {
        return rows.size() - free.size();
    }

    // Immutable brick and tint rows may be shared across sections. Compare
    // contents, including light, so a hash collision cannot change the result.
    private final Object2IntOpenCustomHashMap<int[]> shared =
            new Object2IntOpenCustomHashMap<>(IntArrays.HASH_STRATEGY);
    private int[] references = IntArrays.EMPTY_ARRAY;

    int intern(int[] row) {
        int slot = shared.getOrDefault(row, -1);
        if (slot < 0) {
            slot = allocate(row);
            shared.put(row, slot);
            references = IntArrays.grow(references, slot + 1);
        }
        references[slot]++;
        return slot;
    }

    int allocate() {
        return allocate(new int[stride]);
    }

    private int allocate(int[] row) {
        int slot = free.isEmpty() ? rows.size() : free.pop();
        if (slot == rows.size()) rows.add(null);
        set(slot, row);
        return slot;
    }

    void release(int slot) {
        if (slot < references.length && references[slot] > 0) {
            if (--references[slot] != 0) return;
            shared.removeInt(get(slot));
        }
        // No live descriptor references this row. It will be overwritten before reuse.
        rows.set(slot, null);
        dirty.clear(slot);
        free.push(slot);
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
