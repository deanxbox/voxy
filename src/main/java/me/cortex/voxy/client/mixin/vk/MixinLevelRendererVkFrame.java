package me.cortex.voxy.client.mixin.vk;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.FilterMode;
import me.cortex.voxy.client.core.IVoxyRenderSystemHolder;
import me.cortex.voxy.client.core.vk.MinecraftVkHost;
import me.cortex.voxy.client.core.vk.MinecraftVkHostAdapter;
import me.cortex.voxy.client.core.vk.VkFrameCapture;
import me.cortex.voxy.common.Logger;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LevelTargetBundle;
import net.minecraft.client.renderer.RenderPassLayouts;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Optional;
import java.util.OptionalDouble;

//Pure-Vulkan frame entry point for 26.4. MC draws sky, solid and classic translucency in
// ONE render pass; Voxy needs compute + its own passes, so with classic translucency we
// split that pass: close it after solid, draw Voxy, reopen (load, no clear) for water so
// vanilla translucents blend over LODs like on GL. With OIT, draw after the pass closes.
//priority > Iris (1000): our executeClassicTransparency wrap must be OUTER so LODs reach the pack's gbuffers before Iris's wrap runs the deferred passes
@Mixin(value = LevelRenderer.class, priority = 1100)
public class MixinLevelRendererVkFrame {
    @Shadow @Final private LevelTargetBundle targets;
    @Unique private @Nullable RenderPass voxy$splitPass;

    @Unique
    private void voxy$renderVk() {
        var matrices = VkFrameCapture.matrices;
        VkFrameCapture.matrices = null;
        if (matrices == null) return;
        if (!(MinecraftVkHost.get() instanceof MinecraftVkHostAdapter adapter)) return;
        var renderer = IVoxyRenderSystemHolder.getNullable();
        if (renderer == null || renderer.vkCore == null) return;
        try {
            renderer.vkCore.renderFrame(this.targets.main.get(), adapter, matrices,
                    VkFrameCapture.x, VkFrameCapture.y, VkFrameCapture.z);
        } catch (Throwable t) {
            //Never take down MC's frame; log loudly instead
            Logger.error("Voxy VK frame failed", t);
        }
    }

    @WrapOperation(method = "lambda$addMainPass$0", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/LevelRenderer;executeClassicTransparency(Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender$ImprovedFogTextures;Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;Lcom/mojang/renderpearl/api/commands/RenderPass;Z)V"))
    private void voxy$splitBeforeTranslucency(LevelRenderer instance, ChunkSectionsToRender chunks, ChunkSectionsToRender.ImprovedFogTextures fog,
                                              FeatureRenderDispatcher.PreparedFrame frame, RenderPass pass, boolean waterMask, Operation<Void> original) {
        var renderer = IVoxyRenderSystemHolder.getNullable();
        if (VkFrameCapture.matrices == null || renderer == null || renderer.vkCore == null) {
            original.call(instance, chunks, fog, frame, pass, waterMask);
            return;
        }
        pass.close();
        boolean iris = me.cortex.voxy.client.core.util.IrisUtil.irisShaderpackActiveSafe();
        this.voxy$renderVk();
        RenderTarget main = this.targets.main.get();
        var resumed = RenderSystem.getDevice().createCommandEncoder().createRenderPass(() -> "Main (after Voxy)", RenderPassLayouts.COLOR_DEPTH,
                main.getColorTextureView(), Optional.empty(), main.getDepthTextureView(), OptionalDouble.empty());
        if (iris) {//Iris's inner wrap closes this pass, runs the deferred passes and opens its own
            original.call(instance, chunks, fog, frame, resumed, waterMask);
            return;
        }
        this.voxy$splitPass = resumed;
        RenderSystem.bindDefaultUniforms(resumed);
        resumed.setUniform("WaterMaskSampler", this.targets.waterMask.get().getColorTextureView(),
                RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
        original.call(instance, chunks, fog, frame, resumed, waterMask);
    }

    //MC closes its (already closed) original pass; close the resumed one instead
    @WrapOperation(method = "lambda$addMainPass$0", at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/commands/RenderPass;close()V"))
    private void voxy$closeSplitPass(RenderPass pass, Operation<Void> original) {
        var split = this.voxy$splitPass;
        if (split == null) { original.call(pass); return; }
        this.voxy$splitPass = null;
        original.call(split);
    }

    @Inject(method = "lambda$addMainPass$0", at = @At(value = "INVOKE",
            target = "Lcom/mojang/renderpearl/api/commands/RenderPass;close()V", ordinal = 0, shift = At.Shift.AFTER))
    private void voxy$renderVkFrame(CallbackInfo ci) {
        this.voxy$renderVk();//OIT path (classic path already consumed the capture)
    }
}
