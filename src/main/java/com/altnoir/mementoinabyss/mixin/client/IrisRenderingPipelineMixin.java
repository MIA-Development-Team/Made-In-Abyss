package com.altnoir.mementoinabyss.mixin.client;

import com.altnoir.mementoinabyss.compat.iris.IrisLodPipeline;
import com.llamalad7.mixinextras.sugar.Local;
import java.util.function.Consumer;
import net.irisshaders.iris.gl.buffer.ShaderStorageBufferHolder;
import net.irisshaders.iris.gl.uniform.UniformHolder;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.shaderpack.programs.ProgramSet;
import net.irisshaders.iris.targets.RenderTargets;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "net.irisshaders.iris.pipeline.IrisRenderingPipeline", remap = false)
abstract class IrisRenderingPipelineMixin implements IrisLodPipeline.Provider {
    @Shadow @Final private RenderTargets renderTargets;
    @Shadow private @Nullable ShaderStorageBufferHolder shaderStorageBufferHolder;
    @Unique private @Nullable IrisLodPipeline mia$lod;

    @Override
    public @Nullable IrisLodPipeline mia$lodPipeline() {
        return mia$lod;
    }

    @ModifyArg(
            method = "<init>",
            at =
                    @At(
                            value = "INVOKE",
                            target =
                                    "Lnet/irisshaders/iris/uniforms/custom/CustomUniforms$Builder;build([Ljava/util/function/Consumer;)Lnet/irisshaders/iris/uniforms/custom/CustomUniforms;"))
    private Consumer<UniformHolder>[] mia$uniforms(
            Consumer<UniformHolder>[] uniforms, @Local(argsOnly = true) ProgramSet programs) {
        mia$lod = IrisLodPipeline.create(programs);
        if (mia$lod != null) uniforms[0] = uniforms[0].andThen(mia$lod::addUniforms);
        return uniforms;
    }

    // Assign the pack uniforms before Iris removes unused variables.
    @Inject(
            method = "<init>",
            at =
                    @At(
                            value = "INVOKE",
                            target =
                                    "Lnet/irisshaders/iris/uniforms/custom/CustomUniforms;optimise()V"))
    private void mia$compile(CallbackInfo ci) {
        if (mia$lod != null)
            mia$lod.compile(
                    (IrisRenderingPipeline) (Object) this,
                    renderTargets,
                    shaderStorageBufferHolder);
    }

    @Inject(method = "beginLevelRendering", at = @At("HEAD"))
    private void mia$begin(CallbackInfo ci) {
        if (mia$lod != null) mia$lod.beginFrame();
    }

    @Inject(method = "destroy", at = @At("HEAD"))
    private void mia$destroy(CallbackInfo ci) {
        if (mia$lod != null) mia$lod.close();
    }
}
