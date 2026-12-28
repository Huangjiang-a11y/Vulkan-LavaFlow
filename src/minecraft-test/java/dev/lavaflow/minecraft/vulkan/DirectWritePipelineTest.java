package dev.lavaflow.minecraft.vulkan;

import com.mojang.blaze3d.buffers.GpuBuffer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.Map;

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
 * 三槽流水下的直写判定：在飞槽只在本提交真的引用过这块缓冲时才挡路；本帧已录过使用它的
 * 命令时仍必须回落拷贝；引用它的槽 fence 完成后要能当场回收并恢复直写。
 */
class DirectWritePipelineTest {

    private static final int BUFFER_SIZE = 64;

    @BeforeAll
    static void initGlfw() {
        assumeTrue(displayAvailable(), "需要显示服务器才能创建 GLFW 窗口（本地可用 xvfb-run）");
        LavaFlowTestSupport.ensureGlfw();
    }

    @Test
    void inFlightSlotsOnlyBlockDirectWriteWhenTheyUsedTheBuffer() throws Exception {
        assumeTrue(displayAvailable(), "需要显示服务器才能创建 GLFW 窗口（本地可用 xvfb-run）");
        assertTrue(LavaFlowFrameStats.enabled(),
                "计数由 -Dlavaflow.frameStats=true 门控，关着时恒为 0，这条断言就没有意义了；"
                        + "属性只能设在 minecraftTest 任务上（见 build.gradle.kts）");
        Map<String, String> saved = setSwitches(Map.of(
                "lavaflow.validation", "true",
                "lavaflow.forceLegacyRenderPass", "true",
                "lavaflow.directWrites", "true"));
        LavaFlowDevice device = null;
        LavaFlowGpuBuffer uniform = null;
        long window = NULL;
        try {
            glfwDefaultWindowHints();
            glfwWindowHint(GLFW_CLIENT_API, GLFW_NO_API);
            glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
            window = glfwCreateWindow(320, 240, "LavaFlow direct write test", NULL, NULL);
            assertNotEquals(NULL, window, "无法创建 GLFW 窗口");
            exposeVulkanLoaderToLwjgl();
            device = new LavaFlowDevice(window, (id, type) -> "");
            LavaFlowVulkanContext context = device.context();
            assertFalse(context.dynamicRendering(),
                    "forceLegacyRenderPass 应关掉动态渲染：本用例固定覆盖 legacy 路径");
            assumeTrue(context.validationEnabled(),
                    "lavaflow.validation 被请求了，但这一层没装上：本用例的回收断言要靠它");
            assumeTrue(context.unifiedMemory(),
                    "uniform 直写只在统一内存设备上分配 host-visible 缓冲，非 UMA 设备本来就该走拷贝");
            LavaFlowCommandEncoder encoder = (LavaFlowCommandEncoder) device.createCommandEncoder();
            uniform = new LavaFlowGpuBuffer(device,
                    GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, BUFFER_SIZE);
            ByteBuffer data = ByteBuffer.allocateDirect(BUFFER_SIZE);

            // 第 0 帧：没有在飞提交，直写命中；提交时本帧没有把缓冲用于任何命令。
            long before = LavaFlowFrameStats.directWritesTotal();
            encoder.writeToBuffer(uniform.slice(0, BUFFER_SIZE), data);
            assertEquals(before + 1, LavaFlowFrameStats.directWritesTotal(),
                    "没有在飞提交时 uniform 写入必须走直写");
            encoder.submit();

            // 第 1 帧：slot0 在飞但没碰过这块缓冲，直写仍应命中。旧判定要求所有槽不在飞，
            // 这里会落到拷贝路径。
            before = LavaFlowFrameStats.directWritesTotal();
            encoder.writeToBuffer(uniform.slice(0, BUFFER_SIZE), data);
            assertEquals(before + 1, LavaFlowFrameStats.directWritesTotal(),
                    "在飞槽没引用过这块缓冲时不能阻塞直写（旧判定在这里恒为 false）");

            // 负面对照：本帧已经录过使用该缓冲的命令，再写同一缓冲必须回落拷贝。
            encoder.noteBufferTouched(uniform.handle());
            before = LavaFlowFrameStats.directWritesTotal();
            encoder.writeToBuffer(uniform.slice(0, BUFFER_SIZE), data);
            assertEquals(before, LavaFlowFrameStats.directWritesTotal(),
                    "本帧已录过使用该缓冲的命令后，直写必须回落拷贝，不能覆盖更早命令看到的数据");
            encoder.submit();

            // 现在 slot1 在飞且提交里引用了这块缓冲。等它的 fence signaled 后，直写应自动恢复：
            // 每帧先试一笔直写，未命中就提交这一帧的拷贝并重试，直到该在飞槽被回收。
            boolean directAgain = false;
            for (int attempt = 0; attempt < 2000 && !directAgain; attempt++) {
                before = LavaFlowFrameStats.directWritesTotal();
                encoder.writeToBuffer(uniform.slice(0, BUFFER_SIZE), data);
                directAgain = LavaFlowFrameStats.directWritesTotal() > before;
                if (!directAgain) {
                    encoder.submit();
                    Thread.sleep(1);
                }
            }
            assertTrue(directAgain,
                    "引用该缓冲的在飞槽 fence 完成后必须被回收并恢复直写，不能永远卡在拷贝路径");
            encoder.submit();

            uniform.close();
            uniform = null;
            device.completePending();
            device.close();
            device = null;

            assertTrue(context.validationMessages().isEmpty(),
                    () -> "直写流水判定用例（含回收全程）产生了验证层告警： "
                            + context.validationMessages());
        } finally {
            if (uniform != null) uniform.close();
            if (device != null) {
                device.completePending();
                device.close();
            }
            if (window != NULL) glfwDestroyWindow(window);
            restore(saved);
        }
    }
}
