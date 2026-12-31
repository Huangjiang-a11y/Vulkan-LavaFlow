package dev.lavaflow.minecraft.vulkan;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.systems.CommandEncoderBackend;
import com.mojang.blaze3d.textures.GpuTexture;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.function.BiConsumer;

import static dev.lavaflow.minecraft.vulkan.LavaFlowTestSupport.displayAvailable;
import static dev.lavaflow.minecraft.vulkan.LavaFlowTestSupport.exposeVulkanLoaderToLwjgl;
import static dev.lavaflow.minecraft.vulkan.LavaFlowTestSupport.restore;
import static dev.lavaflow.minecraft.vulkan.LavaFlowTestSupport.setSwitches;
import static org.junit.jupiter.api.Assertions.assertEquals;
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
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_GENERAL;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;

/**
 * {@code clearGen=true} clears and copies in place in GENERAL, but that still needs same-layout barriers.
 *
 * <p>Skipping the GENERAL -> TRANSFER_DST/SRC -> GENERAL round trip also skipped the dependency those
 * transitions carried: earlier render-pass writes could race with the clear or readback. The fast path is
 * only allowed to drop the layout change, not the ordering. Each in-place operation must therefore emit a
 * barrier before and after the transfer, while an image not in GENERAL must keep taking the old path.
 */
class LavaFlowClearGenBarrierTest {

    private static final int SIZE = 64;

    @Test
    void clearColorInGeneralKeepsLayoutWithSameLayoutBarrier() throws Exception {
        withDevice("clearColor general", (device, encoder) -> {
            LavaFlowGpuTexture texture = new LavaFlowGpuTexture(device,
                    GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_TEXTURE_BINDING,
                    "clearGen color", GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
            try {
                LavaFlowCommandEncoder lava = (LavaFlowCommandEncoder) encoder;
                lava.transition(texture, VK_IMAGE_LAYOUT_GENERAL);
                lava.flushPendingBarriersOut();
                assertEquals(VK_IMAGE_LAYOUT_GENERAL, texture.layout(), "测试前置布局没有落定");

                long genGenBefore = LavaFlowFrameStats.transitionPairTotal(
                        VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL);
                long toTransferBefore = LavaFlowFrameStats.transitionPairTotal(
                        VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
                long imageBefore = LavaFlowFrameStats.imageBarriersTotal();

                encoder.clearColorTexture(texture, new Vector4f(0f, 0f, 0f, 1f));

                assertEquals(2, LavaFlowFrameStats.transitionPairTotal(
                                VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL) - genGenBefore,
                        "GENERAL 原地清屏前后各需要一条同布局依赖屏障（写前同步 + 写后交接）");
                assertEquals(0, LavaFlowFrameStats.transitionPairTotal(
                                VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL) - toTransferBefore,
                        "keepLayout 路径不应再转去 TRANSFER_DST");
                assertEquals(2, LavaFlowFrameStats.imageBarriersTotal() - imageBefore,
                        "两条同布局依赖屏障必须真的录进命令流");
                assertEquals(VK_IMAGE_LAYOUT_GENERAL, texture.layout(), "清屏后应保持 GENERAL");
            } finally {
                texture.close();
            }
        });
    }

    @Test
    void clearColorOutsideGeneralStillUsesTransferDst() throws Exception {
        withDevice("clearColor negative", (device, encoder) -> {
            LavaFlowGpuTexture texture = new LavaFlowGpuTexture(device,
                    GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_TEXTURE_BINDING,
                    "clearGen negative color", GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
            try {
                LavaFlowCommandEncoder lava = (LavaFlowCommandEncoder) encoder;
                lava.transition(texture, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                lava.flushPendingBarriersOut();
                assertEquals(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, texture.layout(), "测试前置布局没有落定");

                long toTransferBefore = LavaFlowFrameStats.transitionPairTotal(
                        VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
                long fromTransferBefore = LavaFlowFrameStats.transitionPairTotal(
                        VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, LavaFlowVk.sampledLayout());
                long genGenBefore = LavaFlowFrameStats.transitionPairTotal(
                        VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL);

                encoder.clearColorTexture(texture, new Vector4f(0f, 0f, 0f, 1f));
                lava.flushPendingBarriersOut();

                assertEquals(1, LavaFlowFrameStats.transitionPairTotal(
                                VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                                VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL) - toTransferBefore,
                        "不在 GENERAL 的图必须继续走 TRANSFER_DST 的旧路径");
                assertEquals(1, LavaFlowFrameStats.transitionPairTotal(
                                VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, LavaFlowVk.sampledLayout()) - fromTransferBefore,
                        "旧路径清完仍要转回采样布局");
                assertEquals(0, LavaFlowFrameStats.transitionPairTotal(
                                VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL) - genGenBefore,
                        "负面对照：旧路径不应出现 GENERAL 同布局屏障");
            } finally {
                texture.close();
            }
        });
    }

    @Test
    void clearDepthInGeneralKeepsLayoutWithSameLayoutBarrier() throws Exception {
        withDevice("clearDepth general", (device, encoder) -> {
            LavaFlowGpuTexture texture = new LavaFlowGpuTexture(device,
                    GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING
                            | GpuTexture.USAGE_COPY_DST,
                    "clearGen depth", GpuFormat.D32_FLOAT, SIZE, SIZE, 1, 1);
            try {
                LavaFlowCommandEncoder lava = (LavaFlowCommandEncoder) encoder;
                lava.transition(texture, VK_IMAGE_LAYOUT_GENERAL);
                lava.flushPendingBarriersOut();
                assertEquals(VK_IMAGE_LAYOUT_GENERAL, texture.layout(), "测试前置布局没有落定");

                long genGenBefore = LavaFlowFrameStats.transitionPairTotal(
                        VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL);
                long toTransferBefore = LavaFlowFrameStats.transitionPairTotal(
                        VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
                long imageBefore = LavaFlowFrameStats.imageBarriersTotal();

                lava.clearDepthImmediate(texture, 0.0);

                assertEquals(2, LavaFlowFrameStats.transitionPairTotal(
                                VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL) - genGenBefore,
                        "GENERAL 原地清深度前后各需要一条同布局依赖屏障");
                assertEquals(0, LavaFlowFrameStats.transitionPairTotal(
                                VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL) - toTransferBefore,
                        "keepLayout 深度清屏不应再转去 TRANSFER_DST");
                assertEquals(2, LavaFlowFrameStats.imageBarriersTotal() - imageBefore,
                        "两条同布局依赖屏障必须真的录进命令流");
                assertEquals(VK_IMAGE_LAYOUT_GENERAL, texture.layout(), "清屏后应保持 GENERAL");
            } finally {
                texture.close();
            }
        });
    }

    @Test
    void copyTextureToBufferInGeneralKeepsLayoutWithSameLayoutBarrier() throws Exception {
        withDevice("copyTextureToBuffer general", (device, encoder) -> {
            LavaFlowGpuTexture texture = new LavaFlowGpuTexture(device,
                    GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_TEXTURE_BINDING,
                    "clearGen readback", GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
            LavaFlowGpuBuffer buffer = new LavaFlowGpuBuffer(device,
                    GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_COPY_DST,
                    SIZE * SIZE * 4L);
            try {
                LavaFlowCommandEncoder lava = (LavaFlowCommandEncoder) encoder;
                lava.transition(texture, VK_IMAGE_LAYOUT_GENERAL);
                lava.flushPendingBarriersOut();
                assertEquals(VK_IMAGE_LAYOUT_GENERAL, texture.layout(), "测试前置布局没有落定");

                long genGenBefore = LavaFlowFrameStats.transitionPairTotal(
                        VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL);
                long toTransferBefore = LavaFlowFrameStats.transitionPairTotal(
                        VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
                long imageBefore = LavaFlowFrameStats.imageBarriersTotal();

                encoder.copyTextureToBuffer(texture, buffer, 0, null, 0, 0, 0, SIZE, SIZE);

                assertEquals(2, LavaFlowFrameStats.transitionPairTotal(
                                VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL) - genGenBefore,
                        "GENERAL 原地回读前后各需要一条同布局依赖屏障");
                assertEquals(0, LavaFlowFrameStats.transitionPairTotal(
                                VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL) - toTransferBefore,
                        "keepLayout 回读不应再转去 TRANSFER_SRC");
                assertEquals(2, LavaFlowFrameStats.imageBarriersTotal() - imageBefore,
                        "两条同布局依赖屏障必须真的录进命令流");
                assertEquals(VK_IMAGE_LAYOUT_GENERAL, texture.layout(), "回读后应保持 GENERAL");
            } finally {
                buffer.close();
                texture.close();
            }
        });
    }

    private static void withDevice(String label, BiConsumer<LavaFlowDevice, CommandEncoderBackend> body)
            throws Exception {
        assumeTrue(displayAvailable(), "需要显示服务器才能创建 GLFW 窗口（本地可用 xvfb-run）");
        assertTrue(LavaFlowFrameStats.enabled(), "计数由 -Dlavaflow.frameStats=true 门控，关着时断言恒为 0");
        assertTrue(LavaFlowVk.clearGen(), "正面对照需要默认的 clearGen=true 才会走 keepLayout 路径");
        LavaFlowTestSupport.ensureGlfw();
        Map<String, String> saved = setSwitches(Map.of("lavaflow.validation", "true"));
        long window = NULL;
        LavaFlowDevice device = null;
        try {
            glfwDefaultWindowHints();
            glfwWindowHint(GLFW_CLIENT_API, GLFW_NO_API);
            glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
            window = glfwCreateWindow(320, 240, "LavaFlow clearGen barrier test", NULL, NULL);
            assertNotEquals(NULL, window, "无法创建 GLFW 窗口");
            exposeVulkanLoaderToLwjgl();
            device = new LavaFlowDevice(window, (id, type) -> "");
            LavaFlowVulkanContext context = device.context();
            assertTrue(context.validationEnabled(), "lavaflow.validation 未生效，验证层断言没有意义");
            CommandEncoderBackend encoder = device.createCommandEncoder();
            body.accept(device, encoder);
            device.completePending();
            device.close();
            device = null;
            assertTrue(context.validationMessages().isEmpty(),
                    () -> label + " 用例产生了验证层告警：" + context.validationMessages());
        } finally {
            if (device != null) {
                device.completePending();
                device.close();
            }
            if (window != NULL) glfwDestroyWindow(window);
            restore(saved);
        }
    }
}