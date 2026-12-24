package com.altnoir.mementoinabyss.impl.lod.client;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.impl.lod.LodLink;
import com.altnoir.mementoinabyss.impl.lod.LodView;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.blaze3d.pipeline.DepthStencilState;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.shaders.UniformType;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.Lightmap;
import net.minecraft.client.renderer.state.LightmapRenderState;
import net.minecraft.data.AtlasIds;
import net.minecraft.util.ARGB;
import net.minecraft.world.attribute.EnvironmentAttributeSystem;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RegisterRenderPipelinesEvent;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryStack;

/** A single full-screen pass. The vertex shader uses the live projection including view bobbing. */
public final class LodRaycaster implements AutoCloseable {
    private static final RenderPipeline PIPELINE =
            RenderPipeline.builder()
                    .withLocation(MementoInAbyss.asResource("pipeline/cross_dimension_lod"))
                    .withVertexShader(MementoInAbyss.asResource("core/cross_dimension_lod"))
                    .withFragmentShader(MementoInAbyss.asResource("core/cross_dimension_lod"))
                    .withSampler("Sampler0")
                    .withSampler("Sampler2")
                    .withSampler("SceneDepth")
                    .withUniform("Projection", UniformType.UNIFORM_BUFFER)
                    .withUniform("Fog", UniformType.UNIFORM_BUFFER)
                    .withUniform("LodView", UniformType.UNIFORM_BUFFER)
                    .withVertexFormat(DefaultVertexFormat.EMPTY, VertexFormat.Mode.TRIANGLES)
                    .withCull(false)
                    .withDepthStencilState(DepthStencilState.DEFAULT)
                    .build();

    static @Nullable String unavailableReason = "pipeline not registered";

    public static void registerPipeline(RegisterRenderPipelinesEvent event) {
        try {
            unavailableReason = LodGpuBuffers.unsupportedReason();
        } catch (RuntimeException failure) {
            unavailableReason = "GPU capability check failed";
            MementoInAbyss.LOGGER.warn(
                    "Cross-dimension LOD disabled: {}", unavailableReason, failure);
            return;
        }
        if (unavailableReason == null) event.registerPipeline(PIPELINE);
        else MementoInAbyss.LOGGER.warn("Cross-dimension LOD disabled: {}", unavailableReason);
    }

    private final LodGpuBuffers buffers;
    private final GpuBuffer view =
            RenderSystem.getDevice()
                    .createBuffer(
                            () -> "LOD ray parameters",
                            GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST,
                            112);
    private GpuTexture depth;
    private GpuTextureView depthView;
    private Lightmap sourceLightmap;
    private EnvironmentAttributeSystem environment;
    private final LightmapRenderState lighting = new LightmapRenderState();

    LodRaycaster(LodBrickMap map, LodMaterials materials) {
        buffers = new LodGpuBuffers(map, materials.table);
    }

    long storageBytes() {
        return buffers.bytes();
    }

    void render(ClientLevel level, LodLink link, Matrix4fc rotation, Vec3 camera, int radius) {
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
        var encoder = device.createCommandEncoder();
        encoder.copyTextureToTexture(source, depth, 0, 0, 0, 0, 0, target.width, target.height);

        // Local coordinates keep 1-block steps precise even near the world border.
        int x = (int) Math.floor(camera.x / 16), z = (int) Math.floor(camera.z / 16);
        int y = link.sourceHeight().minY() + link.displayYOffset();
        try (var stack = MemoryStack.stackPush()) {
            var bytes = stack.malloc(112);
            var writer =
                    Std140Builder.intoBuffer(bytes)
                            .putMat4f(rotation)
                            .putVec4(
                                    (float) (camera.x - x * 16),
                                    (float) (camera.y - y),
                                    (float) (camera.z - z * 16),
                                    radius)
                            .putIVec4(
                                    x, z, link.sourceHeight().height(), LodBrickMap.DIRECTORY_SIDE);
            writer.putVec4(
                    (float) LodView.TARGET_CELL_PIXELS,
                    device.isZZeroToOne() ? 1 : 0,
                    Minecraft.getInstance().options.ambientOcclusion().get() ? 1 : 0,
                    0);
            encoder.writeToBuffer(view.slice(), bytes.flip());
        }
        var lightmap = lightmap(level, link.sourceType(), camera.add(0, -link.displayYOffset(), 0));
        buffers.draw(() -> draw(target, lightmap));
    }

    // Use the source dimension's own clock tracks and lighting attributes, including when
    // looking back up at the overworld from a fixed-time dimension.
    private GpuTextureView lightmap(ClientLevel level, DimensionType source, Vec3 pos) {
        var mc = Minecraft.getInstance();
        var current = mc.gameRenderer.getGameRenderState().lightmapRenderState;
        if (sourceLightmap == null) {
            var builder =
                    EnvironmentAttributeSystem.builder().addConstantLayer(source.attributes());
            var clocks = level.clockManager();
            source.timelines().forEach(timeline -> builder.addTimelineLayer(timeline, clocks));
            environment = builder.build();
            sourceLightmap = new Lightmap();
        } else if (!current.needsUpdate) return sourceLightmap.getTextureView();
        environment.invalidateTickCache();
        lighting.skyLightColor =
                ARGB.vector3fFromRGB24(
                        environment.getValue(EnvironmentAttributes.SKY_LIGHT_COLOR, pos));
        lighting.skyFactor = environment.getValue(EnvironmentAttributes.SKY_LIGHT_FACTOR, pos);
        lighting.blockLightTint =
                ARGB.vector3fFromRGB24(
                        environment.getValue(EnvironmentAttributes.BLOCK_LIGHT_TINT, pos));
        lighting.ambientColor =
                ARGB.vector3fFromRGB24(
                        environment.getValue(EnvironmentAttributes.AMBIENT_LIGHT_COLOR, pos));
        lighting.needsUpdate = true;
        lighting.blockFactor = current.blockFactor;
        lighting.brightness = current.brightness;
        lighting.darknessEffectScale = current.darknessEffectScale;
        lighting.nightVisionEffectIntensity = current.nightVisionEffectIntensity;
        lighting.nightVisionColor =
                ARGB.vector3fFromRGB24(
                        environment.getValue(EnvironmentAttributes.NIGHT_VISION_COLOR, pos));
        lighting.bossOverlayWorldDarkening = current.bossOverlayWorldDarkening;
        sourceLightmap.render(lighting);
        return sourceLightmap.getTextureView();
    }

    private void draw(RenderTarget target, GpuTextureView lightmap) {
        var color = target.getColorTextureView();
        var depthAttachment = target.getDepthTextureView();
        if (color == null || depthAttachment == null) return;
        var atlas = Minecraft.getInstance().getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS);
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
            pass.bindTexture("Sampler0", atlas.getTextureView(), atlas.getSampler());
            pass.bindTexture(
                    "Sampler2",
                    lightmap,
                    RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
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
        if (sourceLightmap != null) sourceLightmap.close();
        view.close();
        buffers.close();
    }
}
