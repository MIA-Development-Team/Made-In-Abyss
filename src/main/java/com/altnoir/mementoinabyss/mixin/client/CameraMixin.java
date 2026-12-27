package com.altnoir.mementoinabyss.mixin.client;

import com.altnoir.mementoinabyss.compat.iris.IrisRenderCompat;
import com.altnoir.mementoinabyss.impl.lod.client.LodRenderer;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.client.Camera;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(Camera.class)
abstract class CameraMixin {
    // A fixed one-section margin rounds to the sky depth at extreme distances.
    // Increase the margin quadratically to compensate for perspective depth precision.
    @ModifyExpressionValue(
            method = "update",
            at = @At(value = "INVOKE", target = "Ljava/lang/Math;max(FF)F"))
    private float mia$includeLodInFarPlane(float vanilla) {
        // Iris gets a separate projection and two depth textures for distant geometry.
        if (!LodRenderer.isActive() || IrisRenderCompat.shaders()) return vanilla;
        int radius = LodRenderer.requestedRadius();
        return Math.max(vanilla, radius + Math.max(16, radius * radius / 196608));
    }
}
