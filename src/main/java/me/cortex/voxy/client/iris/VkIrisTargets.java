package me.cortex.voxy.client.iris;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import me.cortex.voxy.client.mixin.iris.IrisRenderingPipelineAccessor;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.vulkan.VulkanRenderBackend;
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkImageMemoryBarrier;

import static org.lwjgl.vulkan.VK10.*;

//Vulkan + shaderpack: Iris redirects every world pass that targets MC's main colour into its
// gbuffers, so Voxy's raw composite into MC main colour is discarded by the pack's deferred passes.
// Composite into the pack's first opaque draw buffer (colortex0 for most packs) instead.
public final class VkIrisTargets {
    private VkIrisTargets() {}

    public static void applyBlockIds(me.cortex.voxy.client.core.model.ModelBakerySubsystem modelService) {
        var ids = net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings.INSTANCE.getBlockStateIds();
        if (ids != null) modelService.factory.setCustomBlockStateMapping(ids);
    }

    public static boolean lodsToVanillaDepth() {
        if (!me.cortex.voxy.client.core.util.IrisUtil.irisShaderpackActiveSafe()) return true;
        if (!(Iris.getPipelineManager().getPipelineNullable() instanceof IrisRenderingPipeline ipipe)) return true;
        var patch = ((IGetVoxyPatchData) ipipe).voxy$getPatchData();
        return patch == null || patch.emitToVanillaDepth();
    }

    public static boolean skipDepthHackFix() {
        if (!(Iris.getPipelineManager().getPipelineNullable() instanceof IrisRenderingPipeline ipipe)) return true;
        var patch = ((IGetVoxyPatchData) ipipe).voxy$getPatchData();
        return patch == null || patch.skipShaderDepthHackFix();
    }

    public static GpuTextureView opaqueColour(GpuTextureView mcColour) {
        if (!(Iris.getPipelineManager().getPipelineNullable() instanceof IrisRenderingPipeline ipipe) || !ipipe.shouldOverrideShaders()) return mcColour;
        var patch = ((IGetVoxyPatchData) ipipe).voxy$getPatchData();
        int index = patch == null || patch.getOpqaueTargets().length == 0 ? 0 : patch.getOpqaueTargets()[0];
        var view = ((IrisRenderingPipelineAccessor) ipipe).getRenderTargets().getOrCreate(index)
                .getTextureView(ipipe.getFlippedAfterPrepare().contains(index), false);
        //flush any lazily deferred Iris clear now, otherwise it would land on top of the LODs
        if (Iris.getRenderBackend() instanceof VulkanRenderBackend vk) vk.textures.beforeAccess(view.texture());
        return view;
    }

    /** Active Voxy pack contract, including packs that only sample depth. */
    public static IrisVoxyRenderPipelineData patchData() {
        if (!(Iris.getPipelineManager().getPipelineNullable() instanceof IrisRenderingPipeline ipipe) || !ipipe.shouldOverrideShaders()) return null;
        var data = ((IGetIrisVoxyPipelineData) ipipe).voxy$getPipelineData();
        var patch = ((IGetVoxyPatchData) ipipe).voxy$getPatchData();
        if (patch == null) return null;
        return data;
    }

    /** The pack's draw targets (GENERAL layout), with deferred Iris clears flushed. */
    public static GpuTextureView[] drawTargets(boolean translucent) {
        var ipipe = (IrisRenderingPipeline) Iris.getPipelineManager().getPipelineNullable();
        var patch = ((IGetVoxyPatchData) ipipe).voxy$getPatchData();
        int[] idx = translucent ? patch.getTranslucentTargets() : patch.getOpqaueTargets();
        var out = new GpuTextureView[idx.length];
        for (int i = 0; i < idx.length; i++) {
            out[i] = ((IrisRenderingPipelineAccessor) ipipe).getRenderTargets().getOrCreate(idx[i])
                    .getTextureView(ipipe.getFlippedAfterPrepare().contains(idx[i]), false);
            if (Iris.getRenderBackend() instanceof VulkanRenderBackend vk) vk.textures.beforeAccess(out[i].texture());
        }
        return out;
    }

    /** GL clears translucent targets not shared with the opaque pass (shared ones hold the opaque colour). */
    public static boolean[] translucentClears() {
        var patch = ((IGetVoxyPatchData) Iris.getPipelineManager().getPipelineNullable()).voxy$getPatchData();
        int[] t = patch.getTranslucentTargets(), o = patch.getOpqaueTargets();
        var out = new boolean[t.length];
        for (int i = 0; i < t.length; i++) {
            out[i] = true;
            for (int x : o) if (x == t[i]) out[i] = false;
        }
        return out;
    }

    public static void beforeAccess(GpuTextureView view) {
        if (Iris.getRenderBackend() instanceof VulkanRenderBackend vk) vk.textures.beforeAccess(view.texture());
    }
//Vulkan: the pack samples vxDepthTexOpaque/Trans as Voxy-projection depth. Voxy's D32S8 image is not a
    // renderpearl texture, so its depth aspect is copied each frame into one Iris can bind.
    //[0] = opaque depth (before translucents, read by the water shader), [1] = depth after translucents
    private static final com.mojang.renderpearl.api.textures.GpuTexture[] depthTex = new com.mojang.renderpearl.api.textures.GpuTexture[2];
    private static final GpuTextureView[] depthView = new GpuTextureView[2];
    private static final boolean[] depthFresh = new boolean[2];

    public static void releaseDepth() {
        for (int i = 0; i < depthView.length; i++) {
            if (depthView[i] == null) continue;
            depthView[i].close();
            depthTex[i].close();
            depthView[i] = null;
            depthTex[i] = null;
        }
    }

    public static GpuTextureView depthView(boolean trans) {
        int i = trans ? 1 : 0;
        return depthView[i] != null ? depthView[i] : depthView[0];
    }

    public static void exportDepth(me.cortex.voxy.client.core.vk.render.VkViewport vp, org.lwjgl.vulkan.VkCommandBuffer cmd, boolean trans) {
        int i = trans ? 1 : 0;
        if (depthTex[i] == null || depthTex[i].getWidth(0) != vp.width || depthTex[i].getHeight(0) != vp.height) {
            if (depthView[i] != null) { depthView[i].close(); depthTex[i].close(); }//renderpearl defers destruction past in-flight frames
            var device = com.mojang.blaze3d.systems.RenderSystem.getDevice();
            depthTex[i] = device.createTexture(trans ? "voxy vk depth trans" : "voxy vk depth", 15, com.mojang.renderpearl.api.GpuFormat.D32_FLOAT, vp.width, vp.height, 1, 1);
            depthView[i] = device.createTextureView(depthTex[i]);
            depthFresh[i] = true;
        }
        long dst = ((com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture) depthTex[i]).vkImage();
        vp.depthStencil.transition(VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT);
        try (var stack = org.lwjgl.system.MemoryStack.stackPush()) {
            //renderpearl keeps sampled textures in GENERAL; first use may still be UNDEFINED
            var imb = VkImageMemoryBarrier.calloc(1, stack).sType$Default()
                    .srcAccessMask(VK_ACCESS_SHADER_READ_BIT).dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                    .oldLayout(depthFresh[i] ? VK_IMAGE_LAYOUT_UNDEFINED : VK_IMAGE_LAYOUT_GENERAL).newLayout(VK_IMAGE_LAYOUT_GENERAL)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).image(dst);
            imb.subresourceRange().aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT).levelCount(1).layerCount(1);
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, null, null, imb);
            var region = VkImageCopy.calloc(1, stack);
            region.srcSubresource().aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT).layerCount(1);
            region.dstSubresource().aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT).layerCount(1);
            region.extent().set(vp.width, vp.height, 1);
            vkCmdCopyImage(cmd, vp.depthStencil.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, dst, VK_IMAGE_LAYOUT_GENERAL, region);
            imb.srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(VK_ACCESS_SHADER_READ_BIT)
                    .oldLayout(VK_IMAGE_LAYOUT_GENERAL);
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, null, imb);
        }
        depthFresh[i] = false;
        vp.depthStencil.transition(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT,
                VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0);
    }
}
