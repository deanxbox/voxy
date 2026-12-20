package me.cortex.voxy.client.mixin.vk;

import com.mojang.renderpearl.api.commands.RenderPass;
import me.cortex.voxy.client.core.vk.VkFrameCapture;
import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup;
import net.minecraft.client.renderer.oit.OitStage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

//26.4: MC draws solid + translucent terrain inside ONE main render pass, so Voxy's
// VK frame (own compute + dynamic rendering) cannot run here. This only captures
// Sodium's exact per-frame matrices/camera; MixinLevelRendererVkFrame renders
// once that pass has been closed.
@Mixin(value = SodiumWorldRenderer.class, remap = false)
public class MixinSodiumOpaqueVkFrame {
    @Inject(method = "drawChunkLayer", at = @At("HEAD"), remap = false)
    private void voxy$captureFrame(RenderPass pass, ChunkSectionLayerGroup group, ChunkRenderMatrices matrices,
                                   double x, double y, double z, OitStage stage, boolean extra, CallbackInfo ci) {
        if (group != ChunkSectionLayerGroup.OPAQUE) return;
        VkFrameCapture.matrices = matrices;
        VkFrameCapture.x = x; VkFrameCapture.y = y; VkFrameCapture.z = z;
    }
}
