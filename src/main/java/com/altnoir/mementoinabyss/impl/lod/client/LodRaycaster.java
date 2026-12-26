package com.altnoir.mementoinabyss.impl.lod.client;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import com.altnoir.mementoinabyss.impl.lod.LodView;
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
import java.util.List;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import net.minecraft.client.Minecraft;
import net.minecraft.client.TextureFilteringMethod;
import net.minecraft.data.AtlasIds;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RegisterRenderPipelinesEvent;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryStack;

/** A single full-screen pass. The vertex shader uses the live projection including view bobbing. */
public final class LodRaycaster implements AutoCloseable {
    // Local, below, above. See lod_view.glsl for the matching std140 layout.
    static final int MAX_LAYERS = 3;
    private static final int VIEW_BYTES = 96 + MAX_LAYERS * 48;

    record Layer(
            LodBrickMap map, int minY, int height, int radius, int base, GpuTextureView lightmap) {}

    private static final RenderPipeline PIPELINE =
            RenderPipeline.builder()
                    .withLocation(MementoInAbyss.asResource("pipeline/cross_dimension_lod"))
                    .withVertexShader(MementoInAbyss.asResource("core/cross_dimension_lod"))
                    .withFragmentShader(MementoInAbyss.asResource("core/cross_dimension_lod"))
                    .withSampler("Sampler0")
                    .withSampler("Light0")
                    .withSampler("Light1")
                    .withSampler("Light2")
                    .withSampler("SceneDepth")
                    .withUniform("Globals", UniformType.UNIFORM_BUFFER)
                    .withUniform("Projection", UniformType.UNIFORM_BUFFER)
                    .withUniform("Fog", UniformType.UNIFORM_BUFFER)
                    .withUniform("LodView", UniformType.UNIFORM_BUFFER)
                    .withVertexFormat(DefaultVertexFormat.EMPTY, VertexFormat.Mode.TRIANGLES)
                    .withCull(false)
                    .withColorTargetState(
                            new ColorTargetState(BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA))
                    .withDepthStencilState(DepthStencilState.DEFAULT)
                    .build();

    static @Nullable String unavailableReason = "pipeline not registered";

    public static void registerPipeline(RegisterRenderPipelinesEvent event) {
        try {
            unavailableReason = LodGpuBuffers.unsupportedReason();
        } catch (RuntimeException failure) {
            unavailableReason = "GPU capability check failed";
            MementoInAbyss.LOGGER.warn("LOD disabled: {}", unavailableReason, failure);
            return;
        }
        if (unavailableReason == null) event.registerPipeline(PIPELINE);
        else MementoInAbyss.LOGGER.warn("LOD disabled: {}", unavailableReason);
    }

    private final LodGpuBuffers buffers = new LodGpuBuffers();
    private final GpuBuffer view =
            RenderSystem.getDevice()
                    .createBuffer(
                            () -> "LOD ray parameters",
                            GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST,
                            VIEW_BYTES);
    private @Nullable GpuSampler anisotropic;
    private GpuTexture depth;
    private GpuTextureView depthView;

    boolean underPressure(List<LodBrickMap> maps) {
        return buffers.underPressure(maps);
    }

    long storageBytes() {
        return buffers.bytes();
    }

    void render(List<LodBrickMap> maps, List<Layer> layers, Matrix4fc rotation, Vec3 camera) {
        var target = Minecraft.getInstance().getMainRenderTarget();
        var source = target.getDepthTexture();
        if (source == null || target.width == 0 || target.height == 0) return;
        var device = RenderSystem.getDevice();
        if (depth == null
                || depth.getWidth(0) != target.width
                || depth.getHeight(0) != target.height
                || depth.getFormat() != source.getFormat()) {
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
                () -> {
                    writeView(layers, rotation, camera);
                    var encoder = device.createCommandEncoder();
                    encoder.copyTextureToTexture(
                            source, depth, 0, 0, 0, 0, 0, target.width, target.height);
                    draw(target, layers);
                });
    }

    private void writeView(List<Layer> layers, Matrix4fc rotation, Vec3 camera) {
        // Local coordinates keep 1-block steps precise even near the world border.
        int x = (int) Math.floor(camera.x / 2048) * 128,
                z = (int) Math.floor(camera.z / 2048) * 128;
        var device = RenderSystem.getDevice();
        try (var stack = MemoryStack.stackPush()) {
            var bytes = stack.calloc(VIEW_BYTES);
            var writer =
                    Std140Builder.intoBuffer(bytes)
                            .putMat4f(rotation)
                            .putIVec4(x, z, LodClipmap.SIDE, layers.size())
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
                                (float) (camera.x - x * 16),
                                (float) (camera.y - layer.minY),
                                (float) (camera.z - z * 16),
                                layer.radius)
                        .putIVec4(
                                layer.height,
                                map.masks.base / 2,
                                map.tints.base,
                                LodClipmap.levels(layer.radius, layer.base))
                        .putIVec4(
                                map.directory.base / 4,
                                map.stacks.base,
                                map.mixed.base,
                                map.materials.base / 8);
            }
            device.createCommandEncoder()
                    .writeToBuffer(view.slice(), bytes.position(VIEW_BYTES).flip());
        }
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
                                () -> "Cross-dimension BrickMap HDDA",
                                color,
                                OptionalInt.empty(),
                                depthAttachment,
                                OptionalDouble.empty())) {
            pass.setPipeline(PIPELINE);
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
        buffers.close();
    }
}
