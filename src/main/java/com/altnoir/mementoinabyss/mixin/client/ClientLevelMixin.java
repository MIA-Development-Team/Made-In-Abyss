package com.altnoir.mementoinabyss.mixin.client;

import com.altnoir.mementoinabyss.impl.lod.client.LodRenderer;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientLevel.class)
abstract class ClientLevelMixin {
    @Inject(method = "setBlocksDirty", at = @At("TAIL"))
    private void mia$change(BlockPos pos, BlockState oldState, BlockState state, CallbackInfo ci) {
        var level = (ClientLevel) (Object) this;
        LodRenderer.changed(level, ChunkPos.pack(pos), level.getSectionIndex(pos.getY()), null);
    }

    @Inject(method = "onChunkLoaded", at = @At("TAIL"))
    private void mia$reload(ChunkPos pos, CallbackInfo ci) {
        LodRenderer.changed((ClientLevel) (Object) this, pos.pack(), -1, null);
    }
}
