package com.altnoir.mementoinabyss.mixin.client;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.compat.iris.IrisLodShader;
import com.google.common.collect.ImmutableList;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import java.nio.file.Path;
import java.util.Map;
import net.irisshaders.iris.helpers.StringPair;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "net.irisshaders.iris.shaderpack.ShaderPack", remap = false)
abstract class IrisShaderPackMixin implements IrisLodShader.Pack {
    @Unique private boolean mia$supported;
    @Unique private boolean mia$lod;

    @Override
    public boolean mia$lodEnabled() {
        return mia$lod;
    }

    // Only a change to the compile-time macro needs a reload. Consume it once even if Iris fails.
    @Override
    public boolean mia$lodChanged() {
        boolean active =
                mia$supported
                        && MementoInAbyss.CONFIGS.graphsSection.crossDimensionLodEnabled.get();
        if (active == mia$lod) return false;
        mia$lod = active;
        return true;
    }

    // Both shaders.properties and the GLSL sources depend on this macro.
    @ModifyExpressionValue(
            method =
                    "<init>(Ljava/nio/file/Path;Ljava/util/Map;Lcom/google/common/collect/ImmutableList;Z)V",
            at =
                    @At(
                            value = "INVOKE",
                            target =
                                    "Lnet/irisshaders/iris/shaderpack/IrisDefines;createIrisReplacements()Lcom/google/common/collect/ImmutableList;"))
    private ImmutableList<StringPair> mia$defines(
            ImmutableList<StringPair> original,
            Path root,
            Map<String, String> options,
            ImmutableList<StringPair> environment,
            boolean zip) {
        mia$supported = IrisLodShader.supports(root);
        mia$lodChanged();
        if (!mia$lod) return original;
        // Voxy exposes macro value 2 for version 1 of the JSON interface on 26.1.
        return ImmutableList.<StringPair>builder()
                .addAll(original)
                .add(new StringPair("VOXY", "2"))
                .build();
    }

    @ModifyExpressionValue(
            method =
                    "<init>(Ljava/nio/file/Path;Ljava/util/Map;Lcom/google/common/collect/ImmutableList;Z)V",
            at =
                    @At(
                            value = "FIELD",
                            target =
                                    "Lnet/irisshaders/iris/shaderpack/include/ShaderPackSourceNames;POTENTIAL_STARTS:Lcom/google/common/collect/ImmutableList;"))
    private ImmutableList<String> mia$includes(ImmutableList<String> original) {
        if (!mia$lod) return original;
        return ImmutableList.<String>builder()
                .addAll(original)
                .add(
                        IrisLodShader.CONFIG,
                        IrisLodShader.OPAQUE,
                        IrisLodShader.WATER,
                        IrisLodShader.TAA)
                .build();
    }
}
