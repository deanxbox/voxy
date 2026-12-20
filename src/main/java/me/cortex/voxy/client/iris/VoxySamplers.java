package me.cortex.voxy.client.iris;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.opengl.GlDevice;
import com.mojang.renderpearl.backend.opengl.GlTextureView;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.sampler.SamplerHolder;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;


import java.util.HashMap;
import java.util.Map;

public class VoxySamplers {
    //shortcut: wrapper views are never closed (closing would delete voxy's texture) and leak one tiny object per resize/rebuild
    private static final Map<Long, GpuTextureView> VIEWS = new HashMap<>();

    public static void addSamplers(IrisRenderingPipeline pipeline, SamplerHolder samplers) {
        if (((IGetVoxyPatchData) pipeline).voxy$getPatchData() == null) return;
        samplers.addTextureSampler(new SamplerHolder.TextureBinding("voxy:depthOpaque", () -> view(pipeline, false), () -> GlSampler.MIPPED_NEAREST_NEAREST), false, "vxDepthTexOpaque");
        samplers.addTextureSampler(new SamplerHolder.TextureBinding("voxy:depthTrans", () -> view(pipeline, true), () -> GlSampler.MIPPED_NEAREST_NEAREST), false, "vxDepthTexTrans");
    }
    private static GpuTextureView view(IrisRenderingPipeline pipeline, boolean trans) {
        var pd = ((IGetIrisVoxyPipelineData) pipeline).voxy$getPipelineData();
        if (pd != null && pd.thePipeline != null) {
            var dt = (trans ? pd.thePipeline.fbTranslucent : pd.thePipeline.fb).getDepthTex();
            if (dt != null) {
                var device = (GlDevice) ((FrontendGpuDevice) RenderSystem.getDevice()).backend;
                long key = ((long) dt.id << 32) ^ ((long) dt.getWidth() << 16) ^ dt.getHeight();
                return VIEWS.computeIfAbsent(key, k -> {
                    var tex = new com.mojang.renderpearl.backend.opengl.GlTexture(device, 4, "voxy depth", GpuFormat.D24_UNORM_S8_UINT, dt.getWidth(), dt.getHeight(), 1, 1, dt.id, device.frameBufferCache());
                    var gv = new GlTextureView(device, tex, 0, 1, device.frameBufferCache());
                    return gv;
                });
            }
        }
        //Vulkan: Voxy depth copied into a renderpearl texture by VkIrisTargets.exportDepth
        var vk = VkIrisTargets.depthView(trans);
        if (vk != null) return vk;
        //first frame: voxy depth does not exist yet
        return ((me.cortex.voxy.client.mixin.iris.IrisRenderingPipelineAccessor) pipeline).getRenderTargets().getDepthTextureView(0);
    }
}
