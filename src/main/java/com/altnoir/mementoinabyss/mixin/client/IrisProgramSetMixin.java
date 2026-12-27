package com.altnoir.mementoinabyss.mixin.client;

import com.altnoir.mementoinabyss.compat.iris.IrisLodShader;
import java.util.function.Function;
import net.irisshaders.iris.shaderpack.ShaderPack;
import net.irisshaders.iris.shaderpack.include.AbsolutePackPath;
import net.irisshaders.iris.shaderpack.properties.ShaderProperties;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "net.irisshaders.iris.shaderpack.programs.ProgramSet", remap = false)
abstract class IrisProgramSetMixin implements IrisLodShader.Source {
    @Unique private @Nullable IrisLodShader mia$shader;

    // Iris has already selected the directory (including the fallback for mod dimensions).
    @Inject(method = "<init>", at = @At("TAIL"))
    private void mia$load(
            AbsolutePackPath directory,
            Function<AbsolutePackPath, String> sources,
            ShaderProperties properties,
            ShaderPack pack,
            CallbackInfo ci) {
        if (pack instanceof IrisLodShader.Pack active && active.mia$lodEnabled())
            mia$shader = IrisLodShader.read(name -> sources.apply(directory.resolve(name)));
    }

    @Override
    public @Nullable IrisLodShader mia$lodShader() {
        return mia$shader;
    }
}
