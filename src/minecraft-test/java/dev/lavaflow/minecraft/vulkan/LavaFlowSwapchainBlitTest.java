package dev.lavaflow.minecraft.vulkan;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.systems.CommandEncoderBackend;
import com.mojang.blaze3d.systems.GpuSurface;
import com.mojang.blaze3d.systems.GpuSurfaceBackend;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;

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
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;

/**
 * The present blit takes the fast path only when the source image is already in GENERAL.
 *
 * <p>Main/Color stays in GENERAL for the whole frame, so transitioning it to TRANSFER_SRC before the
 * blit and back to GENERAL before the next pass was two layout transitions per frame for nothing.
 * vkCmdBlitImage accepts GENERAL as its source layout; keeping the image there still needs one
 * same-layout image barrier to order the prior render-pass writes before the transfer read, which is
 * asserted here so the layout change cannot silently drop the dependency.
 */
class LavaFlowSwapchainBlitTest {

    private static final int SIZE = 64;

    @BeforeAll
    static void initGlfw() {
        assumeTrue(displayAvailable(), "需要显示服务器才能创建 GLFW 窗口（本地可用 xvfb-run）");
        LavaFlowTestSupport.ensureGlfw();
    }

    @Test
    void sourceAlreadyInGeneralBlitsWithoutTransferSrcTransition() throws Exception {
        assertBlitFrom(VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL);
    }

    @Test
    void nonGeneralSourceStillTransitionsThroughTransferSrc() throws Exception {
        // Negative control: when the source is not in GENERAL, the old TRANSFER_SRC path must stay in use.
        assertBlitFrom(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
    }

    private static void assertBlitFrom(int initialLayout, int expectedLayoutAfterBlit) throws Exception {
        assumeTrue(displayAvailable(), "需要显示服务器才能创建 GLFW 窗口（本地可用 xvfb-run）");
        assertTrue(LavaFlowFrameStats.enabled(), "计数由 -Dlavaflow.frameStats=true 门控，关着时断言恒为 0");
        Map<String, String> saved = setSwitches(Map.of("lavaflow.validation", "true"));
        long window = NULL;
        LavaFlowDevice device = null;
        GpuSurfaceBackend surface = null;
        LavaFlowGpuTexture source = null;
        GpuTextureView view = null;
        try {
            glfwDefaultWindowHints();
            glfwWindowHint(GLFW_CLIENT_API, GLFW_NO_API);
            glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
            window = glfwCreateWindow(320, 240, "LavaFlow swapchain blit test", NULL, NULL);
            assertNotEquals(NULL, window, "无法创建 GLFW 窗口");
            exposeVulkanLoaderToLwjgl();
            device = new LavaFlowDevice(window, (id, type) -> "");
            surface = device.createSurface(window);
            surface.configure(new GpuSurface.Configuration(320, 240, GpuSurface.PresentMode.FIFO));
            LavaFlowVulkanContext context = device.context();
            assertTrue(context.validationEnabled(), "lavaflow.validation 未生效，验证层缺席时下面的断言没有意义");

            source = new LavaFlowGpuTexture(device,
                    GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_TEXTURE_BINDING,
                    "swapchain blit source", GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
            view = device.createTextureView(source, 0, 1);
            LavaFlowCommandEncoder encoder = (LavaFlowCommandEncoder) device.createCommandEncoder();
            encoder.transition(source, initialLayout);
            encoder.flushPendingBarriersOut();
            assertEquals(initialLayout, source.layout(), "测试前置布局没有落定");

            long imageBarriersBefore = LavaFlowFrameStats.imageBarriersTotal();
            surface.acquireNextTexture();
            surface.blitFromTexture(encoder, view);
            encoder.submit();
            surface.present();

            assertEquals(1, LavaFlowFrameStats.imageBarriersTotal() - imageBarriersBefore,
                    "blit 之前必须恰好发一条图片屏障来建立写后读依赖；"
                            + "少了它就会在渲染通道写与传输读之间留下竞态");
            assertEquals(expectedLayoutAfterBlit, source.layout(),
                    initialLayout == VK_IMAGE_LAYOUT_GENERAL
                            ? "源图已在 GENERAL 时 blit 不应再把它转去 TRANSFER_SRC"
                            : "源图不在 GENERAL 时必须仍走 TRANSFER_SRC 的旧路径");

            device.completePending();
            assertEquals(0, context.validationMessages().size(),
                    () -> "交换链 blit 用例产生了验证层告警：" + context.validationMessages());
        } finally {
            if (view != null) view.close();
            if (source != null) source.close();
            if (surface != null) surface.close();
            if (device != null) device.close();
            if (window != NULL) glfwDestroyWindow(window);
            restore(saved);
        }
    }
}
