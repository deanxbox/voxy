package me.cortex.voxy.client.mixin.vk;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct;
import org.lwjgl.vulkan.VkPhysicalDeviceDynamicRenderingFeatures;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Set;

//MC 26.4 creates its VkDevice without the features Voxy's VK pipeline records with
// (dynamic rendering, push descriptors, indirect-count draws, int64 quads). Request
// them as an OPTIONAL set (same pattern Iris uses) so MC still starts without them.
@Mixin(value = VulkanFeatureSets.class, remap = false)
public class MixinVulkanFeatureSets {
    @Unique
    private static final String VOXY_FEATURESET_NAME = "Voxy LOD rendering";

    @Inject(method = "optionalFeatureSets", at = @At("RETURN"))
    private static void voxy$addFeatures(CallbackInfoReturnable<Set<FeatureSet>> cir) {
        cir.getReturnValue().add(new FeatureSet(VOXY_FEATURESET_NAME,
                Set.of("VK_KHR_dynamic_rendering", "VK_KHR_push_descriptor"),
                Set.of(new VulkanFeature(new VulkanPNextStruct(VkPhysicalDeviceDynamicRenderingFeatures.class), "dynamicRendering"),
                        new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "drawIndirectCount"),
                        new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderInt64"))));
    }
}
