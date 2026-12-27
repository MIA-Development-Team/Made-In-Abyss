package com.altnoir.mementoinabyss.mixin.client;

import static org.lwjgl.opengl.GL11C.GL_TEXTURE_2D;

import com.altnoir.mementoinabyss.compat.iris.IrisRenderCompat;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "net.irisshaders.iris.pipeline.FinalPassRenderer", remap = false)
abstract class IrisFinalPassMixin {
    // Iris swaps the alternate texture into the main texture for persistent color targets.
    @WrapWithCondition(
            method = "renderFinalPass",
            at =
                    @At(
                            value = "INVOKE",
                            target = "Lorg/lwjgl/opengl/GL46C;glCopyTexSubImage2D(IIIIIIII)V"),
            require = 0)
    private boolean mia$copyHistory(
            int target, int level, int destX, int destY, int x, int y, int width, int height) {
        if (target != GL_TEXTURE_2D || level != 0 || destX != 0 || destY != 0 || x != 0 || y != 0)
            return true;
        var lod = IrisRenderCompat.lod();
        return lod == null || !lod.copyHistory(width, height);
    }
}
