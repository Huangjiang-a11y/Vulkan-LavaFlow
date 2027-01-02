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
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
 * 多槽 uniform 副本（默认开，-Dlavaflow.slotUniformBuffers=false 关闭）的行为：每个提交槽拿独立
 * VkBuffer，在飞槽引用了旧槽副本也不再挡住新帧直写；同一帧里已经录过引用后仍回落拷贝；只写一次的
 * 静态 uniform 通过主机 shadow 在切槽时补齐内容。
 */
class SlotUniformBufferTest {

    private static final int BUFFER_SIZE = 64;

    @BeforeAll
    static void initGlfw() {
        assumeTrue(displayAvailable(), "需要显示服务器才能创建 GLFW 窗口（本地可用 xvfb-run）");
        LavaFlowTestSupport.ensureGlfw();
    }

    @Test
    void slotCopiesMakeUniformWritesDirectAndSyncStaticContentAcrossSlots() throws Exception {
        assumeTrue(displayAvailable(), "需要显示服务器才能创建 GLFW 窗口（本地可用 xvfb-run）");
        assertTrue(LavaFlowFrameStats.enabled(),
                "计数由 -Dlavaflow.frameStats=true 门控，关着时恒为 0，这条断言就没有意义了");
        Map<String, String> saved = setSwitches(Map.of(
                "lavaflow.validation", "true",
                "lavaflow.forceLegacyRenderPass", "true",
                "lavaflow.directWrites", "true",
                "lavaflow.slotUniformBuffers", "true"));
        LavaFlowDevice device = null;
        LavaFlowGpuBuffer uniform = null;
        LavaFlowGpuBuffer staticUniform = null;
        long window = NULL;
        try {
            glfwDefaultWindowHints();
            glfwWindowHint(GLFW_CLIENT_API, GLFW_NO_API);
            glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
            window = glfwCreateWindow(320, 240, "LavaFlow slot uniform test", NULL, NULL);
            assertNotEquals(NULL, window, "无法创建 GLFW 窗口");
            exposeVulkanLoaderToLwjgl();
            device = new LavaFlowDevice(window, (id, type) -> "");
            LavaFlowVulkanContext context = device.context();
            assertFalse(context.dynamicRendering(),
                    "forceLegacyRenderPass 应关掉动态渲染：本用例固定覆盖 legacy 路径");
            assumeTrue(context.validationEnabled(),
                    "lavaflow.validation 被请求了，但这一层没装上：本用例要靠它确认句柄与用法合法");
            assumeTrue(context.unifiedMemory(),
                    "多槽 uniform 副本只在统一内存设备的 host-visible 纯 uniform 缓冲上启用");
            LavaFlowCommandEncoder encoder = (LavaFlowCommandEncoder) device.createCommandEncoder();

            int uniformUsage = GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST;
            uniform = new LavaFlowGpuBuffer(device, uniformUsage, BUFFER_SIZE);
            assertTrue(uniform.slotCopies(), "纯 uniform + host-visible + 开关打开时应启用多槽副本");

            byte[] first = pattern(0x11);
            byte[] second = pattern(0x22);

            // slot0：写入并让提交记录引用它，制造“在飞槽引用了该缓冲”的场景。
            long before = LavaFlowFrameStats.directWritesTotal();
            encoder.writeToBuffer(uniform.slice(0, BUFFER_SIZE), direct(first));
            assertEquals(before + 1, LavaFlowFrameStats.directWritesTotal(), "slot0 写入应直写");
            long handleSlot0 = uniform.handle();
            encoder.noteBufferTouched(handleSlot0);
            encoder.submit();

            // slot1：句柄与 slot0 不同，所以在飞 slot0 的引用不再阻塞直写。
            long handleSlot1 = uniform.handle();
            assertNotEquals(handleSlot0, handleSlot1, "不同提交槽应使用不同的 VkBuffer 句柄");
            before = LavaFlowFrameStats.directWritesTotal();
            encoder.writeToBuffer(uniform.slice(0, BUFFER_SIZE), direct(second));
            assertEquals(before + 1, LavaFlowFrameStats.directWritesTotal(),
                    "在飞槽引用的是旧槽副本，新槽写入必须仍能直写");

            // 同一帧已经录过引用后再写同一缓冲，仍必须回落拷贝。
            encoder.noteBufferTouched(handleSlot1);
            long afterDirectHit = LavaFlowFrameStats.directWritesTotal();
            encoder.writeToBuffer(uniform.slice(0, BUFFER_SIZE), direct(first));
            assertEquals(afterDirectHit, LavaFlowFrameStats.directWritesTotal(),
                    "本帧已录过使用该缓冲的命令后，多槽缓冲也必须回落拷贝");
            encoder.submit();

            // 切到 slot2 时，shadow（最后一次写入 first）应已补进新槽的映射内存。
            assertBytesEqual(first, "切槽时主机 shadow 应同步进新槽副本", uniform);

            // 只写一次的静态 uniform：在 slot2 写、提交后切到 slot0，slot0 也必须拿到同样的字节。
            staticUniform = new LavaFlowGpuBuffer(device, uniformUsage, BUFFER_SIZE);
            assertTrue(staticUniform.slotCopies(), "第二个 pure uniform 缓冲同样启用多槽副本");
            byte[] staticBytes = pattern(0x33);
            encoder.writeToBuffer(staticUniform.slice(0, BUFFER_SIZE), direct(staticBytes));
            encoder.submit();
            assertBytesEqual(staticBytes, "只写一次的静态 uniform 必须补齐到后续槽", staticUniform);

            uniform.close();
            uniform = null;
            staticUniform.close();
            staticUniform = null;
            // 还有提交在飞；device.close() 会先让 encoder 等完各槽 fence 再回收延迟销毁的缓冲。
            device.close();
            device = null;

            assertTrue(context.validationMessages().isEmpty(),
                    () -> "多槽 uniform 副本用例产生了验证层告警： " + context.validationMessages());
        } finally {
            if (uniform != null) uniform.close();
            if (staticUniform != null) staticUniform.close();
            if (device != null) device.close();
            if (window != NULL) glfwDestroyWindow(window);
            restore(saved);
        }
    }

    /** 开关默认开；显式写 false 才关。解析必须和 LavaFlowLog.flagDefaultTrue 一致。 */
    @Test
    void slotUniformBuffersDefaultsOnAndCanBeDisabled() {
        String key = "lavaflow.slotUniformBuffers";
        String previous = System.getProperty(key);
        try {
            System.clearProperty(key);
            assertTrue(LavaFlowSync.slotUniformBuffers(), "slotUniformBuffers 默认应开启");
            System.setProperty(key, "false");
            assertFalse(LavaFlowSync.slotUniformBuffers(), "显式 false 应关闭 slotUniformBuffers");
            System.setProperty(key, "false -Dlavaflow.other=true");
            assertFalse(LavaFlowSync.slotUniformBuffers(), "拼接参数里含 false 仍应关闭");
        } finally {
            if (previous == null) System.clearProperty(key);
            else System.setProperty(key, previous);
        }
    }

    private static ByteBuffer direct(byte[] bytes) {
        ByteBuffer buffer = ByteBuffer.allocateDirect(bytes.length);
        buffer.put(bytes);
        buffer.flip();
        return buffer;
    }

    private static byte[] pattern(int seed) {
        byte[] bytes = new byte[BUFFER_SIZE];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) (seed + i);
        return bytes;
    }

    private static void assertBytesEqual(byte[] expected, String message, LavaFlowGpuBuffer buffer) {
        ByteBuffer actual = buffer.mappedView(0, expected.length);
        assertNotNull(actual, message + "（当前槽映射未建立）");
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], actual.get(i), message + " 第 " + i + " 字节不符");
        }
    }
}
