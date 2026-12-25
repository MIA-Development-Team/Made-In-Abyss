package com.altnoir.mementoinabyss.impl.lod.client;

import static org.lwjgl.opengl.GL43C.*;

import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import java.nio.ByteBuffer;
import java.util.List;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.opengl.GL;

/** Blaze3D does not expose shader storage bindings. Confine raw GL state to the LOD draw. */
final class LodGpuBuffers implements AutoCloseable {
    private static final int TARGET = GL_SHADER_STORAGE_BUFFER;
    private static final int BINDINGS = 6;
    private static final long DIRECTORY_BYTES = (long) LodClipmap.slots(256) * 4 * Integer.BYTES;
    private final int[] names = new int[BINDINGS];
    private final long[] capacity = new long[BINDINGS];
    private final int[] previous = new int[BINDINGS];
    private final long[] start = new long[BINDINGS], length = new long[BINDINGS];
    private final long limit = glGetInteger64(GL_MAX_SHADER_STORAGE_BLOCK_SIZE);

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
        return checkLimits(
                glGetInteger(GL_MAX_SHADER_STORAGE_BUFFER_BINDINGS),
                glGetInteger(GL_MAX_FRAGMENT_SHADER_STORAGE_BLOCKS),
                glGetInteger64(GL_MAX_SHADER_STORAGE_BLOCK_SIZE));
    }

    static @Nullable String checkLimits(int bindings, int fragmentBlocks, long blockBytes) {
        if (bindings < BINDINGS) return "SSBO bindings " + bindings + " < " + BINDINGS;
        if (fragmentBlocks < BINDINGS)
            return "fragment SSBO blocks " + fragmentBlocks + " < " + BINDINGS;
        if (blockBytes < DIRECTORY_BYTES)
            return "SSBO block size " + blockBytes + " < " + DIRECTORY_BYTES;
        return null;
    }

    boolean underPressure(List<LodBrickMap> maps) {
        long live = 0, mixed = 0;
        for (var map : maps) {
            for (var b : map.buffers) live += 4L * b.live() * b.stride;
            mixed += 4L * map.mixed.live() * map.mixed.stride;
        }
        // Leave room for the next upload and allocator growth before a GL limit is hit.
        return live > (540L << 20) || mixed > limit * 7 / 10;
    }

    long bytes() {
        long total = 0;
        for (long bytes : capacity) total += bytes;
        return total;
    }

    void draw(List<LodBrickMap> maps, Runnable draw) {
        int binding = glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
        for (int i = 0; i < names.length; i++) {
            previous[i] = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, i);
            if (previous[i] != 0) {
                start[i] = glGetInteger64i(GL_SHADER_STORAGE_BUFFER_START, i);
                length[i] = glGetInteger64i(GL_SHADER_STORAGE_BUFFER_SIZE, i);
            }
        }
        try {
            for (int i = 0; i < names.length; i++) {
                upload(i, maps);
                glBindBufferBase(TARGET, i, names[i]);
            }
            draw.run();
        } finally {
            for (int i = 0; i < names.length; i++) {
                if (previous[i] != 0 && length[i] > 0)
                    glBindBufferRange(TARGET, i, previous[i], start[i], length[i]);
                else glBindBufferBase(TARGET, i, previous[i]);
            }
            glBindBuffer(TARGET, binding);
        }
    }

    private void upload(int i, List<LodBrickMap> maps) {
        int offset = 0;
        boolean resize = false;
        for (var map : maps) {
            var data = map.buffers[i];
            resize |= data.base != offset || data.capacity < data.required();
            offset += data.capacity;
        }
        if (resize || offset * 4L != capacity[i]) repack(i, maps);

        glBindBuffer(TARGET, names[i]);
        for (var map : maps) {
            var data = map.buffers[i];
            for (int slot = data.dirty.nextSetBit(0);
                    slot >= 0;
                    slot = data.dirty.nextSetBit(slot + 1)) {
                var row = data.getIfPresent(slot);
                glBufferSubData(
                        TARGET,
                        (data.base + slot * data.stride) * 4L,
                        row == null ? new int[data.stride] : row);
            }
            data.dirty.clear();
        }
    }

    // One range per resident source. Only growth or a change of sources moves these ranges.
    // Copy the old GPU data so teleporting never requires a full CPU upload.
    private void repack(int i, List<LodBrickMap> maps) {
        long required = 0;
        for (var map : maps) required += map.buffers[i].required() * 4L;
        if (required > limit)
            throw new IllegalStateException("LOD storage exceeds GL block limit: " + required);

        // Split headroom between sources. Round growth to whole eight-word material layers
        // so every base is an exact index in its shader array.
        long spare = ((limit - required) / maps.size() / 4) & ~7L;
        int[] sizes = new int[maps.size()];
        long bytes = 0;
        for (int j = 0; j < sizes.length; j++) {
            var data = maps.get(j).buffers[i];
            int size = data.capacity;
            if (size < data.required()) size = Math.max(1024, (size + size / 4) & ~7);
            sizes[j] = (int) Math.clamp((long) size, data.required(), data.required() + spare);
            bytes += sizes[j] * 4L;
        }
        int next = glGenBuffers();
        glBindBuffer(TARGET, next);
        glBufferData(TARGET, bytes, GL_DYNAMIC_DRAW);
        if (glGetBufferParameteri64(TARGET, GL_BUFFER_SIZE) != bytes) {
            glDeleteBuffers(next);
            throw new IllegalStateException("Cannot allocate LOD storage: " + bytes);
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
    }

    @Override
    public void close() {
        for (int name : names) if (name != 0) glDeleteBuffers(name);
    }
}
