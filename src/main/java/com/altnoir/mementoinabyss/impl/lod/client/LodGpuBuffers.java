package com.altnoir.mementoinabyss.impl.lod.client;

import static org.lwjgl.opengl.GL43C.*;

import java.nio.ByteBuffer;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.opengl.GL;

/** Blaze3D does not expose shader storage bindings. Confine raw GL state to the LOD draw. */
final class LodGpuBuffers implements AutoCloseable {
    private static final int TARGET = GL_SHADER_STORAGE_BUFFER;
    private static final int BINDINGS = 4;
    private static final long DIRECTORY_BYTES =
            (long) LodBrickMap.DIRECTORY_SIDE * LodBrickMap.DIRECTORY_SIDE * 4 * Integer.BYTES;
    private final LodBuffer[] data;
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

    LodGpuBuffers(LodBrickMap map, LodBuffer materials) {
        data = new LodBuffer[] {map.columns, map.stacks, map.mixed, materials};
    }

    long bytes() {
        return capacity[0] + capacity[1] + capacity[2] + capacity[3];
    }

    void draw(Runnable draw) {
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
                upload(i);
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

    private void upload(int i) {
        LodBuffer buffer = data[i];
        long stride = buffer.stride * 4L;
        long required = Math.max(1, buffer.size()) * stride;
        if (required > limit)
            throw new IllegalStateException("LOD storage exceeds GL block limit: " + required);
        if (required > capacity[i]) {
            long bytes = Math.clamp(Math.max(4096L, capacity[i] * 2), required, limit);
            int next = glGenBuffers();
            glBindBuffer(TARGET, next);
            glBufferData(TARGET, bytes, GL_DYNAMIC_DRAW);
            if (glGetBufferParameteri64(TARGET, GL_BUFFER_SIZE) != bytes) {
                glDeleteBuffers(next);
                throw new IllegalStateException("Cannot allocate LOD storage: " + bytes);
            }
            if (names[i] != 0) {
                int reader = glGetInteger(GL_COPY_READ_BUFFER_BINDING);
                glBindBuffer(GL_COPY_READ_BUFFER, names[i]);
                glCopyBufferSubData(GL_COPY_READ_BUFFER, TARGET, 0, 0, capacity[i]);
                glBindBuffer(GL_COPY_READ_BUFFER, reader);
                glDeleteBuffers(names[i]);
            } else if (i == 0) {
                // Only the directory is accessed without a live reference.
                glClearBufferData(
                        TARGET, GL_R32UI, GL_RED_INTEGER, GL_UNSIGNED_INT, (ByteBuffer) null);
            }
            capacity[i] = bytes;
            names[i] = next;
        } else if (buffer.dirty.isEmpty()) return;
        else glBindBuffer(TARGET, names[i]);

        for (int slot = buffer.dirty.nextSetBit(0);
                slot >= 0;
                slot = buffer.dirty.nextSetBit(slot + 1)) {
            int[] row = buffer.getIfPresent(slot);
            glBufferSubData(TARGET, slot * stride, row == null ? new int[buffer.stride] : row);
        }
        buffer.dirty.clear();
    }

    @Override
    public void close() {
        for (int name : names) if (name != 0) glDeleteBuffers(name);
    }
}
