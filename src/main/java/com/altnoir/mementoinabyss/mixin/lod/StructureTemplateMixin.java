package com.altnoir.mementoinabyss.mixin.lod;

import com.altnoir.mementoinabyss.impl.lod.server.LodServer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.ServerLevelAccessor;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(StructureTemplate.class)
abstract class StructureTemplateMixin {
    // Mob variants (e.g. village cats) can query the real StructureManager before addFreshEntity.
    @Inject(method = "addEntitiesToWorld", at = @At("HEAD"), cancellable = true)
    private void mia$skipLodEntities(
            ServerLevelAccessor level,
            BlockPos origin,
            StructurePlaceSettings settings,
            ProblemReporter reporter,
            CallbackInfo ci) {
        if (LodServer.isTemporary(level)) ci.cancel();
    }
}
