package com.altnoir.mementoinabyss.compat.iris;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.compat.MiaMods;
import com.mojang.blaze3d.opengl.GlProgram;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import java.io.IOException;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.api.v0.IrisApi;
import net.irisshaders.iris.api.v0.IrisProgram;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.pipeline.programs.ExtendedShader;
import net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;

public final class IrisRenderCompat {
    public static void assignSkyPipeline(RenderPipeline pipeline) {
        MiaMods.IRIS.executeIfInstalled(() -> () -> Hooks.assignSkyPipeline(pipeline));
    }

    public static boolean shaders() {
        return MiaMods.IRIS.isLoaded() && Hooks.shaders();
    }

    public static boolean shadowPass() {
        return MiaMods.IRIS.isLoaded() && Hooks.shadowPass();
    }

    public static @Nullable IrisLodPipeline lod() {
        return MiaMods.IRIS.isLoaded() ? Hooks.pipeline() : null;
    }

    public static @Nullable Object2IntMap<BlockState> blockIds() {
        return lod() == null ? null : Hooks.ids();
    }

    public static @Nullable AbstractTexture defaultOverlay(GlProgram program) {
        return MiaMods.IRIS.isLoaded() ? Hooks.defaultOverlay(program) : null;
    }

    public static void syncLodConfig() {
        if (MiaMods.IRIS.isLoaded()) Hooks.syncLodConfig();
    }

    private static final class Hooks {
        static void syncLodConfig() {
            if (Iris.getCurrentPack().orElse(null) instanceof IrisLodShader.Pack pack
                    && pack.mia$lodChanged()) {
                try {
                    Iris.reload();
                } catch (IOException | RuntimeException failure) {
                    MementoInAbyss.LOGGER.warn("Cannot reload Iris after toggling LOD", failure);
                }
            }
        }

        static @Nullable AbstractTexture defaultOverlay(GlProgram program) {
            return program instanceof ExtendedShader
                            && Iris.getPipelineManager().getPipelineNullable()
                                    instanceof IrisRenderingPipeline pipeline
                    ? pipeline.getBiggerWhitePixel()
                    : null;
        }

        static boolean shaders() {
            return IrisApi.getInstance().isShaderPackInUse();
        }

        static boolean shadowPass() {
            return IrisApi.getInstance().isRenderingShadowPass();
        }

        static @Nullable IrisLodPipeline pipeline() {
            var pipeline = Iris.getPipelineManager().getPipelineNullable();
            if (!(pipeline instanceof IrisLodPipeline.Provider provider)) return null;
            var lod = provider.mia$lodPipeline();
            return lod != null && lod.isReady() ? lod : null;
        }

        static @Nullable Object2IntMap<BlockState> ids() {
            return WorldRenderingSettings.INSTANCE.getBlockStateIds();
        }

        private static void assignSkyPipeline(RenderPipeline pipeline) {
            IrisApi.getInstance().assignPipeline(pipeline, IrisProgram.SKY_BASIC);
        }
    }

    private IrisRenderCompat() {}
}
