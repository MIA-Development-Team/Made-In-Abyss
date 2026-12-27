package com.altnoir.mementoinabyss.mixin.client;

import com.altnoir.mementoinabyss.compat.iris.IrisRenderCompat;
import com.mojang.blaze3d.opengl.GlRenderPipeline;
import com.mojang.blaze3d.systems.RenderPassBackend;
import java.util.HashMap;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "com.mojang.blaze3d.opengl.GlRenderPass")
abstract class IrisOverlayMixin implements RenderPassBackend {
    @Shadow @Final public static boolean VALIDATION;
    @Shadow protected @Nullable GlRenderPipeline pipeline;
    @Shadow @Final protected HashMap<String, ?> samplers;

    // IrisShaders/Iris#3347. In dev, validate the same white overlay Iris would supply
    // after validation. Never fill in a binding required by the original pipeline.
    @Inject(method = "setPipeline", at = @At("RETURN"))
    private void mia$irisOverlay(CallbackInfo ci) {
        if (VALIDATION
                && pipeline != null
                && !samplers.containsKey("Sampler1")
                && pipeline.program().getUniform("Sampler1") != null
                && !pipeline.info().getSamplers().contains("Sampler1")) {
            var overlay = IrisRenderCompat.defaultOverlay(pipeline.program());
            if (overlay != null)
                bindTexture("Sampler1", overlay.getTextureView(), overlay.getSampler());
        }
    }
}
