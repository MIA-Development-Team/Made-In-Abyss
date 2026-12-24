package com.altnoir.mementoinabyss.mixin.lod;

import com.altnoir.mementoinabyss.impl.lod.server.LodServer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LevelChunk.class)
abstract class LevelChunkMixin {
    @Shadow
    public abstract Level getLevel();

    @Inject(method = "setBlockState", at = @At("RETURN"))
    private void mia$invalidateLod(
            BlockPos pos, BlockState state, int flags, CallbackInfoReturnable<BlockState> ci) {
        if (ci.getReturnValue() != null && getLevel() instanceof ServerLevel level)
            LodServer.markBlockDirty(level, pos);
    }
}
