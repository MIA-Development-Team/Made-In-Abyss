package com.altnoir.mementoinabyss.mixin.client;

import com.altnoir.mementoinabyss.impl.lod.client.LodRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer", remap = false)
abstract class SodiumWorldRendererMixin {
    // Sodium 0.9 initializes the destination in setLevel. The nested allChanged would immediately
    // destroy it and join the brand-new build threads before rendering even one frame.
    @Inject(method = "reload()V", at = @At("HEAD"), cancellable = true, require = 0)
    private void mia$skipDuplicateReload(CallbackInfo ci) {
        if (LodRenderer.switchingSource()) ci.cancel();
    }
}
