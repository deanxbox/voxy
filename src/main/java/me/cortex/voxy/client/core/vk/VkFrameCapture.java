package me.cortex.voxy.client.core.vk;

import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;

//Render-thread hand-off from the Sodium matrix capture to the LevelRenderer frame hook.
public final class VkFrameCapture {
    public static ChunkRenderMatrices matrices;
    public static double x, y, z;
    private VkFrameCapture() {}
}
