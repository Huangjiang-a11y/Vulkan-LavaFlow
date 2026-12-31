package dev.lavaflow.minecraft.vulkan;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout.UniformDescription;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PolygonMode;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;

import static dev.lavaflow.minecraft.vulkan.LavaFlowTestSupport.displayAvailable;
import static dev.lavaflow.minecraft.vulkan.LavaFlowTestSupport.exposeVulkanLoaderToLwjgl;
import static dev.lavaflow.minecraft.vulkan.LavaFlowTestSupport.restore;
import static dev.lavaflow.minecraft.vulkan.LavaFlowTestSupport.setSwitches;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.lwjgl.sdl.SDLInit.SDL_INIT_VIDEO;
import static org.lwjgl.sdl.SDLInit.SDL_Init;
import static org.lwjgl.sdl.SDLInit.SDL_Quit;
import static org.lwjgl.util.shaderc.Shaderc.shaderc_glsl_fragment_shader;
import static org.lwjgl.util.shaderc.Shaderc.shaderc_glsl_vertex_shader;

/**
 * 挂起待合并通道期间（下一份通道对象已创建、尚未 begin）的 uniform 直写放宽：
 * 正面对照打开开关写未被引用的纯 uniform，直写命中且合并保留；默认关闭、本帧已引用同一
 * uniform、以及 MAP_WRITE 缓冲三个负面对照都必须回落拷贝并收掉挂起合并。
 */
class PendingPassDirectWriteTest {

    private static final int SIZE = 64;
    private static final int BUFFER_SIZE = 128;
    private static final int ATTACHMENT_USAGE =
            GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING;
    private static final String PASS_A = "Post pass minecraft:blur/5";
    private static final String PASS_B = "GUI after blur";
    private static final String VERTEX_SOURCE =
            "#version 450\nvoid main() { gl_Position = vec4(0.0, 0.0, 0.0, 1.0); }";
    private static final String FRAGMENT_SOURCE =
            "#version 450\n"
                    + "layout(set = 0, binding = 0) uniform U { vec4 color; };\n"
                    + "layout(location = 0) out vec4 outColor;\n"
                    + "void main() { outColor = color; }";

    @Test
    void pendingPassDirectWriteKeepsMergeOnlyForUntouchedUniform() throws Exception {
        assumeTrue(displayAvailable(), "需要显示服务器才能初始化 SDL 视频子系统（本地可用 xvfb-run）");
        assertTrue(LavaFlowFrameStats.enabled(),
                "计数由 -Dlavaflow.frameStats=true 门控，关着时恒为 0，这条断言会空过");
        Map<String, String> saved = setSwitches(Map.of(
                "lavaflow.validation", "true",
                "lavaflow.forceLegacyRenderPass", "true",
                "lavaflow.directWrites", "true",
                "lavaflow.pendingPassDirectWrites", "false"));
        LavaFlowDevice device = null;
        LavaFlowGpuTexture color = null;
        LavaFlowGpuTexture depth = null;
        LavaFlowGpuBuffer dummy = null;
        LavaFlowGpuBuffer switchOff = null;
        LavaFlowGpuBuffer untouched = null;
        LavaFlowGpuBuffer referenced = null;
        LavaFlowGpuBuffer mapWrite = null;
        LavaFlowRenderPipeline pipeline = null;
        GpuTextureView colorView = null;
        GpuTextureView depthView = null;
        try {
            assumeTrue(SDL_Init(SDL_INIT_VIDEO), "SDL 视频子系统初始化失败");
            exposeVulkanLoaderToLwjgl();
            device = new LavaFlowDevice();
            LavaFlowVulkanContext context = device.context();
            assertFalse(context.dynamicRendering(),
                    "forceLegacyRenderPass 应关掉动态渲染：本用例固定覆盖 legacy 路径");
            assumeTrue(context.validationEnabled(),
                    "lavaflow.validation 被请求了，但这一层没装上：本用例的回收断言要靠它");
            assumeTrue(context.unifiedMemory(),
                    "uniform 直写只在统一内存设备上分配 host-visible 缓冲，非 UMA 设备本来就该走拷贝");
            LavaFlowCommandEncoder encoder = (LavaFlowCommandEncoder) device.createCommandEncoder();
            color = new LavaFlowGpuTexture(device, ATTACHMENT_USAGE, "pending direct write color",
                    GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
            depth = new LavaFlowGpuTexture(device, ATTACHMENT_USAGE, "pending direct write depth",
                    GpuFormat.D32_FLOAT, SIZE, SIZE, 1, 1);
            colorView = device.createTextureView(color, 0, 1);
            depthView = device.createTextureView(depth, 0, 1);
            pipeline = (LavaFlowRenderPipeline) device.compilePipeline(createInfo()).finishCompile();
            dummy = new LavaFlowGpuBuffer(device,
                    GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, BUFFER_SIZE);
            switchOff = new LavaFlowGpuBuffer(device,
                    GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, BUFFER_SIZE);
            untouched = new LavaFlowGpuBuffer(device,
                    GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, BUFFER_SIZE);
            referenced = new LavaFlowGpuBuffer(device,
                    GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, BUFFER_SIZE);
            mapWrite = new LavaFlowGpuBuffer(device,
                    GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_DST, BUFFER_SIZE);
            GpuBufferSlice dummySlice = dummy.slice(0, 16);

            // 对照：开关关闭、不写任何缓冲时，同一对标签与附件本身能合上，证明下面几条负面对照不是
            // 因为标签/附件对不上而“恒不合并”。
            long mergesBefore = LavaFlowFrameStats.mergeHitsTotal();
            drawPending(encoder, pipeline, colorView, depthView, PASS_A, dummySlice);
            drawSecond(encoder, pipeline, colorView, depthView, PASS_B, dummySlice);
            encoder.submit();
            assertEquals(mergesBefore + 1, LavaFlowFrameStats.mergeHitsTotal(),
                    "无写入的对照：挂起的 A 应由 B 续画合并");

            // 负面对照 1：默认关闭，下一份通道已创建时写纯 uniform 必须回落拷贝并收掉挂起合并。
            long before = LavaFlowFrameStats.directWritesTotal();
            mergesBefore = LavaFlowFrameStats.mergeHitsTotal();
            beginPendingPass(encoder, pipeline, colorView, depthView, PASS_A, dummySlice);
            RenderPassBackend b = encoder.createRenderPass(descriptor(colorView, depthView, PASS_B));
            encoder.writeToBuffer(switchOff.slice(0, 16), bytes());
            assertEquals(before, LavaFlowFrameStats.directWritesTotal(),
                    "开关默认关闭时不得直写");
            completeSecond(encoder, b, pipeline, dummySlice);
            encoder.submit();
            assertEquals(mergesBefore, LavaFlowFrameStats.mergeHitsTotal(),
                    "默认关闭时回落 copyToBuffer，必须收掉挂起合并（负面对照）");

            // 正面对照：打开开关，写一块本帧没被引用过的纯 uniform：直写命中且合并保留。
            System.setProperty("lavaflow.pendingPassDirectWrites", "true");
            before = LavaFlowFrameStats.directWritesTotal();
            mergesBefore = LavaFlowFrameStats.mergeHitsTotal();
            beginPendingPass(encoder, pipeline, colorView, depthView, PASS_A, dummySlice);
            b = encoder.createRenderPass(descriptor(colorView, depthView, PASS_B));
            encoder.writeToBuffer(untouched.slice(0, 16), bytes());
            assertEquals(before + 1, LavaFlowFrameStats.directWritesTotal(),
                    "挂起合并期间未被引用的纯 uniform 应直接写入常驻映射");
            completeSecond(encoder, b, pipeline, dummySlice);
            encoder.submit();
            assertEquals(mergesBefore + 1, LavaFlowFrameStats.mergeHitsTotal(),
                    "直写没有录 vkCmdCopyBuffer，挂起的合并必须保留并由 B 续上");

            // 负面对照 2：A 已经引用过同一块 uniform，写它必须回落拷贝，不能覆盖更早命令要读的数据。
            before = LavaFlowFrameStats.directWritesTotal();
            mergesBefore = LavaFlowFrameStats.mergeHitsTotal();
            beginPendingPass(encoder, pipeline, colorView, depthView, PASS_A, referenced.slice(0, 16));
            b = encoder.createRenderPass(descriptor(colorView, depthView, PASS_B));
            encoder.writeToBuffer(referenced.slice(0, 16), bytes());
            assertEquals(before, LavaFlowFrameStats.directWritesTotal(),
                    "本帧已被挂起通道引用的 uniform 不得直写");
            completeSecond(encoder, b, pipeline, dummySlice);
            encoder.submit();
            assertEquals(mergesBefore, LavaFlowFrameStats.mergeHitsTotal(),
                    "被引用 uniform 回落拷贝后必须收掉挂起合并（负面对照）");

            // 负面对照 3：MAP_WRITE 缓冲不在放宽范围内（directWriteReady 对它不看引用记录）。
            before = LavaFlowFrameStats.directWritesTotal();
            mergesBefore = LavaFlowFrameStats.mergeHitsTotal();
            beginPendingPass(encoder, pipeline, colorView, depthView, PASS_A, dummySlice);
            b = encoder.createRenderPass(descriptor(colorView, depthView, PASS_B));
            encoder.writeToBuffer(mapWrite.slice(0, 16), bytes());
            assertEquals(before, LavaFlowFrameStats.directWritesTotal(),
                    "挂起合并期间 MAP_WRITE 缓冲仍不得直写");
            completeSecond(encoder, b, pipeline, dummySlice);
            encoder.submit();
            assertEquals(mergesBefore, LavaFlowFrameStats.mergeHitsTotal(),
                    "MAP_WRITE 回落拷贝后必须收掉挂起合并（负面对照）");

            device.completePending();
            pipeline.close(); pipeline = null;
            dummy.close(); dummy = null;
            switchOff.close(); switchOff = null;
            untouched.close(); untouched = null;
            referenced.close(); referenced = null;
            mapWrite.close(); mapWrite = null;
            colorView.close(); colorView = null;
            depthView.close(); depthView = null;
            color.close(); color = null;
            depth.close(); depth = null;
            // 资源 close 只是进设备 deferred；device.close() 会先等 encoder 的在飞提交槽落地，
            // 再回收 deferred，顺序不能反。
            device.close(); device = null;

            assertTrue(context.validationMessages().isEmpty(),
                    () -> "挂起合并直写路径（含回收全程）产生了验证层告警： "
                            + context.validationMessages());
        } finally {
            if (pipeline != null) pipeline.close();
            if (dummy != null) dummy.close();
            if (switchOff != null) switchOff.close();
            if (untouched != null) untouched.close();
            if (referenced != null) referenced.close();
            if (mapWrite != null) mapWrite.close();
            if (colorView != null) colorView.close();
            if (depthView != null) depthView.close();
            if (color != null) color.close();
            if (depth != null) depth.close();
            if (device != null) {
                device.close();
            }
            restore(saved);
            SDL_Quit();
        }
    }

    private static void beginPendingPass(LavaFlowCommandEncoder encoder, LavaFlowRenderPipeline pipeline,
                                         GpuTextureView colorView, GpuTextureView depthView,
                                         String label, GpuBufferSlice uniform) {
        RenderPassBackend pass = encoder.createRenderPass(descriptor(colorView, depthView, label));
        pass.setPipeline(pipeline);
        pass.setUniform(0, uniform);
        pass.draw(3, 1, 0, 0);
        encoder.submitRenderPass();
    }

    private static void drawPending(LavaFlowCommandEncoder encoder, LavaFlowRenderPipeline pipeline,
                                    GpuTextureView colorView, GpuTextureView depthView,
                                    String label, GpuBufferSlice uniform) {
        beginPendingPass(encoder, pipeline, colorView, depthView, label, uniform);
    }

    private static void drawSecond(LavaFlowCommandEncoder encoder, LavaFlowRenderPipeline pipeline,
                                   GpuTextureView colorView, GpuTextureView depthView,
                                   String label, GpuBufferSlice uniform) {
        RenderPassBackend pass = encoder.createRenderPass(descriptor(colorView, depthView, label));
        completeSecond(encoder, pass, pipeline, uniform);
    }

    private static void completeSecond(LavaFlowCommandEncoder encoder, RenderPassBackend pass,
                                       LavaFlowRenderPipeline pipeline, GpuBufferSlice uniform) {
        pass.setPipeline(pipeline);
        pass.setUniform(0, uniform);
        pass.draw(3, 1, 0, 0);
        encoder.submitRenderPass();
    }

    private static RenderPassDescriptor descriptor(GpuTextureView colorView, GpuTextureView depthView,
                                                   String label) {
        return RenderPassDescriptor.builder(() -> label)
                .withColorAttachment(colorView, Optional.empty())
                .withDepthAttachment(depthView, OptionalDouble.empty())
                .withRenderArea(new RenderPass.RenderArea(0, 0, SIZE, SIZE))
                .build();
    }

    private static ByteBuffer bytes() {
        return ByteBuffer.allocateDirect(16);
    }

    private static BackendRenderPipeline.CreateInfo createInfo() {
        return new BackendRenderPipeline.CreateInfo(
                "pending pass direct write test",
                List.of(
                        new BackendRenderPipeline.CreateInfo.Shader("vertex", "main",
                                new CompiledShader(
                                        LavaFlowShaderc.compile(VERTEX_SOURCE,
                                                shaderc_glsl_vertex_shader, "pending-direct-v"),
                                        ShaderType.VERTEX)),
                        new BackendRenderPipeline.CreateInfo.Shader("fragment", "main",
                                new CompiledShader(
                                        LavaFlowShaderc.compile(FRAGMENT_SOURCE,
                                                shaderc_glsl_fragment_shader, "pending-direct-f"),
                                        ShaderType.FRAGMENT))),
                List.of(),   // no vertex buffers: the shaders read no attributes
                List.of(),   // no attribute bindings
                List.of(new UniformDescription("u", UniformType.UNIFORM_BUFFER)),
                0,           // push constants size
                DepthStencilState.DEFAULT,
                PolygonMode.FILL,
                false,       // cull
                List.of(new ColorTargetState(Optional.empty(), GpuFormat.RGBA8_UNORM,
                        ColorTargetState.WRITE_ALL)),
                PrimitiveTopology.TRIANGLES);
    }
}
