package com.altnoir.mementoinabyss.mixin.client;

import com.altnoir.mementoinabyss.impl.lod.client.LodRenderer;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientChunkCache.class)
abstract class ClientChunkCacheMixin {
    @Shadow @Final private ClientLevel level;

    @Inject(method = "onLightUpdate", at = @At("TAIL"))
    private void mia$light(LightLayer layer, SectionPos pos, CallbackInfo ci) {
        LodRenderer.changed(
                level,
                ChunkPos.pack(pos.x(), pos.z()),
                Math.clamp(pos.y() - level.getMinSectionY(), 0, level.getSectionsCount() - 1),
                layer);
    }
}
