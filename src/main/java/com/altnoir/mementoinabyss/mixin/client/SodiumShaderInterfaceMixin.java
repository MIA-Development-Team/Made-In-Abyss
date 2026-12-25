package com.altnoir.mementoinabyss.mixin.client;

import com.altnoir.mementoinabyss.impl.lod.client.LodRenderer;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(
        targets = "net.caffeinemc.mods.sodium.client.render.chunk.shader.DefaultShaderInterface",
        remap = false)
abstract class SodiumShaderInterfaceMixin {
    // Sodium 0.9 skips the timestamp write entirely when consumeFade() is false. Advance only
    // the fade clock at draw time, leaving room for the shader to subtract its -1 sentinel.
    @ModifyExpressionValue(
            method = "setRegionData",
            at = @At(value = "INVOKE", target = "Ljava/lang/Math;toIntExact(J)I"),
            require = 0)
    private int mia$skipRegionFadeWithLod(int regionTime) {
        return LodRenderer.isActive() ? Integer.MAX_VALUE - 1 : regionTime;
    }
}
