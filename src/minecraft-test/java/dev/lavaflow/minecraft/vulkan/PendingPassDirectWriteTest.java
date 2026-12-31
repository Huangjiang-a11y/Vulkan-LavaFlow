package dev.lavaflow.minecraft.vulkan;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.PrimitiveTopology;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.BindGroupLayout;
import com.mojang.blaze3d.pipeline.ColorTargetState;
import com.mojang.blaze3d.pipeline.DepthStencilState;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.PolygonMode;
import com.mojang.blaze3d.shaders.ShaderType;
import com.mojang.blaze3d.shaders.UniformType;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderPassBackend;
import com.mojang.blaze3d.systems.RenderPassDescriptor;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.resources.Identifier;
import org.joml.Vector4f;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static dev.lavaflow.minecraft.vulkan.LavaFlowTestSupport.displayAvailable;
import static dev.lavaflow.minecraft.vulkan.LavaFlowTestSupport.exposeVulkanLoaderToLwjgl;
import static dev.lavaflow.minecraft.vulkan.LavaFlowTestSupport.restore;
import static dev.lavaflow.minecraft.vulkan.LavaFlowTestSupport.setSwitches;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.lwjgl.glfw.GLFW.GLFW_CLIENT_API;
import static org.lwjgl.glfw.GLFW.GLFW_FALSE;
import static org.lwjgl.glfw.GLFW.GLFW_NO_API;
import static org.lwjgl.glfw.GLFW.GLFW_VISIBLE;
import static org.lwjgl.glfw.GLFW.glfwCreateWindow;
import static org.lwjgl.glfw.GLFW.glfwDefaultWindowHints;
import static org.lwjgl.glfw.GLFW.glfwDestroyWindow;
import static org.lwjgl.glfw.GLFW.glfwWindowHint;
import static org.lwjgl.system.MemoryUtil.NULL;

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
    private static final Identifier VERTEX_ID = Identifier.parse("lavaflow_pending_direct_test:vertex");
    private static final Identifier FRAGMENT_ID = Identifier.parse("lavaflow_pending_direct_test:fragment");
    private static final String PASS_A = "Post pass minecraft:blur/5";
    private static final String PASS_B = "GUI after blur";
    private static final String VERTEX_SOURCE =
            "#version 450\nvoid main() { gl_Position = vec4(0.0, 0.0, 0.0, 1.0); }";
    private static final String FRAGMENT_SOURCE =
            "#version 450\n"
                    + "layout(binding = 0, std140) uniform u { vec4 color; };\n"
                    + "layout(location = 0) out vec4 outColor;\n"
                    + "void main() { outColor = color; }";

    @BeforeAll
    static void initGlfw() {
        assumeTrue(displayAvailable(), "需要显示服务器才能创建 GLFW 窗口（本地可用 xvfb-run）");
        LavaFlowTestSupport.ensureGlfw();
    }

    @Test
    void pendingPassDirectWriteKeepsMergeOnlyForUntouchedUniform() throws Exception {
        assumeTrue(displayAvailable(), "需要显示服务器才能创建 GLFW 窗口（本地可用 xvfb-run）");
        assertTrue(LavaFlowFrameStats.enabled(),
                "计数由 -Dlavaflow.frameStats=true 门控，关着时恒为 0，这条断言会空过");
        Map<String, String> saved = setSwitches(Map.of(
                "lavaflow.validation", "true",
                "lavaflow.forceLegacyRenderPass", "true",
                "lavaflow.directWrites", "true",
                "lavaflow.pendingPassDirectWrites", "false"));
        LavaFlowDevice device = null;
        LavaFlowGpuTexture color = null;
        LavaFlowGpuBuffer dummy = null;
        LavaFlowGpuBuffer switchOff = null;
        LavaFlowGpuBuffer untouched = null;
        LavaFlowGpuBuffer referenced = null;
        LavaFlowGpuBuffer mapWrite = null;
        RenderPipeline pipeline = null;
        GpuTextureView colorView = null;
        long window = NULL;
        try {
            glfwDefaultWindowHints();
            glfwWindowHint(GLFW_CLIENT_API, GLFW_NO_API);
            glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
            window = glfwCreateWindow(320, 240, "LavaFlow pending direct write test", NULL, NULL);
            assertNotEquals(NULL, window, "无法创建 GLFW 窗口");
            exposeVulkanLoaderToLwjgl();
            device = new LavaFlowDevice(window, (id, type) ->
                    type == ShaderType.FRAGMENT ? FRAGMENT_SOURCE : VERTEX_SOURCE);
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
            colorView = device.createTextureView(color, 0, 1);
            pipeline = pipeline();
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
            drawPending(encoder, pipeline, colorView, PASS_A, dummySlice);
            drawSecond(encoder, pipeline, colorView, PASS_B, dummySlice);
            encoder.submit();
            assertEquals(mergesBefore + 1, LavaFlowFrameStats.mergeHitsTotal(),
                    "无写入的对照：挂起的 A 应由 B 续画合并");

            // 负面对照 1：默认关闭，下一份通道已创建时写纯 uniform 必须回落拷贝并收掉挂起合并。
            long before = LavaFlowFrameStats.directWritesTotal();
            mergesBefore = LavaFlowFrameStats.mergeHitsTotal();
            beginPendingPass(encoder, pipeline, colorView, PASS_A, dummySlice);
            RenderPassBackend b = encoder.createRenderPass(descriptor(colorView, PASS_B));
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
            beginPendingPass(encoder, pipeline, colorView, PASS_A, dummySlice);
            b = encoder.createRenderPass(descriptor(colorView, PASS_B));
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
            beginPendingPass(encoder, pipeline, colorView, PASS_A, referenced.slice(0, 16));
            b = encoder.createRenderPass(descriptor(colorView, PASS_B));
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
            beginPendingPass(encoder, pipeline, colorView, PASS_A, dummySlice);
            b = encoder.createRenderPass(descriptor(colorView, PASS_B));
            encoder.writeToBuffer(mapWrite.slice(0, 16), bytes());
            assertEquals(before, LavaFlowFrameStats.directWritesTotal(),
                    "挂起合并期间 MAP_WRITE 缓冲仍不得直写");
            completeSecond(encoder, b, pipeline, dummySlice);
            encoder.submit();
            assertEquals(mergesBefore, LavaFlowFrameStats.mergeHitsTotal(),
                    "MAP_WRITE 回落拷贝后必须收掉挂起合并（负面对照）");

            device.completePending();
            dummy.close(); dummy = null;
            switchOff.close(); switchOff = null;
            untouched.close(); untouched = null;
            referenced.close(); referenced = null;
            mapWrite.close(); mapWrite = null;
            colorView.close(); colorView = null;
            color.close(); color = null;
            device.completePending();
            device.close(); device = null;

            assertTrue(context.validationMessages().isEmpty(),
                    () -> "挂起合并直写路径（含回收全程）产生了验证层告警： "
                            + context.validationMessages());
        } finally {
            if (dummy != null) dummy.close();
            if (switchOff != null) switchOff.close();
            if (untouched != null) untouched.close();
            if (referenced != null) referenced.close();
            if (mapWrite != null) mapWrite.close();
            if (colorView != null) colorView.close();
            if (color != null) color.close();
            if (device != null) {
                device.completePending();
                device.close();
            }
            if (window != NULL) glfwDestroyWindow(window);
            restore(saved);
        }
    }

    private static void beginPendingPass(LavaFlowCommandEncoder encoder, RenderPipeline pipeline,
                                         GpuTextureView colorView, String label, GpuBufferSlice uniform) {
        RenderPassBackend pass = encoder.createRenderPass(descriptor(colorView, label));
        pass.setPipeline(pipeline);
        pass.setUniform("u", uniform);
        pass.draw(3, 1, 0, 0);
        encoder.submitRenderPass();
    }

    private static void drawPending(LavaFlowCommandEncoder encoder, RenderPipeline pipeline,
                                    GpuTextureView colorView, String label, GpuBufferSlice uniform) {
        beginPendingPass(encoder, pipeline, colorView, label, uniform);
    }

    private static void drawSecond(LavaFlowCommandEncoder encoder, RenderPipeline pipeline,
                                   GpuTextureView colorView, String label, GpuBufferSlice uniform) {
        RenderPassBackend pass = encoder.createRenderPass(descriptor(colorView, label));
        completeSecond(encoder, pass, pipeline, uniform);
    }

    private static void completeSecond(LavaFlowCommandEncoder encoder, RenderPassBackend pass,
                                       RenderPipeline pipeline, GpuBufferSlice uniform) {
        pass.setPipeline(pipeline);
        pass.setUniform("u", uniform);
        pass.draw(3, 1, 0, 0);
        encoder.submitRenderPass();
    }

    private static RenderPassDescriptor descriptor(GpuTextureView colorView, String label) {
        return RenderPassDescriptor.create(() -> label)
                .withColorAttachment(colorView, Optional.of(new Vector4f(0, 0, 0, 1)))
                .withRenderArea(new RenderPass.RenderArea(0, 0, SIZE, SIZE));
    }

    private static ByteBuffer bytes() {
        return ByteBuffer.allocateDirect(16);
    }

    /** 一条不带顶点缓冲的管线：uniform 由 bind group 声明、按名字绑。 */
    private static RenderPipeline pipeline() {
        BindGroupLayout bindGroup = BindGroupLayout.builder()
                .withUniform("u", UniformType.UNIFORM_BUFFER)
                .build();
        return new RenderPipeline(
                Identifier.parse("lavaflow_pending_direct_test:pipeline"),
                VERTEX_ID,
                FRAGMENT_ID,
                ShaderDefines.EMPTY,
                List.of(bindGroup),
                new ColorTargetState[]{new ColorTargetState(Optional.empty(), GpuFormat.RGBA8_UNORM,
                        ColorTargetState.WRITE_ALL)},
                DepthStencilState.DEFAULT,
                PolygonMode.FILL,
                false,                 // cull
                new VertexFormat[16],  // the constructor array-copies exactly MAX_VERTEX_ELEMENTS
                PrimitiveTopology.TRIANGLES,
                0) {};
    }
}
