package com.altnoir.mementoinabyss.impl.lod.client;

import static org.lwjgl.opengl.GL43C.GL_SHADER_STORAGE_BARRIER_BIT;
import static org.lwjgl.opengl.GL43C.glMemoryBarrier;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import com.altnoir.mementoinabyss.impl.lod.LodView;
import com.altnoir.mementoinabyss.impl.lod.client.LodSectionGrid.Feedback;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.ColorTargetState;
import com.mojang.blaze3d.pipeline.DepthStencilState;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.shaders.UniformType;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import net.minecraft.client.Minecraft;
import net.minecraft.client.TextureFilteringMethod;
import net.minecraft.data.AtlasIds;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RegisterRenderPipelinesEvent;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;

/** Trace alternating pixels, shade fluid intervals, then resolve solids and history at native size. */
public final class LodRaycaster implements AutoCloseable {
    // Local, below, above. See lod_view.glsl for the matching std140 layout.
    static final int MAX_LAYERS = 3;
    private static final int FRAME_OFFSET = 96 + MAX_LAYERS * 48;
    private static final int VIEW_BYTES = FRAME_OFFSET + 48;

    record Layer(
            LodBrickMap map,
            int minY,
            int height,
            int radius,
            int discovery,
            GpuTextureView lightmap) {}

    private static final RenderPipeline[] TRACE = {
        pipeline("entry", "trace"),
        pipeline("interval", "trace"),
        pipeline("water", "water"),
        pipeline("complex", "trace")
    };
    private static final RenderPipeline RESOLVE = pipeline("resolve", "resolve");

    private static RenderPipeline pipeline(String stage, String shader) {
        var builder =
                RenderPipeline.builder()
                        .withLocation(MementoInAbyss.asResource("pipeline/lod_" + stage))
                        .withVertexShader(MementoInAbyss.asResource("core/lod"))
                        .withFragmentShader(MementoInAbyss.asResource("core/lod_" + shader))
                        .withShaderDefine("LOD_" + stage.toUpperCase(Locale.ROOT))
                        .withSampler("Sampler0")
                        .withSampler("SceneDepth")
                        .withUniform("Globals", UniformType.UNIFORM_BUFFER)
                        .withUniform("Projection", UniformType.UNIFORM_BUFFER)
                        .withUniform("LodView", UniformType.UNIFORM_BUFFER)
                        .withVertexFormat(DefaultVertexFormat.EMPTY, VertexFormat.Mode.TRIANGLES)
                        .withCull(false);
        if (!stage.equals("entry") && !stage.equals("interval")) {
            builder.withSampler("Light0")
                    .withSampler("Light1")
                    .withSampler("Light2")
                    .withUniform("Fog", UniformType.UNIFORM_BUFFER);
        }
        if (stage.equals("resolve")) {
            builder.withColorTargetState(
                            new ColorTargetState(BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA))
                    .withDepthStencilState(DepthStencilState.DEFAULT);
        } else {
            // The intermediate passes only write to shader storage.
            builder.withColorTargetState(
                    new ColorTargetState(Optional.empty(), ColorTargetState.WRITE_NONE));
        }
        return builder.build();
    }

    static @Nullable String unavailableReason = "pipeline not registered";

    public static void registerPipeline(RegisterRenderPipelinesEvent event) {
        try {
            unavailableReason = LodGpuBuffers.unsupportedReason();
        } catch (RuntimeException failure) {
            unavailableReason = "GPU capability check failed";
            MementoInAbyss.LOGGER.warn("LOD disabled: {}", unavailableReason, failure);
            return;
        }
        if (unavailableReason == null) {
            for (var pipeline : TRACE) event.registerPipeline(pipeline);
            event.registerPipeline(RESOLVE);
        } else MementoInAbyss.LOGGER.warn("LOD disabled: {}", unavailableReason);
    }

    private final LodGpuBuffers buffers = new LodGpuBuffers();
    private final LodSectionGrid grid = new LodSectionGrid();
    private final List<Layer> previousLayers = new ArrayList<>(MAX_LAYERS);
    private final Matrix4f previousRotation = new Matrix4f();
    private Vec3 previousEye = Vec3.ZERO;
    private double previousScale;
    private int frame;
    private boolean stationary;
    private @Nullable Object modelSet;
    private final GpuBuffer view =
            RenderSystem.getDevice()
                    .createBuffer(
                            () -> "LOD ray parameters",
                            GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST,
                            VIEW_BYTES);
    private @Nullable GpuSampler anisotropic;
    private GpuTexture depth;
    private GpuTextureView depthView;

    boolean full(long largest) {
        return buffers.full(largest);
    }

    double pressure(List<LodBrickMap> maps) {
        return buffers.pressure(maps);
    }

    long budgetBytes() {
        return buffers.getBudget();
    }

    boolean overBudget() {
        return buffers.overBudget();
    }

    long storageBytes() {
        return buffers.bytes();
    }

    @Nullable Feedback visibility() {
        return grid.poll();
    }

    void invalidate() {
        grid.invalidate();
        previousLayers.clear();
        frame = 0;
        stationary = false;
    }

    void render(
            List<LodBrickMap> maps,
            List<Layer> layers,
            Matrix4fc rotation,
            Vec3 camera,
            LodView cameraView) {
        var target = Minecraft.getInstance().getMainRenderTarget();
        var source = target.getDepthTexture();
        if (source == null
                || target.getColorTextureView() == null
                || target.getDepthTextureView() == null
                || target.width == 0
                || target.height == 0) {
            invalidate();
            return;
        }
        var models = Minecraft.getInstance().getModelManager().getBlockStateModelSet();
        if (modelSet != models) {
            modelSet = models;
            grid.close();
            invalidate();
        }
        var device = RenderSystem.getDevice();
        if (depth == null
                || depth.getWidth(0) != target.width
                || depth.getHeight(0) != target.height
                || depth.getFormat() != source.getFormat()) {
            invalidate();
            closeDepth();
            depth =
                    device.createTexture(
                            () -> "LOD opaque depth",
                            GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING,
                            source.getFormat(),
                            target.width,
                            target.height,
                            1,
                            1);
            depthView = device.createTextureView(depth);
        }
        buffers.draw(
                maps,
                layers.size(),
                target.width,
                target.height,
                () -> {
                    writeView(
                            layers,
                            rotation,
                            camera,
                            cameraView.pixelScale(),
                            target.width,
                            target.height);
                    var encoder = device.createCommandEncoder();
                    encoder.copyTextureToTexture(
                            source, depth, 0, 0, 0, 0, 0, target.width, target.height);
                    draw(target, layers);
                    grid.sample(cameraView, target.width, target.height, device.isZZeroToOne());
                });
    }

    private void writeView(
            List<Layer> layers,
            Matrix4fc rotation,
            Vec3 camera,
            double scale,
            int width,
            int height) {
        // Local coordinates keep 1-block steps precise even near the world border.
        int x = (int) Math.floor(camera.x / 2048) * 128,
                z = (int) Math.floor(camera.z / 2048) * 128;
        var device = RenderSystem.getDevice();
        try (var stack = MemoryStack.stackPush()) {
            var bytes = stack.calloc(VIEW_BYTES);
            var writer =
                    Std140Builder.intoBuffer(bytes)
                            .putMat4f(rotation)
                            .putIVec4(x, z, LodBrickMap.SIDE, layers.size())
                            .putVec4(
                                    (float) LodView.TARGET_CELL_PIXELS,
                                    device.isZZeroToOne() ? 1 : 0,
                                    Minecraft.getInstance().options.ambientOcclusion().get()
                                            ? 1
                                            : 0,
                                    Minecraft.getInstance().options.biomeBlendRadius().get());
            for (var layer : layers) {
                var map = layer.map;
                writer.putVec4(
                                localCoordinate(camera.x - x * 16),
                                localCoordinate(camera.y - layer.minY),
                                localCoordinate(camera.z - z * 16),
                                layer.radius)
                        .putIVec4(
                                layer.height,
                                map.masks.base / 2,
                                map.tints.base,
                                LodClipmap.levels(layer.radius, layer.discovery))
                        .putIVec4(
                                map.directory.base / 4,
                                map.stacks.base,
                                map.mixed.base,
                                map.materials.base / 8);
            }
            bytes.position(FRAME_OFFSET);
            writeFrame(writer, layers, rotation, camera, scale, width, height);
            device.createCommandEncoder()
                    .writeToBuffer(view.slice(), bytes.position(VIEW_BYTES).flip());
        }
    }

    private void writeFrame(
            Std140Builder writer,
            List<Layer> layers,
            Matrix4fc rotation,
            Vec3 eye,
            double scale,
            int width,
            int height) {
        boolean sameSources = previousLayers.equals(layers);
        boolean rebuild =
                !sameSources
                        || buffers.isChanged()
                        || section(eye.x) != section(previousEye.x)
                        || section(eye.z) != section(previousEye.z);
        for (var layer : layers) {
            rebuild |= section(eye.y - layer.minY) != section(previousEye.y - layer.minY);
        }
        if (rebuild) grid.rebuild(layers, eye);

        var delta = eye.subtract(previousEye);
        double turn = 0;
        for (int i = 0; i < 3; i++) {
            for (int j = 0; j < 3; j++) {
                double d = rotation.get(i, j) - previousRotation.get(i, j);
                turn += d * d;
            }
        }
        turn = Math.sqrt(turn * .5);
        double zoom = Math.abs(scale - previousScale);
        if (!sameSources || delta.lengthSqr() > 16 || turn > .23 || zoom > scale * .2) frame = 0;
        float motion = (float) Math.max(zoom, scale * Math.max(delta.length() / 256, turn));
        boolean still = motion < .008f;
        // Uploads only invalidate changed hits. They must not stop jitter on the rest of the
        // screen.
        int history = frame == 0 ? 0 : rebuild ? 1 : still && stationary ? 3 : 2;
        float jitter = frame == 0 || (still && !stationary) ? 0 : Math.max(0, 1 - 9 * motion);
        int sample = ((frame & 15) >> 1) + 8 * (frame & 1) + 1;
        writer.putIVec4(width, height, frame & 1, history)
                .putVec4(halton(sample, 2) * jitter, halton(sample, 3) * jitter, motion, 0)
                .putVec4((float) delta.x, (float) delta.y, (float) delta.z, 0);

        if (!sameSources) {
            previousLayers.clear();
            previousLayers.addAll(layers);
        }
        previousRotation.set(rotation);
        previousEye = eye;
        previousScale = scale;
        stationary = still;
        frame++;
    }

    private static int section(double coordinate) {
        return (int) Math.floor(coordinate) >> 4;
    }

    // Rounding up across an integer boundary would put the shader's camera in
    // a different voxel or even a different section from the CPU-built grid.
    private static float localCoordinate(double coordinate) {
        float value = (float) coordinate;
        return Math.floor(value) > Math.floor(coordinate) ? Math.nextDown(value) : value;
    }

    private static float halton(int index, int base) {
        float value = -.5f;
        float weight = 1;
        while (index > 0) {
            weight /= base;
            value += weight * (index % base);
            index /= base;
        }
        return value;
    }

    // The default atlas sampler clamps MAX_LOD to zero, even for explicit mip requests.
    private GpuSampler terrainSampler() {
        var options = Minecraft.getInstance().options;
        int taps =
                options.textureFiltering().get() == TextureFilteringMethod.ANISOTROPIC
                        ? options.maxAnisotropyValue()
                        : 1;
        if (taps <= 1)
            return RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR, true);
        if (anisotropic == null || anisotropic.getMaxAnisotropy() != taps) {
            if (anisotropic != null) anisotropic.close();
            anisotropic =
                    RenderSystem.getDevice()
                            .createSampler(
                                    AddressMode.CLAMP_TO_EDGE,
                                    AddressMode.CLAMP_TO_EDGE,
                                    FilterMode.LINEAR,
                                    FilterMode.LINEAR,
                                    taps,
                                    OptionalDouble.empty());
        }
        return anisotropic;
    }

    private void draw(RenderTarget target, List<Layer> layers) {
        var color = target.getColorTextureView();
        var depthAttachment = target.getDepthTextureView();
        if (color == null || depthAttachment == null) return;
        var atlas = Minecraft.getInstance().getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS);
        var sampler = terrainSampler();
        try (var pass =
                RenderSystem.getDevice()
                        .createCommandEncoder()
                        .createRenderPass(
                                () -> "BrickMap HDDA",
                                color,
                                OptionalInt.empty(),
                                depthAttachment,
                                OptionalDouble.empty())) {
            RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform("LodView", view);
            pass.bindTexture("Sampler0", atlas.getTextureView(), sampler);
            var linear = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
            pass.bindTexture("Light0", layers.getFirst().lightmap, linear);
            pass.bindTexture("Light1", layers.get(layers.size() > 1 ? 1 : 0).lightmap, linear);
            pass.bindTexture("Light2", layers.getLast().lightmap, linear);
            pass.bindTexture(
                    "SceneDepth",
                    depthView,
                    RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
            pass.enableScissor(0, 0, Math.ceilDiv(target.width, 2), target.height);
            for (var pipeline : TRACE) {
                pass.setPipeline(pipeline);
                pass.draw(0, 3);
                glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
            }
            pass.disableScissor();
            buffers.bindHistory();
            pass.setPipeline(RESOLVE);
            pass.draw(0, 3);
        }
    }

    private void closeDepth() {
        if (depthView != null) depthView.close();
        if (depth != null) depth.close();
        depthView = null;
        depth = null;
    }

    @Override
    public void close() {
        closeDepth();
        if (anisotropic != null) anisotropic.close();
        view.close();
        grid.close();
        buffers.close();
    }
}
