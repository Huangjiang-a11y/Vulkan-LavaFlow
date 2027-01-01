package dev.lavaflow.minecraft.vulkan;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.Map;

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
import static org.lwjgl.vulkan.VK10.*;

/**
 * Pins the invariant behind LavaFlow not flushing mapped memory by hand.
 *
 * <p>{@code LavaFlowGpuBuffer.write} and the transient upload path used to call
 * {@code vkFlushMappedMemoryRanges}. That call was both unnecessary and invalid here: the
 * constructor's {@code requiredFlags} make every mappable buffer HOST_COHERENT, where a flush is a
 * no-op, while {@code VUID-VkMappedMemoryRange-size-01390} still demands that {@code size} be a
 * multiple of {@code nonCoherentAtomSize} or end exactly at the end of the {@link
 * org.lwjgl.vulkan.VkDeviceMemory} allocation — which an arbitrary upload length does not.
 *
 * <p>The flush is gone, so what keeps the write visible is the memory type alone. This test states
 * that out loud: relax {@code requiredFlags} to drop HOST_COHERENT and the first assertion fails
 * instead of the corruption showing up as stale vertices on a device.
 */
class MappedMemoryCoherenceTest {

    // Deliberately not a power of two and not a multiple of the usual 64-byte nonCoherentAtomSize:
    // texture uploads and transient copies have this shape, and it is the shape the old flush got
    // wrong.
    private static final int ODD_LENGTH = 1234;

    @Test
    void hostVisibleMemoryCoversMappedBuffersUmaResourcesAndPureIndirectParameters() {
        int uniform = GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST;
        assertTrue(LavaFlowGpuBuffer.hostVisibleMemory(uniform, true, true, false),
                "directWrites 打开且是统一内存时 uniform 缓冲要进 host-visible 内存，否则 writeToBuffer 直写永远不命中");
        assertFalse(LavaFlowGpuBuffer.hostVisibleMemory(uniform, true, false, false),
                "非 UMA 设备上 uniform 缓冲必须留在 device-local，避免 GPU 每次都从系统内存读 UBO");
        assertFalse(LavaFlowGpuBuffer.hostVisibleMemory(uniform, false, true, false),
                "directWrites 关闭时 uniform 缓冲仍走 device-local + staging 拷贝，不能改变默认路径");
        assertTrue(LavaFlowGpuBuffer.hostVisibleMemory(
                        GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_SRC, false, false, false),
                "映射型缓冲不依赖开关和 UMA 判据，必须一直是 host-visible");
        assertFalse(LavaFlowGpuBuffer.hostVisibleMemory(
                        GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST, true, true, false),
                "顶点/索引这类设备本地缓冲不能被顺手改成 host-visible，host-visible 只针对映射/纯 uniform/纯间接参数");
        int allGpuUsages = GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_COPY_SRC
                | GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_UNIFORM
                | GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER | GpuBuffer.USAGE_INDIRECT_PARAMETERS;
        assertFalse(LavaFlowGpuBuffer.hostVisibleMemory(allGpuUsages, true, true, false),
                "带 UNIFORM 位的复合用途块（LavaFlowTransientMemory 的 ALL_GPU_USAGES）必须留在设备本地，"
                        + "不能因为含 UNIFORM 位就整块掉进 host-visible 系统内存");
        assertTrue(LavaFlowGpuBuffer.hostVisibleMemory(
                        GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_COPY_SRC, true, true, false),
                "纯 uniform 用途（带拷贝位）在 UMA 上仍要进 host-visible，保持直写命中");

        int indirect = GpuBuffer.USAGE_INDIRECT_PARAMETERS | GpuBuffer.USAGE_COPY_DST;
        assertTrue(LavaFlowGpuBuffer.hostVisibleMemory(indirect, true, true, false),
                "UMA 上 directWrites 打开时纯间接参数缓冲必须默认进 host-visible，否则 CPU 读不到参数、"
                        + "几何预算看不到间接绘制，单通道仍会塞爆");
        assertFalse(LavaFlowGpuBuffer.hostVisibleMemory(indirect, true, false, false),
                "非 UMA 设备默认仍把纯间接参数缓冲留在 device-local，不能改变独立显卡的默认内存路径");
        assertFalse(LavaFlowGpuBuffer.hostVisibleMemory(indirect, false, true, false),
                "directWrites 关闭时纯间接参数缓冲仍走 device-local + staging 拷贝");
        assertTrue(LavaFlowGpuBuffer.hostVisibleMemory(indirect, true, false, true),
                "forceIndirectExpand 在非 UMA 上也要强制纯间接参数缓冲进 host-visible，保持对照开关有效");
        assertTrue(LavaFlowGpuBuffer.hostVisibleMemory(indirect, true, true, true),
                "forceIndirectExpand 在 UMA 上也必须保持纯间接参数缓冲 host-visible");
        assertFalse(LavaFlowGpuBuffer.hostVisibleMemory(
                        GpuBuffer.USAGE_INDIRECT_PARAMETERS | GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST,
                        true, true, false),
                "间接参数带 VERTEX 的复合用途缓冲即使在 UMA 默认路径下也必须留在 device-local");
        assertFalse(LavaFlowGpuBuffer.hostVisibleMemory(
                        GpuBuffer.USAGE_INDIRECT_PARAMETERS | GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST,
                        true, true, true),
                "间接参数带 VERTEX 的复合用途缓冲即使在 forceIndirectExpand 下也必须留在 device-local");
        assertFalse(LavaFlowGpuBuffer.hostVisibleMemory(allGpuUsages, true, true, false),
                "transient 的 ALL_GPU_USAGES 块含间接参数位，不能因为 UMA 默认路径整块掉进系统内存");
        assertFalse(LavaFlowGpuBuffer.hostVisibleMemory(allGpuUsages, true, true, true),
                "transient 的 ALL_GPU_USAGES 块含间接参数位，不能因为 forceIndirectExpand 整块掉进系统内存");
    }

    @Test
    void mappedBuffersComeFromCoherentMemoryAndSurviveAWrite() throws Exception {
        assumeTrue(displayAvailable(), "需要显示服务器才能初始化 SDL 视频子系统（本地可用 xvfb-run）");
        Map<String, String> saved = setSwitches(Map.of("lavaflow.validation", "true"));
        LavaFlowDevice device = null;
        try {
            assumeTrue(SDL_Init(SDL_INIT_VIDEO), "SDL 视频子系统初始化失败");
            exposeVulkanLoaderToLwjgl();
            device = new LavaFlowDevice();
            LavaFlowVulkanContext context = device.context();

            LavaFlowGpuBuffer buffer = new LavaFlowGpuBuffer(device,
                    GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_COPY_SRC,
                    ODD_LENGTH);

            int flags = context.memoryTypeFlags(buffer.memoryTypeIndex());
            assertTrue((flags & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT) != 0,
                    "映射型 buffer 必须落在 HOST_VISIBLE 内存上，实际 flags=0x" + Integer.toHexString(flags));
            assertTrue((flags & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT) != 0,
                    "映射型 buffer 必须落在 HOST_COHERENT 内存上，实际 flags=0x" + Integer.toHexString(flags)
                            + "。write() 与 transient 上传都不再做手工 flush，非一致内存会让 GPU 读到旧数据");

            ByteBuffer source = ByteBuffer.allocateDirect(ODD_LENGTH);
            for (int i = 0; i < ODD_LENGTH; i++) source.put(i, (byte) (i * 7));

            buffer.write(0, source);

            try (GpuBufferSlice.MappedView view = buffer.map(0, ODD_LENGTH, true, false)) {
                ByteBuffer read = view.data();
                for (int i = 0; i < ODD_LENGTH; i++) {
                    assertEquals((byte) (i * 7), read.get(i), "第 " + i + " 字节读回不一致");
                }
            }

            // 再写一次到同一映射的另一个位置：常驻映射不能因此在两次 write 之间被拆掉，也不能把
            // 第一次写的内容冲掉。原来的实现每次 write 都 map/unmap，这一点只是"碰巧"成立。
            ByteBuffer tail = ByteBuffer.allocateDirect(16);
            for (int i = 0; i < 16; i++) tail.put(i, (byte) 0x5A);
            buffer.write(7, tail);

            try (GpuBufferSlice.MappedView view = buffer.map(0, ODD_LENGTH, true, false)) {
                ByteBuffer read = view.data();
                for (int i = 0; i < ODD_LENGTH; i++) {
                    byte expected = i >= 7 && i < 23 ? (byte) 0x5A : (byte) (i * 7);
                    assertEquals(expected, read.get(i), "第二次写入后第 " + i + " 字节不对");
                }
            }

            buffer.close();
            device.completePending();
            device.close();
            device = null;

            if (context.validationEnabled()) {
                assertEquals(0, context.validationMessages().size(),
                        () -> "产生了 validation 消息: " + context.validationMessages());
            }
        } finally {
            if (device != null) device.close();
            SDL_Quit();
            restore(saved);
        }
    }

    @Test
    void pureIndirectParameterBuffersAreHostReadableByDefaultOnUmaAndCompositeStaysLocal() throws Exception {
        assumeTrue(displayAvailable(), "需要显示服务器才能初始化 SDL 视频子系统（本地可用 xvfb-run）");
        Map<String, String> saved = setSwitches(Map.of("lavaflow.validation", "true"));
        LavaFlowDevice device = null;
        LavaFlowGpuBuffer off = null;
        LavaFlowGpuBuffer on = null;
        LavaFlowGpuBuffer composite = null;
        try {
            assumeTrue(SDL_Init(SDL_INIT_VIDEO), "SDL 视频子系统初始化失败");
            exposeVulkanLoaderToLwjgl();
            device = new LavaFlowDevice();
            LavaFlowVulkanContext context = device.context();
            int indirect = GpuBuffer.USAGE_INDIRECT_PARAMETERS | GpuBuffer.USAGE_COPY_DST;
            off = new LavaFlowGpuBuffer(device, indirect, 64, false);
            on = new LavaFlowGpuBuffer(device, indirect, 64, true);
            composite = new LavaFlowGpuBuffer(device, indirect | GpuBuffer.USAGE_VERTEX, 64, true);

            boolean expectDefault = LavaFlowSync.DIRECT_WRITES && context.unifiedMemory();
            assertEquals(expectDefault, off.hostVisible(),
                    "默认路径：UMA 上纯间接参数缓冲必须 host-visible，非 UMA 上必须留在 device-local"
                            + "（unifiedMemory=" + context.unifiedMemory() + "）");
            assertTrue(on.hostVisible(), "forceIndirectExpand 开启时纯间接参数缓冲必须分配 host-visible");
            assertFalse(composite.hostVisible(), "带 VERTEX 用途位的复合缓冲即使开关打开也必须留在 device-local");

            int flags = context.memoryTypeFlags(on.memoryTypeIndex());
            assertTrue((flags & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT) != 0,
                    "开启 forceIndirectExpand 后参数缓冲实际内存必须 HOST_VISIBLE，flags=0x" + Integer.toHexString(flags));
            assertTrue((flags & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT) != 0,
                    "开启 forceIndirectExpand 后参数缓冲实际内存必须 HOST_COHERENT，flags=0x" + Integer.toHexString(flags));

            ByteBuffer source = ByteBuffer.allocateDirect(8);
            for (int i = 0; i < 8; i++) source.put(i, (byte) (0x30 + i));
            LavaFlowGpuBuffer readable = off.hostVisible() ? off : on;
            assertTrue(readable.writeMappedIfAvailable(0, source),
                    "host-visible 的间接参数缓冲必须能走直写映射，否则 CPU 展开与几何预算都不会命中");
            assertTrue(readable.hostAuthoritative(), "直写后宿主副本必须是权威来源，绘制时才会读 CPU 参数展开");
            assertTrue(LavaFlowGpuBuffer.canReadParameters(readable.mappedPhysicalBase(), readable.hostVisible()),
                    "直写后应当能读回参数缓冲");

            ByteBuffer readBack = ByteBuffer.allocateDirect(8);
            assertTrue(readable.tryReadBack(0, 8, MemoryUtil.memAddress(readBack)), "tryReadBack 应能从映射读回参数");
            for (int i = 0; i < 8; i++) {
                assertEquals((byte) (0x30 + i), readBack.get(i), "读回的间接参数第 " + i + " 字节不一致");
            }
        } finally {
            if (off != null) off.close();
            if (on != null) on.close();
            if (composite != null) composite.close();
            if (device != null) {
                device.completePending();
                LavaFlowVulkanContext context = device.context();
                device.close();
                if (context.validationEnabled()) {
                    assertEquals(0, context.validationMessages().size(),
                            () -> "产生了 validation 消息: " + context.validationMessages());
                }
            }
            restore(saved);
            SDL_Quit();
        }
    }
}
