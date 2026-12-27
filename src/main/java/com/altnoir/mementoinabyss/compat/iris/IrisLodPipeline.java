package com.altnoir.mementoinabyss.compat.iris;

import static net.irisshaders.iris.gl.uniform.UniformUpdateFrequency.PER_FRAME;
import static org.lwjgl.opengl.GL43C.*;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.impl.lod.client.LodRenderer;
import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.TextureFormat;
import it.unimi.dsi.fastutil.ints.Int2IntArrayMap;
import java.io.IOException;
import java.util.Arrays;
import java.util.stream.IntStream;
import lombok.Getter;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.gl.IrisRenderSystem;
import net.irisshaders.iris.gl.buffer.ShaderStorageBufferHolder;
import net.irisshaders.iris.gl.framebuffer.GlFramebuffer;
import net.irisshaders.iris.gl.program.ComputeProgram;
import net.irisshaders.iris.gl.program.Program;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.sampler.SamplerHolder;
import net.irisshaders.iris.gl.texture.InternalTextureFormat;
import net.irisshaders.iris.gl.uniform.UniformHolder;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.shaderpack.programs.ProgramSet;
import net.irisshaders.iris.targets.RenderTargets;
import net.irisshaders.iris.uniforms.CapturedRenderingState;
import net.irisshaders.iris.uniforms.custom.CustomUniforms;
import net.irisshaders.iris.vertices.ImmediateState;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector2f;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.GL;

/** One per Iris world pipeline. Pack programs and color targets live exactly as long as the pack. */
public final class IrisLodPipeline implements AutoCloseable {
    public interface Provider {
        @Nullable IrisLodPipeline mia$lodPipeline();
    }

    private static final float[] CLEAR_DEPTH = {1.0f};
    private final IrisLodShader shader;
    private final Transform projection = new Transform();
    private final Transform modelView = new Transform();
    private final Transform viewProjection = new Transform();
    private final Vector2f depth = new Vector2f();
    private final Pass opaque = new Pass(), water = new Pass();
    private final Pass nativeDepth = new Pass();
    private final int[] bindings;
    private final int[] blendState;
    private final Int2IntArrayMap historySources = new Int2IntArrayMap();
    @Getter private final int storageBindings;
    private final Matrix4f scratch = new Matrix4f();
    private @Nullable ShaderStorageBufferHolder buffers;
    private @Nullable ComputeProgram offset;
    private CustomUniforms uniforms;
    private GlTexture empty;
    private @Nullable GpuTexture mainDepth;
    private int vao;
    private boolean arbBlend;
    @Getter private int width, height;
    @Getter private boolean ready;
    @Getter private boolean atlasUv;

    public static @Nullable IrisLodPipeline create(ProgramSet programs) {
        if (programs instanceof IrisLodShader.Source source) {
            var shader = source.mia$lodShader();
            if (shader != null) return new IrisLodPipeline(shader);
        }
        if (MementoInAbyss.CONFIGS.graphsSection.crossDimensionLodEnabled.get())
            MementoInAbyss.LOGGER.info(
                    "LOD inactive for {}: no Voxy v1 program for this dimension",
                    Iris.getCurrentPackName());
        return null;
    }

    private IrisLodPipeline(IrisLodShader shader) {
        this.shader = shader;
        bindings =
                shader.ssbos().keySet().stream()
                        .mapToInt(Integer::intValue)
                        .filter(i -> i != -1)
                        .toArray();
        storageBindings = bindings.length == 0 ? 0 : binding(bindings.length - 1) + 1;
        blendState = new int[4 * shader.translucentDrawBuffers().length];
    }

    // 3, 4 and 6 hold materials and both resolved surfaces. Other slots are free during emission.
    static int binding(int i) {
        return i < 3 ? i : i == 3 ? 5 : i + 3;
    }

    public void addUniforms(UniformHolder uniforms) {
        projection.register(uniforms, "vxProj");
        modelView.register(uniforms, "vxModelView");
        viewProjection.register(uniforms, "vxViewProj");
        uniforms.uniform1i(PER_FRAME, "vxRenderDistance", () -> LodRenderer.requestedRadius() / 16)
                .uniform1i(PER_FRAME, "miaUvPlane", () -> 4 * width * height)
                .uniform2f(PER_FRAME, "miaDepth", () -> depth);
    }

    public void addSamplers(SamplerHolder samplers) {
        samplers.addDynamicSampler(() -> texture(opaque), GlSampler.NEAREST, "vxDepthTexOpaque");
        samplers.addDynamicSampler(() -> texture(water), GlSampler.NEAREST, "vxDepthTexTrans");
    }

    // The translucent patch may already sample this frame's opaque depth.
    private int texture(Pass pass) {
        return pass.drawn ? pass.texture.glId() : empty.glId();
    }

    public void compile(
            IrisRenderingPipeline pipeline,
            RenderTargets targets,
            @Nullable ShaderStorageBufferHolder buffers) {
        clearTexture(1, 1);
        try {
            validateTargets(targets, shader.opaqueDrawBuffers());
            validateTargets(targets, shader.translucentDrawBuffers());
            validateBlend();
            this.buffers = buffers;
            if (bindings.length > 0) {
                if (buffers == null)
                    throw new IllegalArgumentException("Iris has no storage buffers");
                if (storageBindings > glGetInteger(GL_MAX_SHADER_STORAGE_BUFFER_BINDINGS))
                    throw new IllegalArgumentException("Too many LOD storage buffers");
                for (int index : bindings) buffers.getBufferIndex(index);
            }
            uniforms = pipeline.getCustomUniforms();
            var declarations = shader.declarations(uniforms);
            if (shader.taaOffset() != null) offset = shader.compileOffset(uniforms, declarations);
            opaque.program =
                    shader.compile(pipeline, declarations, shader.solidPatch(), false, bindings);
            if (shader.waterPatch() != null)
                water.program =
                        shader.compile(pipeline, declarations, shader.waterPatch(), true, bindings);
            // Only allocate the extra UV plane if GLSL actually kept the parameter.
            atlasUv = opaque.usesAtlasUv() || water.usesAtlasUv();
            var flipped = pipeline.getFlippedAfterPrepare();
            opaque.framebuffer = targets.createDHFramebuffer(flipped, shader.opaqueDrawBuffers());
            water.framebuffer =
                    targets.createDHFramebuffer(flipped, shader.translucentDrawBuffers());
            // Voxy reprojects the combined depth only for matching input and output viewports.
            if (!shader.excludeLodsFromVanillaDepth()
                    && (shader.useViewportDims() || shader.scaleX() == 1 && shader.scaleY() == 1)) {
                nativeDepth.program = IrisLodShader.compileDepth(this, uniforms);
                nativeDepth.framebuffer = targets.createDHFramebuffer(flipped, new int[0]);
            }
            collectHistoryTargets(targets);
            vao = glGenVertexArrays();
            ready = true;
            MementoInAbyss.LOGGER.info(
                    "LOD connected to Iris pack {} (Voxy v1, scale {} x {}, jitter {})",
                    Iris.getCurrentPackName(),
                    shader.scaleX(),
                    shader.scaleY(),
                    offset != null);
        } catch (IOException | RuntimeException failure) {
            MementoInAbyss.LOGGER.warn(
                    "Cannot link LOD programs for Iris pack {}",
                    Iris.getCurrentPackName(),
                    failure);
        }
    }

    private void validateBlend() {
        if (shader.waterPatch() == null || shader.blending().isEmpty()) return;
        // Minecraft's 3.3 context can expose only the ARB entry point used by Iris.
        var gl = GL.getCapabilities();
        arbBlend = gl.GL_ARB_draw_buffers_blend && gl.glBlendFuncSeparateiARB != 0;
        boolean coreBlend = gl.OpenGL40 && gl.glBlendFuncSeparatei != 0;
        if (gl.glGetIntegeri_v == 0
                || gl.glEnablei == 0
                || gl.glDisablei == 0
                || (!arbBlend && !coreBlend)) {
            throw new IllegalStateException("Indexed blending unavailable for translucent LOD");
        }
    }

    // On Intel Arc, glCopyTexSubImage2D fails between normalized RGBA16 textures.
    // Track only the pack's LOD attachments, with Iris's main texture as destination.
    private void collectHistoryTargets(RenderTargets targets) {
        var gl = GL.getCapabilities();
        if (gl.glCopyImageSubData == 0
                || (!gl.OpenGL43 && !gl.GL_ARB_copy_image)
                || !"Intel".equals(glGetString(GL_VENDOR))) return;
        IntStream.concat(
                        Arrays.stream(shader.opaqueDrawBuffers()),
                        Arrays.stream(shader.translucentDrawBuffers()))
                .mapToObj(targets::get)
                .filter(t -> t != null && t.getInternalFormat() == InternalTextureFormat.RGBA16)
                .forEach(t -> historySources.put(t.getMainTexture(), t.getAltTexture()));
    }

    public boolean copyHistory(int width, int height) {
        if (historySources.isEmpty()) return false;
        int dst = glGetInteger(GL_TEXTURE_BINDING_2D);
        int src = historySources.get(dst);
        if (src == 0) return false;
        glCopyImageSubData(
                src, GL_TEXTURE_2D, 0, 0, 0, 0, dst, GL_TEXTURE_2D, 0, 0, 0, 0, width, height, 1);
        return true;
    }

    private static void validateTargets(RenderTargets targets, int[] ids) {
        if (ids.length > glGetInteger(GL_MAX_DRAW_BUFFERS)
                || Arrays.stream(ids).distinct().count() != ids.length
                || Arrays.stream(ids)
                        .anyMatch(id -> id < 0 || id >= targets.getRenderTargetCount())) {
            throw new IllegalArgumentException(
                    "Invalid Iris LOD draw buffers " + Arrays.toString(ids));
        }
    }

    // texelFetch is not normalized. Even before a frame has any LOD data the
    // depth samplers must have the pack's real size and contain far depth.
    private void clearTexture(int w, int h) {
        if (empty != null) empty.close();
        empty = depthTexture(w, h);
        RenderSystem.getDevice().createCommandEncoder().clearDepthTexture(empty, 1.0);
    }

    public void beginFrame() {
        opaque.drawn = water.drawn = false;
        if (!ready) return;
        var target = Minecraft.getInstance().getMainRenderTarget();
        width = Math.max(1, (int) (target.width * shader.scaleX()));
        height = Math.max(1, (int) (target.height * shader.scaleY()));
        if (empty.getWidth(0) != width || empty.getHeight(0) != height) clearTexture(width, height);
        // Keep the exact screen transform, including view bob. The pack reconstructs
        // [-1,1] NDC with its own 16..48000 depth range independently of GL clip control.
        float near = 16.0f, far = 16.0f * 3000.0f;
        depth.set((far + near) / (far - near), -2f * near * far / (far - near));
        var p = CapturedRenderingState.INSTANCE.getGbufferProjection();
        projection.update(
                scratch.set(p)
                        .m02(p.m03() * depth.x)
                        .m12(p.m13() * depth.x)
                        .m22(p.m23() * depth.x)
                        .m32(p.m33() * depth.x + depth.y));
        modelView.update(CapturedRenderingState.INSTANCE.getGbufferModelView());
        viewProjection.update(projection.current.mul(modelView.current, scratch));
    }

    public int surfaceBytes() {
        return atlasUv ? 20 : 16;
    }

    public boolean useViewportDims() {
        return shader.useViewportDims();
    }

    public boolean hasOffset() {
        return offset != null;
    }

    // The pack supplies an arbitrary, frame-constant vec2 expression. Evaluate it once
    // into the hit buffer instead of reading it back or running it per pixel.
    public void writeOffset() {
        if (offset == null) return;
        int previous = glGetInteger(GL_CURRENT_PROGRAM);
        try {
            offset.use();
            uniforms.push(offset);
            glDispatchCompute(1, 1, 1);
            glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
        } finally {
            ComputeProgram.unbind();
            GlStateManager._glUseProgram(previous);
        }
    }

    private static final class Transform {
        final Matrix4f current = new Matrix4f(),
                inverse = new Matrix4f(),
                previous = new Matrix4f();
        boolean valid;

        void update(Matrix4fc value) {
            previous.set(valid ? current : value);
            current.set(value).invert(inverse);
            valid = true;
        }

        void register(UniformHolder uniforms, String name) {
            uniforms.uniformMatrix(PER_FRAME, name, () -> current)
                    .uniformMatrix(PER_FRAME, name + "Inv", () -> inverse)
                    .uniformMatrix(PER_FRAME, name + "Prev", () -> previous);
        }
    }

    // Entry, interval and material extraction only write SSBOs. Iris must never substitute
    // a mesh program for one of these empty-vertex fullscreen pipelines.
    public void setPipeline(RenderPass pass, RenderPipeline pipeline) {
        boolean before = ImmediateState.bypass;
        try {
            ImmediateState.bypass = true;
            pass.setPipeline(pipeline);
        } finally {
            ImmediateState.bypass = before;
        }
    }

    // Called immediately after the SSBO-only resolve, with the same viewport and no scissor.
    public void draw(GpuTexture sceneDepth) {
        int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING),
                draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        int program = glGetInteger(GL_CURRENT_PROGRAM),
                array = glGetInteger(GL_VERTEX_ARRAY_BINDING);
        int depthFunc = glGetInteger(GL_DEPTH_FUNC);
        try {
            // Iris reattaches the main depth to owned framebuffers when it changes.
            if (mainDepth != sceneDepth) {
                opaque.resize(width, height);
                water.resize(width, height);
                mainDepth = sceneDepth;
            }
            glBindVertexArray(vao);
            if (buffers != null) {
                for (int i = 0; i < bindings.length; i++) {
                    int slot = binding(i);
                    glBindBufferBase(
                            GL_SHADER_STORAGE_BUFFER, slot, buffers.getBufferIndex(bindings[i]));
                }
            }
            GlStateManager._colorMask(15);
            GlStateManager._enableDepthTest();
            GlStateManager._depthMask(true);
            GlStateManager._depthFunc(GL_LEQUAL);
            opaque.framebuffer.bind();
            glClearBufferfv(GL_DEPTH, 0, CLEAR_DEPTH);
            opaque.emit(uniforms);
            opaque.drawn = true;

            // vxDepthTexTrans includes the nearest opaque surface even on dry land.
            water.framebuffer.bindAsDrawBuffer();
            glBlitFramebuffer(
                    0, 0, width, height, 0, 0, width, height, GL_DEPTH_BUFFER_BIT, GL_NEAREST);
            water.framebuffer.bind();
            if (water.program != null) {
                applyBlend();
                try {
                    water.emit(uniforms);
                } finally {
                    restoreBlend();
                }
            }
            water.drawn = true;
            if (nativeDepth.program != null) {
                GlStateManager._colorMask(0);
                nativeDepth.framebuffer.bind();
                nativeDepth.emit(uniforms);
            }
        } catch (RuntimeException failure) {
            ready = false;
            opaque.drawn = water.drawn = false;
            MementoInAbyss.LOGGER.warn("LOD disabled for this Iris pipeline", failure);
        } finally {
            Program.unbind();
            GlStateManager._viewport(0, 0, sceneDepth.getWidth(0), sceneDepth.getHeight(0));
            GlStateManager._glUseProgram(program);
            glBindVertexArray(array);
            GlStateManager._depthFunc(depthFunc);
            GlStateManager._disableDepthTest();
            GlStateManager._depthMask(false);
            GlStateManager._colorMask(0);
            GlStateManager._glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
            GlStateManager._glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
        }
    }

    // The SSBO-only pass has disabled blending. Restore indexed factors as well so
    // Minecraft's cached, non-indexed blend function stays in sync with GL.
    private void applyBlend() {
        for (var entry : shader.blending()) {
            int i = entry.index();
            var mode = entry.mode();
            int base = i * 4;
            blendState[base] = glGetIntegeri(GL_BLEND_SRC_RGB, i);
            blendState[base + 1] = glGetIntegeri(GL_BLEND_DST_RGB, i);
            blendState[base + 2] = glGetIntegeri(GL_BLEND_SRC_ALPHA, i);
            blendState[base + 3] = glGetIntegeri(GL_BLEND_DST_ALPHA, i);
            glEnablei(GL_BLEND, i);
            setBlend(i, mode.srcRgb(), mode.dstRgb(), mode.srcAlpha(), mode.dstAlpha());
        }
    }

    private void restoreBlend() {
        for (var entry : shader.blending()) {
            int i = entry.index();
            int base = i * 4;
            glDisablei(GL_BLEND, i);
            setBlend(
                    i,
                    blendState[base],
                    blendState[base + 1],
                    blendState[base + 2],
                    blendState[base + 3]);
        }
    }

    private void setBlend(int index, int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
        if (arbBlend)
            IrisRenderSystem.blendFuncSeparatei(index, srcRgb, dstRgb, srcAlpha, dstAlpha);
        else glBlendFuncSeparatei(index, srcRgb, dstRgb, srcAlpha, dstAlpha);
    }

    private static GlTexture depthTexture(int width, int height) {
        return (GlTexture)
                RenderSystem.getDevice()
                        .createTexture(
                                "Iris LOD depth",
                                GpuTexture.USAGE_RENDER_ATTACHMENT
                                        | GpuTexture.USAGE_TEXTURE_BINDING
                                        | GpuTexture.USAGE_COPY_DST,
                                TextureFormat.DEPTH32,
                                width,
                                height,
                                1,
                                1);
    }

    @Override
    public void close() {
        ready = false;
        opaque.drawn = water.drawn = false;
        if (offset != null) offset.destroy();
        opaque.close();
        water.close();
        nativeDepth.close();
        mainDepth = null;
        if (empty != null) empty.close();
        if (vao != 0) glDeleteVertexArrays(vao);
    }

    private static final class Pass {
        private @Nullable Program program;
        private boolean drawn;
        private GlFramebuffer framebuffer;
        private GlTexture texture;

        @SuppressWarnings("deprecation")
        boolean usesAtlasUv() {
            return program != null
                    && glGetUniformLocation(program.getProgramId(), "miaUvPlane") >= 0;
        }

        void resize(int width, int height) {
            if (texture == null || texture.getWidth(0) != width || texture.getHeight(0) != height) {
                if (texture != null) texture.close();
                texture = depthTexture(width, height);
            }
            framebuffer.addDepthAttachment(texture);
            int status = framebuffer.getStatus();
            if (status != GL_FRAMEBUFFER_COMPLETE)
                throw new IllegalStateException(
                        "Incomplete Iris LOD framebuffer: 0x" + Integer.toHexString(status));
        }

        void emit(CustomUniforms uniforms) {
            if (program == null) return;
            program.use();
            uniforms.push(program);
            glDrawArrays(GL_TRIANGLES, 0, 3);
        }

        void close() {
            // Iris's RenderTargets owns the framebuffer and its color attachments.
            if (program != null) program.destroy();
            if (texture != null) texture.close();
        }
    }
}
