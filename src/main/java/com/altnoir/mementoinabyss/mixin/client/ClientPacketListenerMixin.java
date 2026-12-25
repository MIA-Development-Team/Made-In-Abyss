package com.altnoir.mementoinabyss.mixin.client;

import com.altnoir.mementoinabyss.impl.lod.client.LodRenderer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
abstract class ClientPacketListenerMixin {
    // setScreenAndShow forces a frame with world rendering disabled, even for a transparent screen.
    @Inject(
            method =
                    "startWaitingForNewLevel(Lnet/minecraft/client/player/LocalPlayer;Lnet/minecraft/client/multiplayer/ClientLevel;Lnet/minecraft/client/gui/screens/LevelLoadingScreen$Reason;Lnet/minecraft/resources/ResourceKey;Lnet/minecraft/resources/ResourceKey;)V",
            at =
                    @At(
                            value = "INVOKE",
                            target =
                                    "Lnet/minecraft/client/Minecraft;setScreenAndShow(Lnet/minecraft/client/gui/screens/Screen;)V"),
            cancellable = true)
    private void mia$keepWorldVisible(
            LocalPlayer player,
            ClientLevel level,
            LevelLoadingScreen.Reason reason,
            @Nullable ResourceKey<Level> to,
            @Nullable ResourceKey<Level> from,
            CallbackInfo ci) {
        if (LodRenderer.beginCrossing(player, from, to)) ci.cancel();
    }

    @Inject(method = "handleMovePlayer", at = @At("RETURN"))
    private void mia$positioned(CallbackInfo ci) {
        LodRenderer.positioned(Minecraft.getInstance().player);
    }
}
