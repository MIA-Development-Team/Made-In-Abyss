package com.altnoir.mementoinabyss.mixin.worldgen;

import com.altnoir.mementoinabyss.infrastructure.worldgen.OverworldAbyssAquiferRouter;
import com.altnoir.mementoinabyss.infrastructure.worldgen.density.AbyssAquifer;
import com.altnoir.mementoinabyss.infrastructure.worldgen.density.AbyssOriginalSurface;
import com.altnoir.mementoinabyss.infrastructure.worldgen.density.AbyssSeamDensity;
import com.altnoir.mementoinabyss.infrastructure.worldgen.density.OverworldAbyssHole;
import com.altnoir.mementoinabyss.infrastructure.worldgen.density.OverworldAbyssInterpolated;
import com.altnoir.mementoinabyss.infrastructure.worldgen.density.OverworldAbyssSurface;
import com.altnoir.mementoinabyss.infrastructure.worldgen.layer2.Layer2Runtime;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(NoiseChunk.class)
public abstract class NoiseChunkMixin implements AbyssOriginalSurface {
    @Shadow @Final @Mutable private Aquifer aquifer;

    @Shadow @Final private DensityFunction preliminarySurfaceLevel;

    @Inject(method = "wrapNew", at = @At("HEAD"), cancellable = true)
    private void mia$bindSurfaceBlender(
            DensityFunction function, CallbackInfoReturnable<DensityFunction> ci) {
        if (function instanceof OverworldAbyssInterpolated interpolated)
            ci.setReturnValue(interpolated.withBlender(((NoiseChunk) (Object) this).getBlender()));
    }

    // The router has already bound finalDensity to this NoiseChunk. Vanilla then walks
    // the whole graph again to attach two new nodes: the beardifier and the cell cache.
    @WrapOperation(
            method = "<init>",
            at =
                    @At(
                            value = "INVOKE",
                            target =
                                    "Lnet/minecraft/world/level/levelgen/DensityFunction;mapAll(Lnet/minecraft/world/level/levelgen/DensityFunction$Visitor;)Lnet/minecraft/world/level/levelgen/DensityFunction;"),
            require = 0)
    private DensityFunction mia$reuseTerrain(
            DensityFunction function,
            DensityFunction.Visitor visitor,
            Operation<DensityFunction> original) {
        if (function instanceof DensityFunctions.MarkerOrMarked marker
                && marker.wrapped() instanceof DensityPairAccessor pair
                && pair.mia$second() instanceof DensityFunctions.BeardifierOrMarker
                && (pair.mia$first() instanceof OverworldAbyssHole
                        || pair.mia$first() instanceof AbyssSeamDensity)) {
            DensityFunction terrain =
                    DensityFunctions.add(pair.mia$first(), visitor.apply(pair.mia$second()));
            return visitor.apply(DensityFunctions.cacheAllInCell(terrain));
        }
        return original.call(function, visitor);
    }

    @Unique private @Nullable OverworldAbyssHole mia$boundHole() {
        return preliminarySurfaceLevel instanceof OverworldAbyssSurface surface
                        && surface.input() instanceof OverworldAbyssHole hole
                ? hole
                : null;
    }

    @ModifyArg(
            method = "<init>",
            at =
                    @At(
                            value = "INVOKE",
                            target =
                                    "Lnet/minecraft/world/level/levelgen/Aquifer;create(Lnet/minecraft/world/level/levelgen/NoiseChunk;Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/world/level/levelgen/NoiseRouter;Lnet/minecraft/world/level/levelgen/PositionalRandomFactory;IILnet/minecraft/world/level/levelgen/Aquifer$FluidPicker;)Lnet/minecraft/world/level/levelgen/Aquifer;"),
            index = 2)
    private NoiseRouter mia$useOriginalClimateForAquifer(
            NoiseRouter router, @Local(argsOnly = true) RandomState state) {
        router = OverworldAbyssAquiferRouter.forAquifer(router);
        var layer2 = Layer2Runtime.state(state);
        return layer2 == null ? router : layer2.aquiferRouter(router);
    }

    @ModifyArg(
            method = "<init>",
            at =
                    @At(
                            value = "INVOKE",
                            target =
                                    "Lnet/minecraft/world/level/levelgen/Aquifer;create(Lnet/minecraft/world/level/levelgen/NoiseChunk;Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/world/level/levelgen/NoiseRouter;Lnet/minecraft/world/level/levelgen/PositionalRandomFactory;IILnet/minecraft/world/level/levelgen/Aquifer$FluidPicker;)Lnet/minecraft/world/level/levelgen/Aquifer;"),
            index = 6)
    private Aquifer.FluidPicker mia$layer2Water(
            Aquifer.FluidPicker original, @Local(argsOnly = true) RandomState state) {
        var layer2 = Layer2Runtime.state(state);
        return layer2 == null ? original : layer2.picker(original);
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void mia$keepOpeningDry(
            int cellCountXZ,
            RandomState randomState,
            int minX,
            int minZ,
            NoiseSettings noiseSettings,
            DensityFunctions.BeardifierOrMarker beardifier,
            NoiseGeneratorSettings settings,
            Aquifer.FluidPicker fluidPicker,
            Blender blender,
            CallbackInfo ci) {
        var seam =
                com.altnoir.mementoinabyss.infrastructure.worldgen.AbyssSeamRuntime.seamOf(
                        randomState);
        if (seam != null)
            aquifer =
                    new com.altnoir.mementoinabyss.infrastructure.worldgen.density.AbyssSeamAquifer(
                            aquifer, seam, Layer2Runtime.state(randomState));
        OverworldAbyssHole hole = mia$boundHole();
        if (hole != null) {
            int span = cellCountXZ * noiseSettings.getCellWidth();
            int closestX = Math.clamp(0, minX, minX + span);
            int closestZ = Math.clamp(0, minZ, minZ + span);
            if (hole.shape().distance(closestX, closestZ) < 2.0 * hole.shape().radius()) {
                aquifer = new AbyssAquifer(aquifer, hole);
            }
        }
    }

    @Override
    public @Nullable DensityFunction mia$originalPreliminarySurface() {
        var hole = mia$boundHole();
        return hole == null ? null : hole.originalSurface();
    }
}
