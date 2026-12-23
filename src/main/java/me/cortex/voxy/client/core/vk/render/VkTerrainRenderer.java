package me.cortex.voxy.client.core.vk.render;

import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.rendering.util.SharedIndexBuffer;
import me.cortex.voxy.client.iris.IrisVoxyRenderPipelineData;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import me.cortex.voxy.client.core.vk.VkBuffer;
import me.cortex.voxy.client.core.vk.VkCmd;
import me.cortex.voxy.client.core.vk.VkDownloadStream;
import me.cortex.voxy.client.core.vk.VkFrameCtx;
import me.cortex.voxy.client.core.vk.VkImage2D;
import me.cortex.voxy.client.core.vk.VkShaderPipeline;
import me.cortex.voxy.client.core.vk.VkShaderSource;
import me.cortex.voxy.client.core.vk.VkUploadStream;
import me.cortex.voxy.common.Logger;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkRenderingAttachmentInfoKHR;
import org.lwjgl.vulkan.VkRenderingInfoKHR;

import java.util.List;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.KHRDynamicRendering.vkCmdBeginRenderingKHR;
import static org.lwjgl.vulkan.KHRDynamicRendering.vkCmdEndRenderingKHR;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK12.vkCmdDrawIndexedIndirectCount;

//Pure-VK mirror of MDICSectionRenderer: the same six GPU passes (prep,
// raster-cull, command generation, translucency prefix sort + build, then
// opaque / temporal / translucent indexed-indirect-count draws) against the
// same buffer layouts, recorded into MC's frame command buffer with dynamic
// rendering over Voxy's offscreen colour + depth-stencil targets.
public class VkTerrainRenderer {
    //Draw-command offsets shared with the cmdgen/translucent shader defines.
    private static final int TRANSLUCENT_OFFSET = VkViewport.OPAQUE_DRAW_COUNT;
    private static final int TEMPORAL_OFFSET = TRANSLUCENT_OFFSET + VkViewport.TRANSLUCENT_DRAW_COUNT;

    private final VkFrameCtx ctx;
    private final VkUploadStream uploadStream;
    private final VkDownloadStream downloadStream;
    private final RenderProperties properties;
    private final VkSectionGeometryData geometry;
    private final VkModelStore modelStore;

    //MoltenVK fixed-count fallback state: the last-known REAL per-pass draw counts,
    // read back from drawCountCallBuffer each frame. On desktop the GPU sources
    // these counts itself via vkCmdDrawIndexedIndirectCount. Initialised to the
    // per-pass caps so the first few frames — before the first readback lands —
    // behave like the old section-count fallback, then converge to the true
    // visible counts.
    private int fbOpaqueDraws = VkViewport.OPAQUE_DRAW_COUNT;
    private int fbTranslucentDraws = VkViewport.TRANSLUCENT_DRAW_COUNT;
    private int fbTemporalDraws = VkViewport.TEMPORAL_DRAW_COUNT;

    private final VkBuffer uniform;
    private final VkBuffer distanceCountBuffer;
    private final VkBuffer indexBuffer;
    private final long depthBoundSampler;
    private final long lightmapSampler;

    private final VkShaderPipeline prep;
    private final VkShaderPipeline cmdGen;
    private final VkShaderPipeline prefixSum;
    private final VkShaderPipeline translucentGen;
    private final VkShaderPipeline cullRaster;
    private VkShaderPipeline terrainOpaque;
    private VkShaderPipeline terrainTranslucent;
    private int pipelineColorFormat = -1, pipelineDepthFormat = -1;
    private static final class PackPass {
        IrisVoxyRenderPipelineData data;
        int[] formats;
        VkShaderPipeline pipeline;
        VkShaderPipeline depthPrepass;//null when the pack can change coverage or depth

        void reset() {
            if (pipeline != null) pipeline.free();
            if (depthPrepass != null) depthPrepass.free();
            pipeline = null;
            depthPrepass = null;
            data = null;
        }
    }
    private final PackPass opaquePass = new PackPass();
    private final PackPass translucentPass = new PackPass();
    private VkBuffer packUniforms;

    public VkTerrainRenderer(VkFrameCtx ctx, VkUploadStream uploadStream, VkDownloadStream downloadStream,
                             RenderProperties properties, VkSectionGeometryData geometry, VkModelStore modelStore) {
        this.ctx = ctx;
        this.uploadStream = uploadStream;
        this.downloadStream = downloadStream;
        this.properties = properties;
        this.geometry = geometry;
        this.modelStore = modelStore;

        this.uniform = new VkBuffer(ctx, 1024).zero();
        this.distanceCountBuffer = new VkBuffer(ctx, 1024L * 4 + VkViewport.TRANSLUCENT_DRAW_COUNT * 4L).zero();

        //Shared index buffer: u16 quad pattern + u16 cube indices at CUBE_INDEX_OFFSET
        this.indexBuffer = new VkBuffer(ctx, SharedIndexBuffer.CUBE_INDEX_OFFSET + 6 * 2 * 3 * 2L);
        {
            var quads = SharedIndexBuffer.generateQuadIndicesShort(16380);
            long ptr = uploadStream.upload(this.indexBuffer, 0, this.indexBuffer.size());
            quads.cpyTo(ptr);
            VkCmd.writeCubeIndicesU16(ptr + SharedIndexBuffer.CUBE_INDEX_OFFSET);
            quads.free();
            uploadStream.commit();
            ctx.flushImmediate();
        }
        this.depthBoundSampler = VkImage2D.createSampler(ctx.vk(), false, false);
        this.lightmapSampler = VkImage2D.createSampler(ctx.vk(), false, true);

        //================= compute pipelines =================
        this.prep = new VkShaderPipeline(ctx, "prep.comp",
                VkShaderSource.load("voxy:lod/gl46/prep.comp", VkShaderSource.defs().build()),
                0, List.of(VkShaderPipeline.ubo(0), VkShaderPipeline.ssbo(1), VkShaderPipeline.ssbo(2)));

        this.cmdGen = new VkShaderPipeline(ctx, "cmdgen.comp",
                VkShaderSource.load("voxy:lod/gl46/cmdgen.comp", VkShaderSource.defs()
                        .def("TRANSLUCENT_WRITE_BASE", 1024)
                        .def("TEMPORAL_OFFSET", TEMPORAL_OFFSET)
                        .def("TRANSLUCENT_DISTANCE_BUFFER_BINDING", 7)
                        .build()),
                0, List.of(VkShaderPipeline.ubo(0), VkShaderPipeline.ssbo(1), VkShaderPipeline.ssbo(2),
                        VkShaderPipeline.ssbo(3), VkShaderPipeline.ssbo(4), VkShaderPipeline.ssbo(5),
                        VkShaderPipeline.ssbo(6), VkShaderPipeline.ssbo(7)));

        //Subgroup prefix sum on VK when the device advertises subgroup arithmetic
        // (MoltenVK/Metal simdgroups, NVIDIA, AMD, Intel — virtually every VK 1.1+
        // device). Falls back to the shared-memory Hillis-Steele scan otherwise.
        boolean useSubgroup = ctx.vk().subgroupArithmetic;
        this.prefixSum = new VkShaderPipeline(ctx, "prefixsum.comp",
                VkShaderSource.load(useSubgroup ? "voxy:util/prefixsum/inital3_vk.comp" : "voxy:util/prefixsum/simple.comp",
                        VkShaderSource.defs().def("IO_BUFFER", 0).build()),
                0, List.of(VkShaderPipeline.ssbo(0)));

        this.translucentGen = new VkShaderPipeline(ctx, "buildtranslucents.comp",
                VkShaderSource.load("voxy:lod/gl46/buildtranslucents.comp", VkShaderSource.defs()
                        .def("TRANSLUCENT_WRITE_BASE", 1024)
                        .def("TRANSLUCENT_DISTANCE_BUFFER_BINDING", 5)
                        .def("TRANSLUCENT_OFFSET", TRANSLUCENT_OFFSET)
                        .build()),
                0, List.of(VkShaderPipeline.ubo(0), VkShaderPipeline.ssbo(1), VkShaderPipeline.ssbo(2),
                        VkShaderPipeline.ssbo(3), VkShaderPipeline.ssbo(4), VkShaderPipeline.ssbo(5)));

        //================= raster cull pipeline (depth-only, no writes) =================
        var cullDesc = new VkShaderPipeline.GfxDesc();
        cullDesc.name = "cullraster";
        cullDesc.vertGlsl = VkShaderSource.load("voxy:lod/gl46/cull/raster.vert", VkShaderSource.defs().props(properties).build());
        cullDesc.fragGlsl = VkShaderSource.load("voxy:lod/gl46/cull/raster.frag", VkShaderSource.defs().props(properties).build());
        cullDesc.colorFormat = VK_FORMAT_UNDEFINED;
        cullDesc.depthFormat = VK_FORMAT_D32_SFLOAT_S8_UINT;
        cullDesc.stencilFormat = VK_FORMAT_D32_SFLOAT_S8_UINT;
        cullDesc.depthTest = true;
        cullDesc.depthWrite = false;
        cullDesc.colorWrite = false;
        cullDesc.depthCompare = VkCmd.closerEqual(this.properties);
        cullDesc.bindings = List.of(VkShaderPipeline.ubo(0), VkShaderPipeline.ssbo(1),
                VkShaderPipeline.ssbo(2), VkShaderPipeline.ssbo(3));
        this.cullRaster = new VkShaderPipeline(ctx, cullDesc);
    }

    private void ensureTerrainPipelines(VkViewport viewport) {
        int cf = viewport.colour.format;
        int df = viewport.depthStencil.format;
        if (this.terrainOpaque != null && cf == this.pipelineColorFormat && df == this.pipelineDepthFormat) return;
        if (this.terrainOpaque != null) {
            this.terrainOpaque.free();
            this.terrainTranslucent.free();
        }
        this.freePatched();
        var cardinalLight = net.minecraft.client.Minecraft.getInstance().level.cardinalLighting();
        String vert = VkShaderSource.load("voxy:lod/gl46/quads3.vert", VkShaderSource.defs().props(this.properties)
                .def("NO_SHADE_FACE_TINT", cardinalLight.up())
                .def("UP_FACE_TINT", cardinalLight.up())
                .def("DOWN_FACE_TINT", cardinalLight.down())
                .def("Z_AXIS_FACE_TINT", cardinalLight.north())
                .def("X_AXIS_FACE_TINT", cardinalLight.east())
                .build());


        var bindings = List.of(VkShaderPipeline.ubo(0), VkShaderPipeline.ssbo(1), VkShaderPipeline.ssbo(3),
                VkShaderPipeline.ssbo(4), VkShaderPipeline.ssbo(5),
                VkShaderPipeline.sampler(8), VkShaderPipeline.sampler(9), VkShaderPipeline.sampler(10));

        var opaque = new VkShaderPipeline.GfxDesc();
        opaque.name = "terrain-opaque";
        opaque.vertGlsl = vert;
        opaque.fragGlsl = VkShaderSource.load("voxy:lod/gl46/quads.frag", VkShaderSource.defs().props(this.properties).build());
        opaque.colorFormat = cf;
        opaque.depthFormat = df;
        opaque.stencilFormat = df;
        opaque.depthTest = true;
        opaque.depthWrite = true;
        opaque.depthCompare = VkCmd.closerEqual(this.properties);
        opaque.blend = false;
        opaque.stencilTestEqual1 = true;//only render where vanilla terrain is absent
        opaque.bindings = bindings;
        this.terrainOpaque = new VkShaderPipeline(this.ctx, opaque);

        var translucent = new VkShaderPipeline.GfxDesc();
        translucent.name = "terrain-translucent";
        translucent.vertGlsl = vert;
        translucent.fragGlsl = VkShaderSource.load("voxy:lod/gl46/quads.frag", VkShaderSource.defs().props(this.properties)
                .def("TRANSLUCENT").build());
        translucent.colorFormat = cf;
        translucent.depthFormat = df;
        translucent.stencilFormat = df;
        translucent.depthTest = true;
        translucent.depthWrite = true;
        translucent.depthCompare = VkCmd.closerEqual(this.properties);
        translucent.blend = true;
        translucent.stencilTestEqual1 = true;
        translucent.bindings = bindings;
        this.terrainTranslucent = new VkShaderPipeline(this.ctx, translucent);

        this.pipelineColorFormat = cf;
        this.pipelineDepthFormat = df;
    }

    //==================================================================================

    private final Matrix4f uniformScratch = new Matrix4f();
    public void uploadUniforms(VkViewport viewport, IrisVoxyRenderPipelineData data) {
        // Opaque, command generation and temporal use the same frame; commit both UBOs together.
        var uniforms = data == null ? null : data.getUniforms();
        if (uniforms != null) {
            uniforms.updater().accept(this.uploadStream.upload(this.packUniforms, 0, uniforms.size()));
        }
        long ptr = this.uploadStream.upload(this.uniform, 0, 96);
        var mat = this.uniformScratch.set(viewport.MVP);
        mat.translate(-viewport.innerTranslation.x, -viewport.innerTranslation.y, -viewport.innerTranslation.z);
        mat.getToAddress(ptr); ptr += 4 * 4 * 4;
        viewport.section.getToAddress(ptr); ptr += 4 * 3;
        if (viewport.frameId < 0) {
            Logger.error("Frame ID negative, this will cause things to break, wrapping around");
            viewport.frameId &= 0x7fffffff;
        }
        MemoryUtil.memPutInt(ptr, viewport.frameId & 0x7fffffff); ptr += 4;
        viewport.innerTranslation.getToAddress(ptr);
        this.uploadStream.commit();
    }

    /** Mirrors MDIC buildDrawCalls: prep -> raster cull -> cmdgen -> translucency sort. */
    public void buildDrawCalls(VkViewport viewport) {
        if (this.geometry.getSectionCount() == 0) return;
        var cmd = this.ctx.cmd();

        if (!this.ctx.vk().hasDrawIndirectCount) {
            //Fixed-count fallback (MoltenVK): renderTerrain issues
            // vkCmdDrawIndexedIndirect with maxDrawCount rather than a GPU-sourced
            // count, so trailing slots past the actual command count would be read
            // as stale draw commands from the previous frame. Zero the three
            // drawCallBuffer slices (opaque / temporal / translucent) here so any
            // un-overwritten slot reads as instanceCount=0 (a no-op draw). The
            // cmdgen compute below then writes the real commands on top; the fill
            // completes (with a barrier) before the cmdgen dispatch reads the buffer.
            // Gated to the fallback path only — the tight-count path (desktop Vulkan)
            // never reads past the actual count, so it pays nothing here.
            long stride = 5L * 4;
            vkCmdFillBuffer(cmd, viewport.drawCallBuffer.buffer, 0L, VkViewport.OPAQUE_DRAW_COUNT * stride, 0);
            vkCmdFillBuffer(cmd, viewport.drawCallBuffer.buffer, TEMPORAL_OFFSET * stride, VkViewport.TEMPORAL_DRAW_COUNT * stride, 0);
            vkCmdFillBuffer(cmd, viewport.drawCallBuffer.buffer, TRANSLUCENT_OFFSET * stride, VkViewport.TRANSLUCENT_DRAW_COUNT * stride, 0);
            this.ctx.barrier(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_SHADER_READ_BIT);
        }

        {//prep
            this.prep.bind(cmd);
            try (var b = this.prep.binder()) {
                b.ubo(0, this.uniform)
                        .ssbo(1, viewport.drawCountCallBuffer)
                        .ssbo(2, viewport.indirectLookupBuffer)
                        .push(cmd);
            }
            vkCmdDispatch(cmd, 1, 1, 1);
            //prep (compute) wrote the cull indirect args; the raster-cull draw
            // reads them. Scope to COMPUTE -> DRAW_INDIRECT|VERTEX_INPUT.
            this.ctx.computeToDrawBarrier();
        }

        {//raster occlusion test into the visibility buffer (depth-tested box draw, no writes)
            this.beginRendering(cmd, viewport, 0L, true);//depth-only
            this.cullRaster.bind(cmd);
            VkCmd.setViewportScissor(cmd, viewport.width, viewport.height);
            try (var b = this.cullRaster.binder()) {
                b.ubo(0, this.uniform)
                        .ssbo(1, this.geometry.metadataBuffer())
                        .ssbo(2, viewport.visibilityBuffer)
                        .ssbo(3, viewport.indirectLookupBuffer)
                        .push(cmd);
            }
            vkCmdBindIndexBuffer(cmd, this.indexBuffer.buffer, 0, VK_INDEX_TYPE_UINT16);
            vkCmdDrawIndexedIndirect(cmd, viewport.drawCountCallBuffer.buffer, 6 * 4, 1, 20);
            vkCmdEndRenderingKHR(cmd);
            //The raster-cull draw wrote visibilityData (SSBO) from the fragment
            // shader; the consumer is the cmdgen compute. Scope to those stages
            // instead of the previous fullBarrier (ALL_COMMANDS -> ALL_COMMANDS)
            // which forced a full pipeline stall on every frame.
            this.ctx.barrier(VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                    VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
        }

        {//command generation (indirect dispatch sized by prep)
            vkCmdFillBuffer(cmd, this.distanceCountBuffer.buffer, 0, 1024L * 4, 0);
            this.ctx.barrier(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
            this.cmdGen.bind(cmd);
            try (var b = this.cmdGen.binder()) {
                b.ubo(0, this.uniform)
                        .ssbo(1, viewport.drawCallBuffer)
                        .ssbo(2, viewport.drawCountCallBuffer)
                        .ssbo(3, this.geometry.metadataBuffer())
                        .ssbo(4, viewport.visibilityBuffer)
                        .ssbo(5, viewport.indirectLookupBuffer)
                        .ssbo(6, viewport.positionScratchBuffer)
                        .ssbo(7, this.distanceCountBuffer)
                        .push(cmd);
            }
            vkCmdDispatchIndirect(cmd, viewport.drawCountCallBuffer.buffer, 0);
            //cmdgen -> prefixsum: both compute. The draw that consumes these
            // indirect commands is guarded by renderTerrain's own barrier.
            this.ctx.computeToComputeBarrier();
        }

        {//translucency sorting
            this.prefixSum.bind(cmd);
            try (var b = this.prefixSum.binder()) {
                b.ssbo(0, this.distanceCountBuffer).push(cmd);
            }
            vkCmdDispatch(cmd, 1, 1, 1);
            //prefixsum -> translucentGen: both compute.
            this.ctx.computeToComputeBarrier();

            this.translucentGen.bind(cmd);
            try (var b = this.translucentGen.binder()) {
                b.ubo(0, this.uniform)
                        .ssbo(1, viewport.drawCallBuffer)
                        .ssbo(2, viewport.drawCountCallBuffer)
                        .ssbo(3, this.geometry.metadataBuffer())
                        .ssbo(4, viewport.indirectLookupBuffer)
                        .ssbo(5, this.distanceCountBuffer)
                        .push(cmd);
            }
            vkCmdDispatchIndirect(cmd, viewport.drawCountCallBuffer.buffer, 0);
            //No trailing barrier here: the translucent commands written into
            // drawCallBuffer are read by renderTranslucent's renderTerrain, which
            // issues its own COMPUTE|TRANSFER -> DRAW_INDIRECT|VERTEX|FRAGMENT
            // barrier (line ~355) before drawing. The previous computeToAllBarrier
            // here was redundant with that draw barrier and serialised the GPU.
        }

        if (!this.ctx.vk().hasDrawIndirectCount) {
            //Read the three real per-pass draw counts back to the CPU so next frame's
            // fixed-count multi-draws track them instead of the worst-case section
            // cap (see fixedCountBudget). The counts live at opaque@12 / translucent@16
            // / temporal@20 in drawCountCallBuffer; download those 12 bytes on the same
            // async, event-retired path the traversal request readback already uses
            // (commit() scopes its own COMPUTE->TRANSFER->HOST barriers). The callback
            // runs on the render thread from pollRetired, so the plain field writes are
            // race-free. Desktop (drawIndirectCount) neither needs nor issues this.
            this.downloadStream.download(viewport.drawCountCallBuffer, 12, 12, (ptr, size) -> {
                this.fbOpaqueDraws = clampCount(MemoryUtil.memGetInt(ptr), VkViewport.OPAQUE_DRAW_COUNT);
                this.fbTranslucentDraws = clampCount(MemoryUtil.memGetInt(ptr + 4), VkViewport.TRANSLUCENT_DRAW_COUNT);
                this.fbTemporalDraws = clampCount(MemoryUtil.memGetInt(ptr + 8), VkViewport.TEMPORAL_DRAW_COUNT);
            });
        }
    }

    private static int clampCount(int value, int cap) {
        return value < 0 ? 0 : Math.min(value, cap);
    }

    /**
     * Draw-count upper bound for one terrain pass. On desktop Vulkan the GPU sources
     * the real count from drawCountCallBuffer (vkCmdDrawIndexedIndirectCount), so the
     * section-derived {@code cap} is only a ceiling and is returned unchanged. On
     * MoltenVK — which lacks drawIndirectCount — the fixed-count multi-draw instead
     * iterates whatever count it is handed, encoding one Metal draw per slot; handing
     * it the section-count ceiling means tens of thousands of no-op draws every frame,
     * invariant to where the camera looks (this is why sky/occlusion culling produced
     * no Mac speed-up). Bounding it to the last-known real count plus headroom lets the
     * culling actually reduce Mac draw cost. The full drawCallBuffer is still zeroed per
     * frame, so every slot within the ceiling reads either a real command or a no-op —
     * a transient under-estimate during fast camera motion only drops a few LOD draws
     * for a frame or two, never reads stale geometry.
     */
    private int fixedCountBudget(int lastKnownCount, int headroom, int cap) {
        if (this.ctx.vk().hasDrawIndirectCount) return cap;
        int budget = (int) (lastKnownCount * 1.5f) + headroom;
        return Math.min(cap, Math.max(0, budget));
    }

    public void renderOpaque(VkViewport viewport, GpuTextureView[] targets) {
        //Build pipelines BEFORE the section-count guard: within a frame geometry is
        // uploaded after this call (nodeManager.tick/buildDrawCalls), so renderTemporal/
        // renderTranslucent can see sectionCount>0 later this same frame. If we skipped
        // ensure here when the count is momentarily 0, those calls would bind a null
        // pipeline. ensureTerrainPipelines is idempotent (no-op once built for the format).
        this.ensureTerrainPipelines(viewport);
        if (this.geometry.getSectionCount() == 0) return;
        int cap = Math.min((int) (this.geometry.getSectionCount() * 4.4 + 128), VkViewport.OPAQUE_DRAW_COUNT);
        int maxDraw = this.fixedCountBudget(this.fbOpaqueDraws, 1024, cap);
        if (targets != null) this.renderPatched(viewport, this.opaquePass, targets, null, 0, 4 * 3, maxDraw);
        else this.renderTerrain(viewport, viewport.colour.view, this.terrainOpaque, 0, 4 * 3, maxDraw, false);
    }

    public void renderTemporal(VkViewport viewport, GpuTextureView[] targets) {
        this.ensureTerrainPipelines(viewport);
        if (this.geometry.getSectionCount() == 0) return;
        int cap = Math.min(this.geometry.getSectionCount(), VkViewport.TEMPORAL_DRAW_COUNT);
        int maxDraw = this.fixedCountBudget(this.fbTemporalDraws, 256, cap);
        if (targets != null) this.renderPatched(viewport, this.opaquePass, targets, null, TEMPORAL_OFFSET * 5L * 4, 4 * 5, maxDraw);
        else this.renderTerrain(viewport, viewport.colour.view, this.terrainOpaque, TEMPORAL_OFFSET * 5L * 4, 4 * 5, maxDraw, false);
    }

    /** Translucents draw onto the SSAO output (mirrors the GL fbSSAO target). */
    public void renderTranslucent(VkViewport viewport, GpuTextureView[] targets) {
        this.ensureTerrainPipelines(viewport);
        if (this.geometry.getSectionCount() == 0) return;
        int cap = Math.min(this.geometry.getSectionCount(), VkViewport.TRANSLUCENT_DRAW_COUNT);
        int maxDraw = this.fixedCountBudget(this.fbTranslucentDraws, 256, cap);
        if (targets != null) this.renderPatched(viewport, this.translucentPass, targets, me.cortex.voxy.client.iris.VkIrisTargets.translucentClears(), TRANSLUCENT_OFFSET * 5L * 4, 4 * 4, maxDraw);
        else this.renderTerrain(viewport, viewport.colourSSAO.view, this.terrainTranslucent, TRANSLUCENT_OFFSET * 5L * 4, 4 * 4, maxDraw, false);
    }

    private static final java.util.List<VkShaderPipeline.Binding> BASE_BINDINGS = List.of(VkShaderPipeline.ubo(0), VkShaderPipeline.ssbo(1), VkShaderPipeline.ssbo(3),
            VkShaderPipeline.ssbo(4), VkShaderPipeline.ssbo(5),
            VkShaderPipeline.sampler(8), VkShaderPipeline.sampler(9), VkShaderPipeline.sampler(10));
    private static final int PACK_UBO_BINDING = 7, PACK_SAMPLER_BASE = 16;

    private void freePatched() {
        this.opaquePass.reset();
        this.translucentPass.reset();
    }

    private static int glBlendToVk(int gl) {
        return switch (gl) {
            case 0 -> VK_BLEND_FACTOR_ZERO;
            case 1 -> VK_BLEND_FACTOR_ONE;
            case 0x300 -> VK_BLEND_FACTOR_SRC_COLOR;
            case 0x301 -> VK_BLEND_FACTOR_ONE_MINUS_SRC_COLOR;
            case 0x302 -> VK_BLEND_FACTOR_SRC_ALPHA;
            case 0x303 -> VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
            case 0x304 -> VK_BLEND_FACTOR_DST_ALPHA;
            case 0x305 -> VK_BLEND_FACTOR_ONE_MINUS_DST_ALPHA;
            case 0x306 -> VK_BLEND_FACTOR_DST_COLOR;
            case 0x307 -> VK_BLEND_FACTOR_ONE_MINUS_DST_COLOR;
            default -> VK_BLEND_FACTOR_ONE;
        };
    }

    public boolean preparePatch(VkViewport viewport, IrisVoxyRenderPipelineData data, GpuTextureView[] targets, boolean translucent) {
        this.ensureTerrainPipelines(viewport);
        if (targets.length == 0) return false;
        var pass = translucent ? this.translucentPass : this.opaquePass;
        boolean reuse = pass.data == data && pass.formats.length == targets.length;
        for (int i = 0; i < targets.length; i++) {
            if (targets[i].getWidth(0) != viewport.width || targets[i].getHeight(0) != viewport.height) return false;
            if (reuse && pass.formats[i] != VkFrameHost.vkFormat(targets[i])) reuse = false;
        }
        if (reuse) return pass.pipeline != null;
        pass.reset();
        pass.data = data;
        int[] formats = pass.formats = new int[targets.length];
        for (int i = 0; i < targets.length; i++) formats[i] = VkFrameHost.vkFormat(targets[i]);
        if (data.getSsboSet() != null) {
            Logger.error("Voxy VK: shader pack voxy SSBOs are not supported on Vulkan, using unpatched translucents");
            return false;
        }
        var uniforms = data.getUniforms();
        var images = data.getImageSet();
        var frag = new StringBuilder(VkShaderSource.load("voxy:lod/gl46/quads.frag", VkShaderSource.defs().props(this.properties)
                .defIf("TRANSLUCENT", translucent).def("PATCHED_SHADER").build())).append("\n\n");
        if (uniforms != null) frag.append("layout(binding = " + PACK_UBO_BINDING + ", std140) uniform ShaderUniformBindings ").append(uniforms.layout()).append(";\n\n");
        if (images != null) frag.append("#define BASE_SAMPLER_BINDING_INDEX " + PACK_SAMPLER_BASE + "\n").append(images.layout()).append("\n\n");
        frag.append(translucent ? data.translucentFragPatch() : data.opaqueFragPatch());

        var bindings = new java.util.ArrayList<>(BASE_BINDINGS);
        if (uniforms != null) bindings.add(VkShaderPipeline.ubo(PACK_UBO_BINDING));
        if (images != null) for (int i = 0; i < images.vk().size(); i++) bindings.add(VkShaderPipeline.sampler(PACK_SAMPLER_BASE + i));

        int[][] blend = new int[targets.length][];
        for (int i = 0; translucent && i < targets.length; i++) {
            var s = data.blending == null ? null : data.blending.get(i);
            if (s == null && data.blending != null) s = data.blending.get(-1);
            //GL default with no blending entry: standard alpha blend (Iris translucent default)
            blend[i] = s == null ? new int[]{VK_BLEND_FACTOR_SRC_ALPHA, VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA}
                    : s.off() ? null : new int[]{glBlendToVk(s.sRGB()), glBlendToVk(s.dRGB()), glBlendToVk(s.sA()), glBlendToVk(s.dA())};
        }

        var d = new VkShaderPipeline.GfxDesc();
        d.name = translucent ? "terrain-translucent-patched" : "terrain-opaque-patched";
        // Both stages must agree on raw light/tint versus pre-lit colour in interData.
        d.vertGlsl = VkShaderSource.load("voxy:lod/gl46/quads3.vert", VkShaderSource.defs().props(this.properties)
                .def("PATCHED_SHADER").defIf("TAA_PATCH", data.TAA != null).build());
        if (data.TAA != null) {
            if (uniforms != null) d.vertGlsl += "\nlayout(binding = " + PACK_UBO_BINDING + ", std140) uniform ShaderUniformBindings " + uniforms.layout() + ";\n";
            d.vertGlsl += "\nvec2 taaShift()\n" + data.TAA + "\n";
        }
        d.fragGlsl = frag.toString();
        d.colorFormats = formats;
        d.blendFactors = blend;
        d.depthFormat = viewport.depthStencil.format;
        d.stencilFormat = viewport.depthStencil.format;
        d.depthTest = true;
        d.depthWrite = true;
        d.depthCompare = VkCmd.closerEqual(this.properties);
        d.stencilTestEqual1 = true;
        d.bindings = bindings;
        //Pack lighting is expensive and LOD draws are unsorted: lay down depth first so only visible fragments are shaded.
        // Skipped if the patch itself can discard or write depth, as the prepass would not see that.
        String patch = translucent ? null : data.opaqueFragPatch();
        boolean prepass = patch != null && !patch.contains("discard") && !patch.contains("gl_FragDepth");
        try {
            if (prepass) {
                String shaded = d.fragGlsl;
                d.name = "terrain-opaque-prepass";
                d.fragGlsl = VkShaderSource.load("voxy:lod/gl46/quads.frag", VkShaderSource.defs().props(this.properties).def("DEPTH_ONLY").build());
                d.colorWrite = false;
                pass.depthPrepass = new VkShaderPipeline(this.ctx, d);
                d.name = "terrain-opaque-patched";
                d.fragGlsl = shaded + "\nlayout(early_fragment_tests) in;\n";
                d.colorWrite = true;
                d.depthWrite = false;
                d.depthCompare = VK_COMPARE_OP_EQUAL;
            }
            pass.pipeline = new VkShaderPipeline(this.ctx, d);
        } catch (Throwable e) {
            Logger.error("Failed to compile shader patch: " + d.name, e);
            return false;
        }
        if (uniforms != null && (this.packUniforms == null || this.packUniforms.size() < uniforms.size())) {
            if (this.packUniforms != null) this.packUniforms.free();
            this.packUniforms = new VkBuffer(this.ctx, Math.max(16, uniforms.size()));
        }
        return true;
    }

    private void renderPatched(VkViewport viewport, PackPass pass, GpuTextureView[] targets, boolean[] clears,
                               long offset, long countOffset, int maxDraw) {
        var cmd = this.ctx.cmd();
        var data = pass.data;
        var uniforms = data.getUniforms();
        this.ctx.barrier(VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
                VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT | VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_VERTEX_INPUT_BIT | VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                VK_ACCESS_INDIRECT_COMMAND_READ_BIT | VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_INDEX_READ_BIT | VK_ACCESS_UNIFORM_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
        final int rw = viewport.width, rh = viewport.height;
        // Iris may flush pending image clears while resolving samplers, before dynamic rendering starts.
        pass.pipeline.bind(cmd);
        VkCmd.setViewportScissor(cmd, rw, rh);
        try (var b = pass.pipeline.binder()) {
            b.ubo(0, this.uniform)
                    .ssbo(1, this.geometry.geometryBuffer())
                    .ssbo(3, this.modelStore.modelBuffer)
                    .ssbo(4, this.modelStore.modelColourBuffer)
                    .ssbo(5, viewport.positionScratchBuffer)
                    .sampler(8, this.modelStore.atlas.view, this.modelStore.atlasSampler, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                    .sampler(9, VkFrameHost.lightmapView(), this.lightmapSampler, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                    .sampler(10, viewport.depthBoundSampleView, this.depthBoundSampler, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            if (uniforms != null) b.ubo(PACK_UBO_BINDING, this.packUniforms);
            var images = data.getImageSet();
            if (images != null) {
                for (int i = 0; i < images.vk().size(); i++) {
                    var s = images.vk().get(i);
                    var view = s.view() == null ? null : s.view().get();
                    if (view == null) {//unsupported on VK: bind the lightmap so the descriptor stays valid
                        b.sampler(PACK_SAMPLER_BASE + i, VkFrameHost.lightmapView(), this.lightmapSampler, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                        continue;
                    }
                    me.cortex.voxy.client.iris.VkIrisTargets.beforeAccess(view);
                    b.sampler(PACK_SAMPLER_BASE + i, VkFrameHost.vkView(view), s.sampler().getAsLong(), VK_IMAGE_LAYOUT_GENERAL);
                }
            }
            b.push(cmd);
        }
        try (MemoryStack stack = stackPush()) {
            var ds = VkRenderingAttachmentInfoKHR.calloc(stack).sType$Default()
                    .imageView(viewport.depthStencil.view)
                    .imageLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL)
                    .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD).storeOp(VK_ATTACHMENT_STORE_OP_STORE);
            var colours = VkRenderingAttachmentInfoKHR.calloc(targets.length, stack);
            for (int i = 0; i < targets.length; i++) {
                colours.get(i).sType$Default()
                        .imageView(VkFrameHost.vkView(targets[i]))
                        .imageLayout(VK_IMAGE_LAYOUT_GENERAL)
                        .loadOp(clears != null && clears[i] ? VK_ATTACHMENT_LOAD_OP_CLEAR : VK_ATTACHMENT_LOAD_OP_LOAD)
                        .storeOp(VK_ATTACHMENT_STORE_OP_STORE);//clearValue calloc'd = 0
            }
            var info = VkRenderingInfoKHR.calloc(stack).sType$Default()
                    .renderArea(VkRect2D.calloc(stack).extent(e -> e.width(rw).height(rh)))
                    .layerCount(1)
                    .pColorAttachments(colours)
                    .pDepthAttachment(ds)
                    .pStencilAttachment(ds);
            vkCmdBeginRenderingKHR(cmd, info);
        }
        if (pass.depthPrepass != null) {
            //identical bindings, so the descriptors pushed above stay valid across both pipelines
            pass.depthPrepass.bind(cmd);
            this.drawTerrain(viewport, offset, countOffset, maxDraw);
            pass.pipeline.bind(cmd);
        }
        this.drawTerrain(viewport, offset, countOffset, maxDraw);
        vkCmdEndRenderingKHR(cmd);
        //the pack's later deferred/composite passes sample these targets
        this.ctx.barrier(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
                VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
    }

    private void renderTerrain(VkViewport viewport, long colorView, VkShaderPipeline pipeline,
                               long indirectOffset, long drawCountOffset, int maxDrawCount, boolean clear) {
        var cmd = this.ctx.cmd();
        this.ctx.barrier(VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT,
                VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT | VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_VERTEX_INPUT_BIT,
                VK_ACCESS_INDIRECT_COMMAND_READ_BIT | VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_INDEX_READ_BIT);

        this.beginRendering(cmd, viewport, colorView, !clear);//LOAD unless first pass (which cleared via compositor setup)
        pipeline.bind(cmd);
        VkCmd.setViewportScissor(cmd, viewport.width, viewport.height);
        long lightmapView = VkFrameHost.lightmapView();
        try (var b = pipeline.binder()) {
            b.ubo(0, this.uniform)
                    .ssbo(1, this.geometry.geometryBuffer())
                    .ssbo(3, this.modelStore.modelBuffer)
                    .ssbo(4, this.modelStore.modelColourBuffer)
                    .ssbo(5, viewport.positionScratchBuffer)
                    .sampler(8, this.modelStore.atlas.view, this.modelStore.atlasSampler, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                    .sampler(9, lightmapView, this.lightmapSampler, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                    .sampler(10, viewport.depthBoundSampleView, this.depthBoundSampler, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                    .push(cmd);
        }
        this.drawTerrain(viewport, indirectOffset, drawCountOffset, maxDrawCount);
        vkCmdEndRenderingKHR(cmd);
    }

    private void drawTerrain(VkViewport viewport, long indirectOffset, long drawCountOffset, int maxDrawCount) {
        var cmd = this.ctx.cmd();
        vkCmdBindIndexBuffer(cmd, this.indexBuffer.buffer, 0, VK_INDEX_TYPE_UINT16);
        if (this.ctx.vk().hasDrawIndirectCount) {
            //Tight-count path: the GPU reads the actual draw count from the count
            // buffer each frame. Requires the drawIndirectCount Vulkan 1.2 feature
            // to be enabled on the device — desktop Vulkan (NVIDIA/AMD/Intel) enables
            // it; MoltenVK does not (see the else branch).
            vkCmdDrawIndexedIndirectCount(cmd,
                    viewport.drawCallBuffer.buffer, indirectOffset,
                    viewport.drawCountCallBuffer.buffer, drawCountOffset,
                    maxDrawCount, 5 * 4);
        } else {
            //MoltenVK/macOS fixed-count fallback: drawIndirectCount is not enabled
            // on MC's adopted Vulkan device (MC's DeviceFeatures record does not
            // even track it), and calling the function without the feature enabled
            // is invalid usage that MoltenVK degenerates. The drawCallBuffer slice
            // for this pass is zeroed per frame in buildDrawCalls (gated to this
            // fallback path) so trailing slots past the actual command count read
            // instanceCount=0 (no-op draws); a fixed-count multi-draw over the
            // clamped maxDrawCount is therefore correct, just less tight.
            vkCmdDrawIndexedIndirect(cmd, viewport.drawCallBuffer.buffer, indirectOffset, maxDrawCount, 5 * 4);
        }
    }

    /**
     * Begin dynamic rendering over the offscreen targets (always LOAD; clears
     * happen in the depth-setup pass). {@code colorView} selects the colour
     * attachment (main colour vs SSAO output); 0 = depth-only.
     */
    private void beginRendering(VkCommandBuffer cmd, VkViewport viewport,
                                long colorView, boolean load) {
        try (MemoryStack stack = stackPush()) {
            var depthAttach = VkRenderingAttachmentInfoKHR.calloc(stack).sType$Default()
                    .imageView(viewport.depthStencil.view)
                    .imageLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL)
                    .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD)
                    .storeOp(VK_ATTACHMENT_STORE_OP_STORE);
            var stencilAttach = VkRenderingAttachmentInfoKHR.calloc(stack).sType$Default()
                    .imageView(viewport.depthStencil.view)
                    .imageLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL)
                    .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD)
                    .storeOp(VK_ATTACHMENT_STORE_OP_STORE);
            var info = VkRenderingInfoKHR.calloc(stack).sType$Default()
                    .renderArea(VkRect2D.calloc(stack).extent(e -> e.width(viewport.width).height(viewport.height)))
                    .layerCount(1)
                    .pDepthAttachment(depthAttach)
                    .pStencilAttachment(stencilAttach);
            if (colorView != 0L) {
                var colorAttach = VkRenderingAttachmentInfoKHR.calloc(1, stack).sType$Default()
                        .imageView(colorView)
                        .imageLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                        .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD)
                        .storeOp(VK_ATTACHMENT_STORE_OP_STORE);
                info.pColorAttachments(colorAttach);
            }
            vkCmdBeginRenderingKHR(cmd, info);
        }
    }

    public void free() {
        this.prep.free();
        this.cmdGen.free();
        this.prefixSum.free();
        this.translucentGen.free();
        this.cullRaster.free();
        if (this.terrainOpaque != null) {
            this.terrainOpaque.free();
            this.terrainTranslucent.free();
        }
        this.freePatched();
        if (this.packUniforms != null) this.packUniforms.free();
        //depthBoundSampler/lightmapSampler come from VkImage2D.createSampler's
        // device-lifetime cache (shared handles); never destroy them per-object
        // (multi-free vkDestroySampler -> SIGSEGV on world unload).
        this.uniform.free();
        this.distanceCountBuffer.free();
        this.indexBuffer.free();
    }
}
