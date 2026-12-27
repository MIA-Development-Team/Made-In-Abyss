package com.altnoir.mementoinabyss.impl.lod.client;

import static org.lwjgl.opengl.GL43C.*;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import com.altnoir.mementoinabyss.impl.lod.LodView;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/** Builds the nearby section and empty-space index shared by all HDDA passes. */
final class LodSectionGrid implements AutoCloseable {
    // Mirrors GRID_WORDS in lod_grid.glsl.
    static final long BYTES = 64L * 64 * 64 * 5 * Integer.BYTES;

    private int build, expand, visibility, result;
    private long fence, lastSample;
    private @Nullable LodView sampled;

    // Resolve has finished using binding 4. Read a tiny summary on a later frame,
    // never waiting for the GPU or mapping the full history on the render thread.
    void sample(LodView view, int width, int height, boolean zeroToOne, boolean gbuffer) {
        if (fence != 0) return;
        // Still views need only the one-second heartbeat. Resume at 4 Hz on movement.
        long now = System.nanoTime();
        if (sampled != null
                && (now - lastSample < 250_000_000L
                        || (now - lastSample < 1_000_000_000L && sampled.near(view, 1)))) return;
        int previous = glGetInteger(GL_CURRENT_PROGRAM);
        try {
            if (result == 0) {
                visibility = compile("#version 430 core\n", "lod/visibility.comp");
                result = glGenBuffers();
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, result);
                glBufferData(GL_SHADER_STORAGE_BUFFER, 8L * LodView.TILES, GL_STREAM_READ);
            }
            glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 4, result);
            glUseProgram(visibility);
            glUniform3i(0, width, height, gbuffer ? 2 : zeroToOne ? 1 : 0);
            glDispatchCompute(LodView.COLUMNS, LodView.ROWS, 1);
            glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
            fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            sampled = view;
            lastSample = now;
        } finally {
            glUseProgram(previous);
        }
    }

    record Feedback(LodView view, long[] bands) {}

    @Nullable Feedback poll() {
        if (fence == 0) return null;
        int status = glClientWaitSync(fence, 0, 0);
        if (status == GL_TIMEOUT_EXPIRED) return null;
        glDeleteSync(fence);
        fence = 0;
        if (status == GL_WAIT_FAILED || sampled == null) return null;
        int[] bits = new int[LodView.TILES * 2];
        int previous = glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
        try {
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, result);
            glGetBufferSubData(GL_SHADER_STORAGE_BUFFER, 0, bits);
        } finally {
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, previous);
        }
        long[] bands = new long[LodView.TILES];
        for (int i = 0; i < bands.length; i++)
            bands[i] = Integer.toUnsignedLong(bits[2 * i]) | ((long) bits[2 * i + 1] << 32);
        return new Feedback(sampled, bands);
    }

    void invalidate() {
        sampled = null;
    }

    void rebuild(List<LodRaycaster.Layer> layers, Vec3 eye) {
        if (build == 0) {
            String header =
                    "#version 430 core\n#define GRID_WRITE\n"
                            + source("include/lod_grid.glsl")
                            + "\n";
            build = compile(header, "lod/grid.comp");
            expand = compile(header, "lod/expand.comp");
        }
        int previous = glGetInteger(GL_CURRENT_PROGRAM);
        try {
            glUseProgram(build);
            for (int i = 0; i < layers.size(); i++) {
                var layer = layers.get(i);
                var map = layer.map();
                glUniform4i(
                        0,
                        (int) Math.floor(eye.x) >> 4,
                        (int) Math.floor(eye.y - layer.minY()) >> 4,
                        (int) Math.floor(eye.z) >> 4,
                        LodClipmap.levels(layer.radius(), layer.discovery()));
                glUniform4i(
                        1,
                        map.directory.base / 4,
                        map.stacks.base,
                        map.masks.base / 2,
                        layer.height() >> 4);
                glUniform1i(2, i);
                glDispatchCompute(8, 16, 16);
            }
            glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);

            glUseProgram(expand);
            for (int axis = 0; axis < 3; axis++) {
                glUniform1i(0, axis);
                glDispatchCompute(64, layers.size(), 1);
                glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
            }
        } finally {
            glUseProgram(previous);
        }
    }

    // Blaze3D manages the fragment pipelines, but has no compute shader type.
    private static String source(String file) {
        var resources = Minecraft.getInstance().getResourceManager();
        try (var input = resources.open(MementoInAbyss.asResource("shaders/" + file))) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot load LOD shader " + file, e);
        }
    }

    private static int compile(String header, String file) {
        int shader = glCreateShader(GL_COMPUTE_SHADER);
        int program = glCreateProgram();
        try {
            glShaderSource(shader, header, source(file));
            glCompileShader(shader);
            if (glGetShaderi(shader, GL_COMPILE_STATUS) == GL_FALSE)
                throw new IllegalStateException(file + ": " + glGetShaderInfoLog(shader));
            glAttachShader(program, shader);
            glLinkProgram(program);
            if (glGetProgrami(program, GL_LINK_STATUS) == GL_FALSE)
                throw new IllegalStateException(file + ": " + glGetProgramInfoLog(program));
            return program;
        } catch (RuntimeException e) {
            glDeleteProgram(program);
            throw e;
        } finally {
            glDeleteShader(shader);
        }
    }

    @Override
    public void close() {
        if (build != 0) glDeleteProgram(build);
        if (expand != 0) glDeleteProgram(expand);
        if (visibility != 0) glDeleteProgram(visibility);
        if (result != 0) glDeleteBuffers(result);
        if (fence != 0) glDeleteSync(fence);
        fence = 0;
        build = expand = visibility = result = 0;
        invalidate();
    }
}
