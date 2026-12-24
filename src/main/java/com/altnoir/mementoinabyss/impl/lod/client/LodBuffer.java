package com.altnoir.mementoinabyss.impl.lod.client;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/** Fixed-width std430 records. The render thread uploads only records touched since the last draw. */
final class LodBuffer {
    final int stride;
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

    int size() {
        return rows.size();
    }

    int live() {
        return rows.size() - free.size();
    }

    int allocate() {
        int slot = free.isEmpty() ? rows.size() : free.pop();
        if (slot == rows.size()) rows.add(null);
        set(slot, new int[stride]);
        return slot;
    }

    void release(int slot) {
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
