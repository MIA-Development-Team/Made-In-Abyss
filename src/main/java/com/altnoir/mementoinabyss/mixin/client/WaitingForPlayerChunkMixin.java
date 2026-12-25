package com.altnoir.mementoinabyss.mixin.client;

import com.altnoir.mementoinabyss.impl.lod.client.LodRenderer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.Util;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// This state is entered only after the server has started sending the destination chunks.
@Mixin(targets = "net.minecraft.client.multiplayer.LevelLoadTracker$WaitingForPlayerChunk")
abstract class WaitingForPlayerChunkMixin {
    @Shadow @Final private LocalPlayer player;
    @Shadow @Final private long timeoutAfter;

    @Inject(method = "isReady", at = @At("HEAD"), cancellable = true)
    private void mia$resumeOnRealCollision(CallbackInfoReturnable<Boolean> cir) {
        if (LodRenderer.isCrossing(player) && Util.getMillis() <= timeoutAfter)
            cir.setReturnValue(LodRenderer.collisionReady(player));
    }
}
