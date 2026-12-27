package com.altnoir.mementoinabyss.impl.lod.client;

import static org.lwjgl.opengl.ATIMeminfo.GL_VBO_FREE_MEMORY_ATI;
import static org.lwjgl.opengl.GL43C.*;
import static org.lwjgl.opengl.NVXGPUMemoryInfo.GL_GPU_MEMORY_INFO_CURRENT_AVAILABLE_VIDMEM_NVX;

import com.altnoir.mementoinabyss.compat.iris.IrisLodPipeline;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.List;
import lombok.AccessLevel;
import lombok.Getter;
import org.jspecify.annotations.Nullable;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL;

/** Blaze3D does not expose shader storage bindings. Confine raw GL state to the LOD draw. */
final class LodGpuBuffers implements AutoCloseable {
    private static final int TARGET = GL_SHADER_STORAGE_BUFFER;
    private static final int TINTS = 5;
    private static final int WORLD_BUFFERS = 6;
    private static final int BINDINGS = WORLD_BUFFERS + 2; // Nearby grid and ray hits.
    private static final int PREVIOUS_FRAME = BINDINGS;
    private static final int CURRENT_FRAME = BINDINGS + 1;
    private static final long DIRECTORY_BYTES = (long) LodBrickMap.DIRECTORY_WORDS * Integer.BYTES;
    private final int[] names = new int[BINDINGS + 2];
    private final long[] capacity = new long[names.length];
    private int[] previous = new int[BINDINGS];
    private long[] start = new long[BINDINGS], length = new long[BINDINGS];
    private final long limit = glGetInteger64(GL_MAX_SHADER_STORAGE_BLOCK_SIZE);

    private final IntBuffer upload = BufferUtils.createIntBuffer(64 * 1024);

    @Getter(AccessLevel.PACKAGE)
    private long budget;

    private long nextSample, depthBytes, retryAt;

    @Getter(AccessLevel.PACKAGE)
    private boolean changed;

    static @Nullable String unsupportedReason() {
        var gl = GL.getCapabilities();
        // Some drivers expose both features through extensions on a 3.3 core context.
        if (!gl.OpenGL43 && !gl.GL_ARB_shader_storage_buffer_object) return "SSBO unavailable";
        if ((!gl.OpenGL43 && !gl.GL_ARB_clear_buffer_object) || gl.glClearBufferData == 0)
            return "glClearBufferData unavailable";
        if (gl.glBindBufferBase == 0
                || gl.glBindBufferRange == 0
                || gl.glGetIntegeri_v == 0
                || gl.glGetInteger64i_v == 0
                || gl.glGetInteger64v == 0) return "SSBO binding or state queries unavailable";
        if (gl.glCopyBufferSubData == 0 || gl.glGetBufferParameteri64v == 0)
            return "buffer copy or size query unavailable";
        if (gl.glDispatchCompute == 0 || gl.glMemoryBarrier == 0)
            return "compute dispatch or memory barriers unavailable";
        if (glGetInteger(GL_MAX_COMPUTE_SHADER_STORAGE_BLOCKS) < 4
                || glGetInteger(GL_MAX_VERTEX_SHADER_STORAGE_BLOCKS) < 2
                || glGetInteger(GL_MAX_COMBINED_SHADER_STORAGE_BLOCKS) < 10
                || glGetInteger(GL_MAX_COMBINED_SHADER_OUTPUT_RESOURCES) < 10)
            return "insufficient shader storage resources";
        return checkLimits(
                glGetInteger(GL_MAX_SHADER_STORAGE_BUFFER_BINDINGS),
                glGetInteger(GL_MAX_FRAGMENT_SHADER_STORAGE_BLOCKS),
                glGetInteger64(GL_MAX_SHADER_STORAGE_BLOCK_SIZE));
    }

    static @Nullable String checkLimits(int bindings, int fragmentBlocks, long blockBytes) {
        if (bindings < BINDINGS) return "SSBO bindings " + bindings + " < " + BINDINGS;
        if (fragmentBlocks < 8) return "fragment SSBO blocks " + fragmentBlocks + " < 8";
        if (blockBytes < DIRECTORY_BYTES)
            return "SSBO block size " + blockBytes + " < " + DIRECTORY_BYTES;
        return null;
    }

    // The screen-sized buffers cannot be made smaller by selecting coarser pages.
    private long frameBytes() {
        long bytes = depthBytes;
        for (int i = WORLD_BUFFERS; i < capacity.length; i++) bytes += capacity[i];
        return bytes;
    }

    private void sampleBudget() {
        if (System.nanoTime() < nextSample) return;
        nextSample = System.nanoTime() + 1_000_000_000L;
        // The CPU mirrors the live brick data. Keep headroom for vanilla, the
        // other mods and the temporary second buffer during GPU repacking.
        budget = frameBytes() + Math.min(Runtime.getRuntime().maxMemory() / 5, limit + limit / 4);
        var gl = GL.getCapabilities();
        long freeKiB = -1;
        if (gl.GL_NVX_gpu_memory_info) {
            freeKiB = glGetInteger(GL_GPU_MEMORY_INFO_CURRENT_AVAILABLE_VIDMEM_NVX);
        } else if (gl.GL_ATI_meminfo) {
            int[] stats = new int[4];
            glGetIntegerv(GL_VBO_FREE_MEMORY_ATI, stats);
            freeKiB = stats[0];
        }
        // When no free-memory extension is available, use the block and heap limits.
        if (freeKiB >= 0)
            budget = Math.min(budget, (freeKiB * 1024 + bytes() + depthBytes) * 2 / 3);
    }

    double pressure(List<LodBrickMap> maps) {
        sampleBudget();
        if (retryAt != 0) return 2;
        long fixed = frameBytes(), live = fixed;
        long largest = 0;
        for (int i = 0; i < WORLD_BUFFERS; i++) {
            long used = 0;
            for (var map : maps) {
                var b = map.buffers[i];
                used += 4L * b.live() * b.stride;
            }
            live += used;
            largest = Math.max(largest, used);
        }
        // Account for allocated space as well as used slots when trimming.
        // Use live bytes for recovery so slack left by a larger view is reusable.
        long allocated = bytes() + depthBytes;
        if (allocated > budget) live = Math.max(live, allocated);
        return Math.max(
                (live - fixed) / (double) Math.max(1, budget - fixed), largest / (limit * .72));
    }

    // Stop accepting new data near the hard limit. Release messages use a
    // separate queue and can still free space while quality is readjusting.
    boolean full(long largest) {
        return largest >= limit * 9 / 10 || System.nanoTime() < retryAt;
    }

    private void reclaim(List<LodBrickMap> maps) {
        // Reuse holes during motion. Moving live bricks just to make a smaller
        // buffer can force a second allocation on the next turn.
        boolean tight = overBudget();
        long required = 0;
        for (var map : maps) required += 4L * map.mixed.required();
        for (var map : maps) {
            var b = map.mixed;
            long holes = 4L * (b.size() - b.live()) * b.stride;
            if (holes == 0) continue;
            if (required > limit) {
                map.compactBricks(b.size());
                required -= holes;
            } else if (tight && holes > (2L << 20)) {
                map.compactBricks(2048);
                break;
            }
        }
    }

    long bytes() {
        long total = 0;
        for (long bytes : capacity) total += bytes;
        return total;
    }

    void draw(
            List<LodBrickMap> maps,
            int layers,
            int width,
            int height,
            long copyBytes,
            @Nullable IrisLodPipeline pack,
            Runnable draw) {
        if (System.nanoTime() < retryAt) return;
        // Patches can remap additional Iris SSBOs into the same binding space.
        int count = pack == null ? BINDINGS : Math.max(BINDINGS, pack.getStorageBindings());
        if (previous.length < count) {
            previous = new int[count];
            start = new long[count];
            length = new long[count];
        }
        int binding = glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
        for (int i = 0; i < count; i++) {
            previous[i] = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, i);
            if (previous[i] != 0) {
                start[i] = glGetInteger64i(GL_SHADER_STORAGE_BUFFER_START, i);
                length[i] = glGetInteger64i(GL_SHADER_STORAGE_BUFFER_SIZE, i);
            }
        }
        try {
            changed = retryAt != 0;
            depthBytes = copyBytes + (pack == null ? 0 : 12L * width * height);
            int surfaceBytes = pack == null ? 12 : pack.surfaceBytes();
            reclaim(maps);
            if (!prepare(maps, layers, width, height, surfaceBytes)) {
                // A refused resize leaves the previous storage in place. Allow
                // the stream to shed pages before retrying, including after a resize.
                retryAt = System.nanoTime() + 1_000_000_000L;
                return;
            }
            retryAt = 0;
            // Traversal needs no biome tints. Stage pack water hits in the bottom buffer.
            for (int i = 0; i < BINDINGS; i++) {
                int slot = i == TINTS && pack != null ? PREVIOUS_FRAME : i;
                glBindBufferBase(TARGET, i, names[slot]);
            }
            draw.run();
            glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
            int previousFrame = names[PREVIOUS_FRAME];
            names[PREVIOUS_FRAME] = names[CURRENT_FRAME];
            names[CURRENT_FRAME] = previousFrame;
        } finally {
            for (int i = 0; i < count; i++) {
                if (previous[i] != 0 && length[i] > 0)
                    glBindBufferRange(TARGET, i, previous[i], start[i], length[i]);
                else glBindBufferBase(TARGET, i, previous[i]);
            }
            glBindBuffer(TARGET, binding);
        }
    }

    void bindHistory(boolean restoreTints) {
        // Resolve no longer needs occupancy or the traversal grid. Reuse their bindings.
        glBindBufferBase(TARGET, 4, names[PREVIOUS_FRAME]);
        if (restoreTints) glBindBufferBase(TARGET, TINTS, names[TINTS]);
        glBindBufferBase(TARGET, 6, names[CURRENT_FRAME]);
    }

    private boolean prepare(
            List<LodBrickMap> maps, int layers, int width, int height, int surfaceBytes) {
        for (int i = 0; i < WORLD_BUFFERS; i++) if (!upload(i, maps)) return false;
        // Two checkerboard planes, or one full plane when the pack owns both histories.
        long rays = (long) Math.ceilDiv(width, 2) * height;
        // The pack can reuse both histories, including an optional atlas UV plane.
        long history = 64L + (long) surfaceBytes * width * height;
        return reserve(6, LodSectionGrid.BYTES * layers)
                && reserve(7, 16L + 32L * rays)
                && reserve(PREVIOUS_FRAME, history)
                && reserve(CURRENT_FRAME, history);
    }

    private boolean reserve(int slot, long bytes) {
        if (capacity[slot] == bytes) return true;
        if (bytes > limit)
            throw new IllegalStateException("LOD pass exceeds GL block limit: " + bytes);
        if (names[slot] == 0) names[slot] = glGenBuffers();
        glBindBuffer(TARGET, names[slot]);
        glBufferData(TARGET, bytes, GL_DYNAMIC_COPY);
        if (glGetBufferParameteri64(TARGET, GL_BUFFER_SIZE) != bytes) return false;
        capacity[slot] = bytes;
        changed = true;
        return true;
    }

    private boolean upload(int i, List<LodBrickMap> maps) {
        int offset = 0;
        boolean resize = false;
        for (var map : maps) {
            var data = map.buffers[i];
            changed |= !data.dirty.isEmpty();
            resize |= data.base != offset || data.capacity < data.required() || shrink(data);
            offset += data.capacity;
        }
        if ((resize || offset * 4L != capacity[i]) && !repack(i, maps)) return false;

        glBindBuffer(TARGET, names[i]);
        for (var map : maps) {
            var data = map.buffers[i];
            // A warm cache fills long runs of adjacent records. Submit one contiguous
            // slice at a time, keeping sparse edits on the single-record path.
            for (int slot = data.dirty.nextSetBit(0);
                    slot >= 0;
                    slot = data.dirty.nextSetBit(slot)) {
                long offsetBytes = (data.base + slot * data.stride) * 4L;
                int end =
                        Math.min(
                                data.dirty.nextClearBit(slot),
                                slot + upload.capacity() / data.stride);
                if (end <= slot + 1) {
                    var row = data.getIfPresent(slot++);
                    glBufferSubData(TARGET, offsetBytes, row == null ? new int[data.stride] : row);
                } else {
                    upload.clear();
                    while (slot < end) {
                        var row = data.getIfPresent(slot++);
                        upload.put(row == null ? new int[data.stride] : row);
                    }
                    glBufferSubData(TARGET, offsetBytes, upload.flip());
                }
            }
            data.dirty.clear();
        }
        return true;
    }

    boolean overBudget() {
        return retryAt != 0 || (budget > 0 && bytes() + depthBytes > budget);
    }

    private boolean shrink(LodBuffer data) {
        int spare = data.capacity - data.required();
        if (spare < (1 << 18)) return false;
        if (data.capacity > data.required() * 1.5 && spare >= (4 << 20)) return true;
        // Wait for a compaction batch to finish before moving the entire SSBO.
        return overBudget()
                && (data.stride != LodBrickMap.BRICK_WORDS
                        || (data.size() - data.live()) * 4L * data.stride <= (2L << 20));
    }

    // One range per resident source. Move ranges only on growth, reclamation or a change of
    // sources.
    // Copy the old GPU data so teleporting never requires a full CPU upload.
    private boolean repack(int i, List<LodBrickMap> maps) {
        changed = true;
        long required = 0;
        for (var map : maps) required += map.buffers[i].required() * 4L;
        if (required > limit) return false;

        // Split headroom between sources. Round growth to whole eight-word material layers
        // so every base is an exact index in its shader array.
        long spare = ((limit - required) / maps.size() / 4) & ~7L;
        int[] sizes = new int[maps.size()];
        long bytes = 0;
        for (int j = 0; j < sizes.length; j++) {
            var data = maps.get(j).buffers[i];
            int size = shrink(data) ? data.required() : data.capacity;
            if (size < data.required())
                size = Math.max(1024, (data.required() + data.required() / 4 + 7) & ~7);
            sizes[j] = (int) Math.clamp((long) size, data.required(), data.required() + spare);
            bytes += sizes[j] * 4L;
        }
        int next = glGenBuffers();
        glBindBuffer(TARGET, next);
        glBufferData(TARGET, bytes, GL_DYNAMIC_DRAW);
        if (glGetBufferParameteri64(TARGET, GL_BUFFER_SIZE) != bytes) {
            glDeleteBuffers(next);
            return false;
        }
        // Spatial directories can be read without an existing reference.
        if (i == 0 || i == 4)
            glClearBufferData(TARGET, GL_R32UI, GL_RED_INTEGER, GL_UNSIGNED_INT, (ByteBuffer) null);
        int reader = glGetInteger(GL_COPY_READ_BUFFER_BINDING);
        glBindBuffer(GL_COPY_READ_BUFFER, names[i]);
        try {
            int base = 0;
            for (int j = 0; j < sizes.length; j++) {
                var data = maps.get(j).buffers[i];
                if (data.capacity > 0)
                    glCopyBufferSubData(
                            GL_COPY_READ_BUFFER,
                            TARGET,
                            data.base * 4L,
                            base * 4L,
                            Math.min(data.capacity, sizes[j]) * 4L);
                data.base = base;
                data.capacity = sizes[j];
                base += sizes[j];
            }
        } finally {
            glBindBuffer(GL_COPY_READ_BUFFER, reader);
        }
        if (names[i] != 0) glDeleteBuffers(names[i]);
        capacity[i] = bytes;
        names[i] = next;
        return true;
    }

    @Override
    public void close() {
        for (int name : names) if (name != 0) glDeleteBuffers(name);
    }
}
