package dev.lavaflow.minecraft.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import org.junit.jupiter.api.Test;
import org.lwjgl.glfw.GLFWErrorCallback;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.system.MemoryUtil.NULL;

/**
 * 真的把 Minecraft 侧的上下文起一遍。
 *
 * <p>其余 minecraft-test 用例都只覆盖纯逻辑（位标志映射、SPIR-V 版本字、descriptor cache），
 * 没有一个会走 {@code createInstance → createSurface → selectDevice → createDevice}。而这条路上
 * 出过两次只有真机才能发现的问题：SDL 库未加载导致呈现查询对每个队列族都返回 false（于是每个
 * 设备都被拒，报错却指向"没有图形+呈现队列族"，与真因无关），以及能力标志选择得不对。
 *
 * <p>测试因此刻意用 {@code lavaflow.baselineDevice} 起上下文——它把五项可选能力一并置为不可用，
 * 正是 ARM64 Android 设备上报的画像，也就是移动端回退路径的入口。
 *
 * <p>需要显示服务器与可用 Vulkan 设备：无 {@code DISPLAY} 时跳过（本地可用 {@code xvfb-run}）。
 * CI 会断言这个用例确实执行了、而不是被跳过。
 */
class LavaFlowVulkanContextTest {

    @Test
    void startsOnADeviceWithNothingButSwapchain() throws IOException {
        assumeTrue(displayAvailable(), "需要显示服务器才能创建窗口（本地可用 xvfb-run）");

        long window = NULL;
        Map<String, String> saved = setSwitches(Map.of(
                "lavaflow.baselineDevice", "true",
                // 与 baselineDevice 的默认行为一致的显式声明，便于失败时定位是哪一项。
                "java.awt.headless", "false"));
        try {
            LavaFlowTestSupport.ensureGlfw();
            exposeVulkanLoaderToLwjgl();
            glfwDefaultWindowHints();
            glfwWindowHint(GLFW_CLIENT_API, GLFW_NO_API);
            glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
            window = glfwCreateWindow(320, 240, "LavaFlow context test", NULL, NULL);
            assertNotEquals(NULL, window, "无法创建 GLFW 窗口");

            try (LavaFlowVulkanContext context = new LavaFlowVulkanContext(window)) {
                assertNotNull(context.deviceName(), "上下文起来了，但没记录设备名");

                // baselineDevice 的语义：给出五项能力俱不可用的设备画像。
                assertFalse(context.pushDescriptors(), "baselineDevice 应关闭 push descriptors");
                assertFalse(context.dynamicRendering(), "baselineDevice 应关闭 dynamic rendering");
                assertFalse(context.multiDrawIndirect(), "baselineDevice 应关闭 multi-draw indirect");
                assertFalse(context.fillModeNonSolid(), "baselineDevice 应关闭非 solid 填充模式");
                assertFalse(context.vertexAttributeDivisor(), "baselineDevice 应关闭顶点属性除数");
                assertTrue(context.featureLevel() >= VK_MAKE_VERSION(1, 1, 0),
                        "CI 的 loader/设备应至少支持 Vulkan 1.1；1.0 由 forceVulkanVersion=1.0 用例覆盖");
                assertTrue(context.maxSpirvVersion() >= 0x00010300,
                        "Vulkan 1.1+ 设备至少接受 SPIR-V 1.3");
                String info = LavaFlowDevice.driverInfo(context);
                assertTrue(info.startsWith(VK_VERSION_MAJOR(context.instanceApiVersion()) + "."
                        + VK_VERSION_MINOR(context.instanceApiVersion()) + " (device "),
                        "driverInfo 应上报真实实例版本而不是写死 1.1：" + info);

                // 内存堆与类型只读一次并缓存。缓存没填上时，堆大小会是 0、类型查找会抛——所以这两条
                // 断言覆盖的是"表真的读到了"，而不只是"方法没崩"。
                assertNotEquals(0L, context.largestDeviceLocalHeapSize(),
                        "缓存里应有设备本地堆的大小");
                assertNotEquals(-1, context.findMemoryType(0xFFFF, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT),
                        "缓存里应能找到主机可见的内存类型");

                VkPhysicalDeviceProperties properties = context.properties();
                assertNotNull(properties, "上下文未暴露物理设备属性");
                assertEquals(properties.deviceNameString(), context.deviceName(),
                        "deviceName 应与物理设备属性一致");
            }
        } finally {
            if (window != NULL) {
                glfwDestroyWindow(window);
            }
            restore(saved);
        }
    }

    @Test
    void reportedFeaturesMatchActualDeviceCapabilities() throws IOException {
        assumeTrue(displayAvailable(), "需要显示服务器才能创建窗口（本地可用 xvfb-run）");
        long window = NULL;
        Map<String, String> saved = setSwitches(Map.of(
                "lavaflow.baselineDevice", "true",
                "java.awt.headless", "false"));
        try {
            LavaFlowTestSupport.ensureGlfw();
            exposeVulkanLoaderToLwjgl();
            glfwDefaultWindowHints();
            glfwWindowHint(GLFW_CLIENT_API, GLFW_NO_API);
            glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
            window = glfwCreateWindow(320, 240, "LavaFlow feature report test", NULL, NULL);
            assertNotEquals(NULL, window, "无法创建 GLFW 窗口");

            // 负面对照：baselineDevice 关掉 multiDrawIndirect 时，报给 Blaze3D 的不能还是写死的 true。
            LavaFlowDevice baseline = new LavaFlowDevice(window, (id, type) -> null);
            try {
                LavaFlowVulkanContext context = baseline.context();
                com.mojang.blaze3d.systems.DeviceFeatures features = baseline.getDeviceInfo().features();
                assertFalse(context.multiDrawIndirect(), "baselineDevice 应关闭 multi-draw indirect");
                assertFalse(features.multiDrawIndirect(),
                        "设备没开 multiDrawIndirect 时不能向 Blaze3D 谎报 multiDrawIndirect=true");
                assertTrue(features.drawIndirect(), "drawIndirect 是 Vulkan 1.0 核心能力，不能报 false");
                assertEquals(context.drawIndirectFirstInstance(), features.nonZeroFirstInstance(),
                        "nonZeroFirstInstance 应照设备真值上报");
            } finally {
                baseline.close();
            }

            // 正面对照：恢复真实能力后，上报值仍跟设备上下文一致。
            System.clearProperty("lavaflow.baselineDevice");
            LavaFlowDevice device = new LavaFlowDevice(window, (id, type) -> null);
            try {
                LavaFlowVulkanContext context = device.context();
                com.mojang.blaze3d.systems.DeviceFeatures features = device.getDeviceInfo().features();
                assertEquals(context.multiDrawIndirect(), features.multiDrawIndirect(),
                        "multiDrawIndirect 应照设备真值上报");
                assertTrue(features.drawIndirect(), "drawIndirect 是 Vulkan 1.0 核心能力，不能报 false");
                assertEquals(context.drawIndirectFirstInstance(), features.nonZeroFirstInstance(),
                        "nonZeroFirstInstance 应照设备真值上报");
            } finally {
                device.close();
            }
        } finally {
            if (window != NULL) glfwDestroyWindow(window);
            restore(saved);
        }
    }

    @Test
    void emulatedMultiDrawIndirectReportsTrueOnlyWithoutNativeCapability() throws IOException {
        assumeTrue(displayAvailable(), "需要显示服务器才能创建窗口（本地可用 xvfb-run）");
        long window = NULL;
        Map<String, String> saved = setSwitches(Map.of(
                "lavaflow.baselineDevice", "true",
                "lavaflow.emulateMultiDrawIndirect", "false",
                "lavaflow.forceNoMultiDrawIndirect", "false",
                "java.awt.headless", "false"));
        try {
            LavaFlowTestSupport.ensureGlfw();
            exposeVulkanLoaderToLwjgl();
            glfwDefaultWindowHints();
            glfwWindowHint(GLFW_CLIENT_API, GLFW_NO_API);
            glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
            window = glfwCreateWindow(320, 240, "LavaFlow emulated multi-draw test", NULL, NULL);
            assertNotEquals(NULL, window, "无法创建 GLFW 窗口");

            // 负面对照一：开关关闭时不模拟，仍然照实报 false。
            LavaFlowDevice defaultDevice = new LavaFlowDevice(window, (id, type) -> null);
            try {
                LavaFlowVulkanContext context = defaultDevice.context();
                com.mojang.blaze3d.systems.DeviceFeatures features =
                        defaultDevice.getDeviceInfo().features();
                assertFalse(context.emulatedMultiDrawIndirect(), "默认不应开启 multiDrawIndirect 模拟");
                assertFalse(context.reportedMultiDrawIndirect(), "默认上报值应等于原生能力（false）");
                assertFalse(features.multiDrawIndirect(), "默认应照设备能力报 false");
            } finally {
                defaultDevice.close();
            }

            // 正面对照：无原生能力 + 模拟开启 -> 上报 true，但内部原生位仍为 false。
            System.setProperty("lavaflow.emulateMultiDrawIndirect", "true");
            LavaFlowDevice emulatedDevice = new LavaFlowDevice(window, (id, type) -> null);
            try {
                LavaFlowVulkanContext context = emulatedDevice.context();
                com.mojang.blaze3d.systems.DeviceFeatures features =
                        emulatedDevice.getDeviceInfo().features();
                assertFalse(context.multiDrawIndirect(), "模拟不能把设备原生能力位装成 true");
                assertTrue(context.emulatedMultiDrawIndirect(), "无原生能力时模拟应开启");
                assertTrue(context.reportedMultiDrawIndirect(), "模拟后上报值应为 true");
                assertTrue(features.multiDrawIndirect(), "模拟开启后应上报 multiDrawIndirect=true");
            } finally {
                emulatedDevice.close();
            }

            // 负面对照二：forceNoMultiDrawIndirect 显式关闭优先于模拟。
            System.setProperty("lavaflow.forceNoMultiDrawIndirect", "true");
            LavaFlowDevice forcedOff = new LavaFlowDevice(window, (id, type) -> null);
            try {
                LavaFlowVulkanContext context = forcedOff.context();
                com.mojang.blaze3d.systems.DeviceFeatures features =
                        forcedOff.getDeviceInfo().features();
                assertFalse(context.emulatedMultiDrawIndirect(), "forceNoMultiDrawIndirect 应压过模拟");
                assertFalse(features.multiDrawIndirect(), "强制关闭时仍应上报 false");
            } finally {
                forcedOff.close();
            }

            // 原生可用时直接走原路径，模拟开关不改变上报值。
            System.setProperty("lavaflow.baselineDevice", "false");
            System.setProperty("lavaflow.forceNoMultiDrawIndirect", "false");
            LavaFlowDevice nativeDevice = new LavaFlowDevice(window, (id, type) -> null);
            try {
                LavaFlowVulkanContext context = nativeDevice.context();
                com.mojang.blaze3d.systems.DeviceFeatures features =
                        nativeDevice.getDeviceInfo().features();
                if (context.multiDrawIndirect()) {
                    assertFalse(context.emulatedMultiDrawIndirect(), "原生可用时不应启用模拟");
                } else {
                    assertTrue(context.emulatedMultiDrawIndirect(), "无原生能力时模拟应生效");
                }
                assertEquals(context.reportedMultiDrawIndirect(), features.multiDrawIndirect(),
                        "上报值必须等于原生能力或模拟结果");
            } finally {
                nativeDevice.close();
            }
        } finally {
            if (window != NULL) glfwDestroyWindow(window);
            restore(saved);
        }
    }

    @Test
    void pipelineCacheTracksGenerationsAcrossSaveRetryAndSuccess() throws IOException {
        LavaFlowVulkanContext.PipelineCacheState state = new LavaFlowVulkanContext.PipelineCacheState();
        assertFalse(state.needsSave(), "刚载入的缓存没有新管线，不该写盘");
        assertEquals(-1, state.beginSave(), "干净缓存不应开始写盘");
        long first = state.markDirty();
        assertTrue(first > 0, "创建管线成功后代计数必须前进");
        assertTrue(state.needsSave(), "即使字节数不变，新管线也算脏");
        assertEquals(first, state.beginSave(), "写盘必须锁定当前代");
        assertFalse(state.needsSave(), "同一个代已排队写盘时不该重复排队");
        state.saveFailed(first);
        assertTrue(state.needsSave(), "写盘失败后必须保留脏标记，供下次重试");
        long retry = state.beginSave();
        assertEquals(first, retry, "重试写的是同一个未存盘的代");
        state.saveSucceeded(retry);
        assertFalse(state.needsSave(), "写盘成功后该代不再脏");
        assertFalse(state.hasUnsavedWork(), "写盘成功后退出不应再写一遍");
        long second = state.markDirty();
        assertTrue(second > retry, "下一次新管线必须产生新代");
        assertTrue(state.needsSave(), "新代必须重新写盘");

        Path dir = Files.createTempDirectory("lavaflow-pipeline-cache-test");
        try {
            Path target = dir.resolve("cache.bin");
            Files.write(target, new byte[]{9, 9, 9});
            LavaFlowVulkanContext.writePipelineCacheFile(target, new byte[]{1, 2, 3, 4});
            assertArrayEquals(new byte[]{1, 2, 3, 4}, Files.readAllBytes(target),
                    "原子写必须完整替换旧缓存");
            try (var entries = Files.list(dir)) {
                assertEquals(List.of(target), entries.toList(), "写完不应留下临时文件");
            }
        } finally {
            try (var entries = Files.list(dir)) {
                for (Path entry : entries.toList()) Files.deleteIfExists(entry);
            }
            Files.deleteIfExists(dir);
        }
    }

    @Test
    void startsOnAForcedVulkan10Instance() throws IOException {
        assumeTrue(displayAvailable(), "需要显示服务器才能创建窗口（本地可用 xvfb-run）");

        long window = NULL;
        Map<String, String> saved = setSwitches(Map.of(
                "lavaflow.forceVulkanVersion", "1.0",
                "java.awt.headless", "false"));
        try {
            LavaFlowTestSupport.ensureGlfw();
            exposeVulkanLoaderToLwjgl();
            glfwDefaultWindowHints();
            glfwWindowHint(GLFW_CLIENT_API, GLFW_NO_API);
            glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
            window = glfwCreateWindow(320, 240, "LavaFlow vk1.0 context test", NULL, NULL);
            assertNotEquals(NULL, window, "无法创建 GLFW 窗口");

            try (LavaFlowVulkanContext context = new LavaFlowVulkanContext(window)) {
                assertEquals(VK_MAKE_VERSION(1, 0, 0), context.instanceApiVersion(),
                        "forceVulkanVersion=1.0 应把实例钉在 1.0");
                assertEquals(VK_MAKE_VERSION(1, 0, 0), context.featureLevel(),
                        "1.0 实例的有效版本级也必须是 1.0");
                assertFalse(context.core13(), "1.0 实例不能调用核心 1.3 入口");
                assertFalse(context.synchronization2Core(), "1.0 实例不能启用核心 synchronization2");
                assertEquals(0x00010000, context.maxSpirvVersion(),
                        "Vulkan 1.0 设备只接受 SPIR-V 1.0 模块");
                assertTrue(LavaFlowDevice.driverInfo(context).startsWith("1.0 (device "),
                        "driverInfo 必须按实际实例版本上报 1.0：" + LavaFlowDevice.driverInfo(context));
                assertTrue(context.maxMemoryAllocationSize() > 0,
                        "没有 maintenance3 查询路径时也必须回退到堆大小而不是 0");
                if (context.dynamicRendering()) {
                    assertTrue(context.enabledExtensions().contains("VK_KHR_dynamic_rendering"),
                            "1.0 上启用动态渲染必须真的存在该扩展");
                    assertFalse(context.dynamicRenderingCore(),
                            "1.0 实例上的动态渲染只能走扩展路径");
                }
            }
        } finally {
            if (window != NULL) {
                glfwDestroyWindow(window);
            }
            restore(saved);
        }
    }

    @Test
    void startsOnForcedVulkan10WithMinimalExtensions() throws IOException {
        assumeTrue(displayAvailable(), "需要显示服务器才能创建窗口（本地可用 xvfb-run）");

        long window = NULL;
        Map<String, String> saved = setSwitches(Map.of(
                "lavaflow.forceVulkanVersion", "1.0",
                "lavaflow.minimalExtensions", "true",
                "java.awt.headless", "false"));
        try {
            LavaFlowTestSupport.ensureGlfw();
            exposeVulkanLoaderToLwjgl();
            glfwDefaultWindowHints();
            glfwWindowHint(GLFW_CLIENT_API, GLFW_NO_API);
            glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
            window = glfwCreateWindow(320, 240, "LavaFlow vk1.0 minimal context test", NULL, NULL);
            assertNotEquals(NULL, window, "无法创建 GLFW 窗口");

            try (LavaFlowVulkanContext context = new LavaFlowVulkanContext(window)) {
                assertEquals(VK_MAKE_VERSION(1, 0, 0), context.instanceApiVersion(),
                        "forceVulkanVersion=1.0 应把实例钉在 1.0");
                assertEquals(VK_MAKE_VERSION(1, 0, 0), context.featureLevel(),
                        "1.0 实例的有效版本级也必须是 1.0");
                assertFalse(context.pushDescriptors(), "minimalExtensions 不应启用 push descriptor 扩展");
                assertFalse(context.dynamicRendering(), "minimalExtensions 不应启用 dynamic rendering 扩展");
                assertFalse(context.dynamicRenderingCore(), "1.0 实例不可能有核心动态渲染");
                assertFalse(context.synchronization2(), "minimalExtensions 不应启用 synchronization2 扩展");
                assertFalse(context.vertexAttributeDivisor(), "minimalExtensions 不应启用顶点属性除数扩展");
                assertTrue(context.maxMemoryAllocationSize() > 0,
                        "minimalExtensions 下内存上限仍应回退到堆大小");
            }
        } finally {
            if (window != NULL) {
                glfwDestroyWindow(window);
            }
            restore(saved);
        }
    }

    @Test
    void startsWithMinimalExtensionsAtForcedVulkan12() throws IOException {
        assumeTrue(displayAvailable(), "需要显示服务器才能创建窗口（本地可用 xvfb-run）");

        long window = NULL;
        Map<String, String> saved = setSwitches(Map.of(
                "lavaflow.forceVulkanVersion", "1.2",
                "lavaflow.minimalExtensions", "true",
                "java.awt.headless", "false"));
        try {
            LavaFlowTestSupport.ensureGlfw();
            exposeVulkanLoaderToLwjgl();
            glfwDefaultWindowHints();
            glfwWindowHint(GLFW_CLIENT_API, GLFW_NO_API);
            glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
            window = glfwCreateWindow(320, 240, "LavaFlow vk1.2 minimal context test", NULL, NULL);
            assertNotEquals(NULL, window, "无法创建 GLFW 窗口");

            try (LavaFlowVulkanContext context = new LavaFlowVulkanContext(window)) {
                assertEquals(VK_MAKE_VERSION(1, 2, 0), context.instanceApiVersion(),
                        "forceVulkanVersion=1.2 应把实例钉在 1.2");
                assertFalse(context.core13(), "强制 1.2 实例不能使用核心 1.3 入口");
                assertFalse(context.pushDescriptors(), "minimalExtensions 不应启用 push descriptor 扩展");
                assertFalse(context.dynamicRendering(),
                        "1.2 上的 dynamic rendering 只有扩展路径，minimalExtensions 应关闭它");
                assertFalse(context.synchronization2(),
                        "1.2 上的 synchronization2 只有扩展路径，minimalExtensions 应关闭它");
                assertFalse(context.vertexAttributeDivisor(), "minimalExtensions 不应启用顶点属性除数扩展");
                assertTrue(context.maxMemoryAllocationSize() > 0);
            }
        } finally {
            if (window != NULL) {
                glfwDestroyWindow(window);
            }
            restore(saved);
        }
    }

    /**
     * 桌面发行版把 Vulkan loader（libvulkan.so.1）放在多架构目录（如 /usr/lib/x86_64-linux-gnu），
     * 那个目录不在 JVM 默认的 java.library.path 里；而 LWJGL 解压原生库时会把
     * org.lwjgl.librarypath 设成自己的解压目录，此后只在那里按文件名找库，于是 VK 初始化会以
     * {@code Failed to locate library: libvulkan.so.1} 失败——报错点完全看不出与原生库有关。
     *
     * <p>这里把系统 loader 拷进 LWJGL 正在查找的那个目录。找不到系统 loader 时什么都不做，
     * 让失败保持原样，而不是把它掩盖过去。
     */
    private static void exposeVulkanLoaderToLwjgl() throws IOException {
        Path loader = LOADER_DIRS.stream()
                .map(dir -> dir.resolve("libvulkan.so.1"))
                .filter(Files::exists)
                .findFirst()
                .orElse(null);
        String searchPath = System.getProperty("org.lwjgl.librarypath");
        if (loader == null || searchPath == null || searchPath.isBlank()) {
            return;
        }
        for (String dir : searchPath.split(File.pathSeparator)) {
            Path target = Path.of(dir).resolve("libvulkan.so.1");
            if (!Files.exists(target)) {
                Files.copy(loader, target);
            }
        }
    }

    private static final List<Path> LOADER_DIRS = List.of(
            Path.of("/usr/lib/x86_64-linux-gnu"),
            Path.of("/usr/lib/aarch64-linux-gnu"),
            Path.of("/usr/lib64"),
            Path.of("/usr/lib"),
            Path.of("/lib"),
            Path.of("/usr/local/lib"));

    private static boolean displayAvailable() {
        String display = System.getenv("DISPLAY");
        return display != null && !display.isBlank();
    }

    private static Map<String, String> setSwitches(Map<String, String> values) {
        Map<String, String> previous = new HashMap<>();
        values.forEach((key, value) -> previous.put(key, System.setProperty(key, value)));
        return previous;
    }

    private static void restore(Map<String, String> previous) {
        previous.forEach((key, value) -> {
            if (value == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, value);
            }
        });
    }
}
