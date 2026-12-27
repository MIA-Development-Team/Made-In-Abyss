package com.altnoir.mementoinabyss.mixin.client;

import com.altnoir.mementoinabyss.compat.iris.IrisLodPipeline;
import com.google.common.collect.ImmutableSet;
import java.util.function.Supplier;
import net.irisshaders.iris.gl.sampler.SamplerHolder;
import net.irisshaders.iris.pipeline.WorldRenderingPipeline;
import net.irisshaders.iris.targets.RenderTargets;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "net.irisshaders.iris.samplers.IrisSamplers", remap = false)
abstract class IrisSamplersMixin {
    @Inject(method = "addRenderTargetSamplers", at = @At("TAIL"))
    private static void mia$depth(
            SamplerHolder samplers,
            Supplier<ImmutableSet<Integer>> flipped,
            RenderTargets targets,
            boolean fullscreen,
            WorldRenderingPipeline pipeline,
            CallbackInfo ci) {
        if (pipeline instanceof IrisLodPipeline.Provider provider) {
            var lod = provider.mia$lodPipeline();
            if (lod != null) lod.addSamplers(samplers);
        }
    }
}
