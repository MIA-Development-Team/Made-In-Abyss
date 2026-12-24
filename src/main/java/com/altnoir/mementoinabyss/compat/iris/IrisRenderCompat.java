package com.altnoir.mementoinabyss.compat.iris;

import com.altnoir.mementoinabyss.compat.MiaMods;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import net.irisshaders.iris.api.v0.IrisProgram;

public final class IrisRenderCompat {
    public static void assignSkyPipeline(RenderPipeline pipeline) {
        MiaMods.IRIS.executeIfInstalled(() -> () -> IrisApi.assignSkyPipeline(pipeline));
    }

    private static final class IrisApi {
        private static void assignSkyPipeline(RenderPipeline pipeline) {
            net.irisshaders.iris.api.v0.IrisApi.getInstance()
                    .assignPipeline(pipeline, IrisProgram.SKY_BASIC);
        }
    }

    private IrisRenderCompat() {}
}
