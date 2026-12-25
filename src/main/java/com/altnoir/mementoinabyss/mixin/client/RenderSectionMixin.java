package com.altnoir.mementoinabyss.mixin.client;

import com.altnoir.mementoinabyss.impl.lod.client.LodRenderer;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(SectionRenderDispatcher.RenderSection.class)
abstract class RenderSectionMixin {
    // As soon as the real section takes over, its LOD is no longer drawn behind it.
    @ModifyReturnValue(method = "getVisibility(J)F", at = @At("RETURN"))
    private float mia$skipFadeWithLod(float visibility) {
        return visibility < 1.0F && LodRenderer.isActive() ? 1.0F : visibility;
    }
}
