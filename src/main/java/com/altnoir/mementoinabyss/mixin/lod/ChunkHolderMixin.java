package com.altnoir.mementoinabyss.mixin.lod;

import com.altnoir.mementoinabyss.impl.lod.server.LodServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ChunkHolder.class)
abstract class ChunkHolderMixin {
    @Inject(method = "sectionLightChanged", at = @At("HEAD"))
    private void mia$updateLodLight(
            LightLayer layer, int chunkY, CallbackInfoReturnable<Boolean> ci) {
        var chunk = ((ChunkHolder) (Object) this).getChunkIfPresent(ChunkStatus.FULL);
        if (chunk instanceof LevelChunk live && live.getLevel() instanceof ServerLevel level)
            LodServer.markLightDirty(level, live.getPos(), chunkY, layer);
    }
}
