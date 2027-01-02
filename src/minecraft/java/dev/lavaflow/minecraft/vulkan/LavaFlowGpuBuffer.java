package dev.lavaflow.minecraft.vulkan;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMappedMemoryRange;
import org.lwjgl.vulkan.VkMemoryRequirements;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import dev.lavaflow.vulkan.VulkanException;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.system.MemoryUtil.NULL;
import static org.lwjgl.vulkan.VK10.*;

/** A directly mappable LavaFlow buffer with explicit Vulkan memory ownership. */
final class LavaFlowGpuBuffer extends GpuBuffer {
    private final LavaFlowDevice device;
    private final LavaFlowVulkanContext context;
    private final boolean hostVisibleMemory;
    /**
     * 纯 uniform 缓冲（默认开，-Dlavaflow.slotUniformBuffers=false 关闭）时，为每个提交槽各建一份
     * VkBuffer + HOST_VISIBLE 内存。uniform 每帧被重写成同一份（GlobalSettingsUniform /
     * ProjectionMatrixBuffer），单份存储下三槽流水里的在飞槽总会引用它，writeToBuffer 只能回落
     * staging 拷贝 + 全局屏障；每槽独立存储后，本帧写的是本槽自己的副本，不再撞在飞槽读的旧内容。
     *
     * <p>写入通过 writeToBuffer 进入时同时维护一份主机侧 shadow，并在切换槽时由
     * {@link #syncSlot(int)} 把最新内容补进该槽的映射内存；静态缓冲（只写一次）因此在三槽之间
     * 也能保持一致。映射内存一律 HOST_COHERENT，不需要手工 flush。
     */
    private final boolean slotCopies;
    private final long[] buffers;
    private final long[] memories;
    private final long[] mappedBases;
    /** shadow 离堆内存；仅 slotCopies 时非 NULL（用 nmemCalloc 置零）。 */
    private final long shadow;
    /** 已拥有最新 shadow 内容的槽位掩码；shadow 的权威性只对 writeToBuffer 的纯 uniform 写入成立。 */
    private long syncedSlots;
    /** 发生无法从主机读回源的 GPU 拷贝时置 false；之后需要整段重写才能恢复 shadow 权威性。 */
    private boolean shadowValid = true;
    private int memoryTypeIndex;
    private int liveViews;
    private boolean closed;

    LavaFlowGpuBuffer(LavaFlowDevice device, int usage, long size) {
        super(usage, size);
        if (size <= 0) throw new IllegalArgumentException("Buffer size must be positive");
        this.device = device;
        this.context = device.context();
        this.hostVisibleMemory = hostVisibleMemory(usage, LavaFlowSync.DIRECT_WRITES, context.unifiedMemory());
        boolean slotCopies = LavaFlowSync.slotUniformBuffers() && hostVisibleMemory
                && !LavaFlowSync.NARROW_BARRIER
                && (usage & (USAGE_MAP_READ | USAGE_MAP_WRITE)) == 0
                && (usage & USAGE_UNIFORM) != 0
                && (usage & ~DIRECT_UNIFORM_USAGES) == 0
                && size <= Integer.MAX_VALUE;
        this.slotCopies = slotCopies;
        int slots = slotCopies ? LavaFlowCommandEncoder.SUBMIT_SLOTS : 1;
        this.buffers = new long[slots];
        this.memories = new long[slots];
        this.mappedBases = new long[slots];
        long allocatedShadow = NULL;
        try (MemoryStack stack = stackPush()) {
            VkBufferCreateInfo info = VkBufferCreateInfo.calloc(stack).sType$Default()
                    .size(size).usage(LavaFlowVk.bufferUsage(usage)).sharingMode(VK_SHARING_MODE_EXCLUSIVE);
            LongBuffer out = stack.mallocLong(1);
            VkMemoryRequirements requirements = VkMemoryRequirements.malloc(stack);
            int memoryType = -1;
            boolean mapped = hostVisibleMemory;
            int requiredMemory = mapped
                    ? VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT
                    : VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;
            for (int slot = 0; slot < slots; slot++) {
                check(vkCreateBuffer(context.device(), info, null, out), "vkCreateBuffer");
                long createdBuffer = out.get(0);
                buffers[slot] = createdBuffer;
                vkGetBufferMemoryRequirements(context.device(), createdBuffer, requirements);
                if (slot == 0) {
                    // Buffers that may be mapped for CPU reads, as well as indirect-parameter buffers, ask for
                    // host-cached memory so any host-side access stays cheap.
                    int preferredMemory = mapped && (usage & (USAGE_MAP_READ | USAGE_INDIRECT_PARAMETERS)) != 0
                            ? VK_MEMORY_PROPERTY_HOST_CACHED_BIT
                            : mapped && (usage & USAGE_UNIFORM) != 0
                                    ? VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT : 0;
                    memoryType = context.findMemoryType(requirements.memoryTypeBits(), requiredMemory, preferredMemory);
                    memoryTypeIndex = memoryType;
                }
                VkMemoryAllocateInfo allocation = VkMemoryAllocateInfo.calloc(stack).sType$Default()
                        .allocationSize(requirements.size())
                        .memoryTypeIndex(memoryType);
                check(vkAllocateMemory(context.device(), allocation, null, out), "vkAllocateMemory(buffer)");
                long allocatedMemory = out.get(0);
                memories[slot] = allocatedMemory;
                check(vkBindBufferMemory(context.device(), createdBuffer, allocatedMemory, 0), "vkBindBufferMemory");
            }
            if (slotCopies) {
                allocatedShadow = MemoryUtil.nmemCalloc(1, size);
                if (allocatedShadow == NULL) throw new IllegalStateException("Out of memory allocating uniform shadow");
            }
        } catch (Throwable failure) {
            for (int slot = 0; slot < slots; slot++) {
                if (memories[slot] != NULL) vkFreeMemory(context.device(), memories[slot], null);
                if (buffers[slot] != NULL) vkDestroyBuffer(context.device(), buffers[slot], null);
            }
            if (allocatedShadow != NULL) MemoryUtil.nmemFree(allocatedShadow);
            throw failure;
        }
        shadow = allocatedShadow;
        if (slotCopies) device.registerSlotBuffer(this);
    }

    private static void check(int result, String operation) {
        if (result != VK_SUCCESS) throw new IllegalStateException(VulkanException.describe(operation, result));
    }

    private int slotIndex() {
        if (!slotCopies) return 0;
        int slot = device.activeSubmitSlot();
        return slot >= 0 && slot < buffers.length ? slot : 0;
    }

    long handle() { return buffers[slotIndex()]; }
    long memory() { return memories[slotIndex()]; }
    int memoryTypeIndex() { return memoryTypeIndex; }

    /** 是否按提交槽分副本（仅纯 uniform + HOST_VISIBLE + 打开 slotUniformBuffers 时为真）。 */
    boolean slotCopies() { return slotCopies; }

    /** 诊断/多槽回退用：槽位副本数（1 或提交槽数）。 */
    int slotCopyCount() { return buffers.length; }

    long handleForSlot(int slot) { return buffers[slot]; }

    /** 当前槽的映射基址；未映射返回 0。 */
    long mappedPhysicalBase() { return mappedBases[slotIndex()]; }

    /**
     * 把一个提交槽补齐到最新 shadow 内容。调用方保证该槽上一次提交已经完成（prepareSlot 在等完
     * fence 之后调用），因此覆盖它的映射内存不会撞上还在 GPU 上的读取。
     */
    void syncSlot(int slot) {
        if (!slotCopies || closed || !shadowValid) return;
        long bit = 1L << slot;
        if ((syncedSlots & bit) != 0) return;
        long base = ensureMapped(slot);
        MemoryUtil.memCopy(shadow, base, size());
        syncedSlots |= bit;
    }

    /**
     * writeToBuffer 写入多槽 uniform 缓冲前更新主机侧 shadow：其它槽会被标记为待同步，
     * 等到它们成为当前槽时由 {@link #syncSlot(int)} 补上。若前面发生过无法读回源的 GPU 拷贝，
     * 只有整段重写能恢复 shadow；只写一部分时保守拒绝，避免把残缺内容同步到其它槽。
     */
    synchronized void prepareUniformWrite(long offset, ByteBuffer source) {
        if (!slotCopies) return;
        int length = source.remaining();
        if (offset < 0 || offset + length > size()) return;
        if (!shadowValid) {
            if (offset != 0 || length != size()) {
                throw new IllegalStateException("Partial write after an unreadable GPU copy into a slot-copied uniform buffer");
            }
            shadowValid = true;
        }
        MemoryUtil.memCopy(MemoryUtil.memAddress(source), shadow + offset, length);
        syncedSlots = 1L << slotIndex();
    }

    /** GPU 侧拷贝也更新 shadow，供本帧之后切换槽时同步。 */
    synchronized void prepareUniformCopy(long offset, ByteBuffer source) {
        prepareUniformWrite(offset, source);
    }

    /** 无法从主机读源、直接拷进各槽副本后调用：shadow 不再可信，但各槽已经在 GPU 上保持一致。 */
    synchronized void noteUnshadowedGpuCopy() {
        if (!slotCopies) return;
        shadowValid = false;
        syncedSlots = (1L << buffers.length) - 1;
    }

    /** uniform 直写只收“纯 uniform 用途”（含拷贝位）的缓冲，复合用途块仍要留在设备本地。 */
    private static final int DIRECT_UNIFORM_USAGES = GpuBuffer.USAGE_UNIFORM
            | GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_COPY_SRC;

    /**
     * 是否分配在 HOST_VISIBLE | HOST_COHERENT 内存里。映射型 buffer 一直如此；directWrites 打开且
     * 设备是统一内存（unifiedMemory）时，只给纯 uniform 缓冲（Minecraft 的 GlobalSettingsUniform /
     * ProjectionMatrixBuffer，usage 为 UNIFORM|COPY_DST）也走这条路，好让 writeToBuffer 直接
     * memcpy 进常驻映射（见 LavaFlowCommandEncoder.writeToBuffer）。非 UMA 独立显卡上 uniform 留在
     * device-local，避免 GPU 每次通过总线读系统内存。带 USAGE_UNIFORM 的复合用途缓冲（例如
     * LavaFlowTransientMemory 的 ALL_GPU_USAGES 块，还含 VERTEX/INDEX/INDIRECT 等位）不能顺手
     * 改成 host-visible，否则 16 MiB 的“设备本地”暂存块会整体掉进系统内存。单独抽出来是为了
     * 让内存选择逻辑能单测。
     */
    static boolean hostVisibleMemory(int usage, boolean directWrites, boolean unifiedMemory) {
        return (usage & (GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_MAP_WRITE)) != 0
                || (directWrites && unifiedMemory && (usage & GpuBuffer.USAGE_UNIFORM) != 0
                        && (usage & ~DIRECT_UNIFORM_USAGES) == 0);
    }

    /** directWrites 直写常驻映射：写进同一块内存后无需再走 staging 与 vkCmdCopyBuffer。 */
    synchronized boolean writeMappedIfAvailable(long offset, ByteBuffer source) {
        if (!hostVisibleMemory || closed) return false;
        if (offset < 0 || offset + source.remaining() > size()) return false;
        int slot = slotIndex();
        long base = mappedBases[slot];
        if (base == 0) base = ensureMapped(slot);
        MemoryUtil.memCopy(MemoryUtil.memAddress(source), base + offset, source.remaining());
        return true;
    }

    /**
     * 主机侧视图，只给诊断用：常驻映射是同一块 VkDeviceMemory 的地址，主机能读回自己刚写进去的字节，
     * 于是拷贝进 GPU 缓冲之前就能把源字节查一遍，不必等一次 GPU 回读。
     */
    ByteBuffer mappedView(long offset, long length) {
        long base = mappedBases[slotIndex()];
        if (base == 0 || offset < 0 || length < 0 || offset + length > size()) return null;
        return MemoryUtil.memByteBuffer(base + offset, (int) length);
    }

    synchronized void write(long offset, ByteBuffer source) {
        if (closed) throw new IllegalStateException("Buffer is closed");
        if ((usage() & USAGE_MAP_WRITE) == 0) throw new IllegalStateException("Buffer is not host writable");
        if (offset < 0 || offset + source.remaining() > size()) throw new IllegalArgumentException("Write exceeds buffer");
        // 写进常驻映射，不再每次 vkMapMemory/vkUnmapMemory 一进一出。
        long base = ensureMapped(slotIndex());
            // memAddress 给的就是 buffer 在 position() 处的地址（原始基址要 memAddress0），再补一次
            // position 就把偏移算了两遍：position 非 0 时拷走的是越过预期位置的数据。长度用 remaining()，
            // 即 [position, limit)，地址这边同样只需要 memAddress 本身。
            MemoryUtil.memCopy(MemoryUtil.memAddress(source), base + offset, source.remaining());
            // 不做手工 flush：映射型 buffer 的 memory type 被 findMemoryType 强制要求
            // HOST_COHERENT，一致内存上的 vkFlushMappedMemoryRanges 按规范是 no-op，而它的
            // 区间约束（size 为 nonCoherentAtomSize 的倍数，或 offset+size 恰好等于
            // VkDeviceMemory 的大小）在这种小块上传上很难同时满足，只会换来 validation 噪音。
    }

    @Override public synchronized GpuBufferSlice.MappedView map(long offset, long length, boolean read, boolean write) {
        if (closed) throw new IllegalStateException("Buffer is closed");
        if (!read && !write) throw new IllegalArgumentException("At least read or write must be requested");
        if (read && (usage() & USAGE_MAP_READ) == 0) throw new IllegalStateException("Buffer is not readable");
        if (write && (usage() & USAGE_MAP_WRITE) == 0) throw new IllegalStateException("Buffer is not writable");
        if (offset < 0 || length < 0 || offset + length > size()) throw new IllegalArgumentException("Invalid mapped range");
        if (length > Integer.MAX_VALUE) throw new IllegalArgumentException("Mappings larger than 2 GiB are unsupported");
        // 与 write() 共用同一个常驻映射：一块 VkDeviceMemory 同时只能有一个映射，所以这里不再自己
        // vkMapMemory，只按 offset 取视图。视图可以同时开多个，各自 close 时只减计数。
        long base = ensureMapped(slotIndex());
        ByteBuffer data = MemoryUtil.memByteBuffer(base + offset, (int)length);
        liveViews++;
        LavaFlowFrameStats.mapRecorded();
        return new GpuBufferSlice.MappedView(new GpuBufferSlice(this, offset, length), data,
                new ViewRelease(this, write, offset, data));
    }

    /**
     * map() 的回收句柄。
     *
     * <p>以前这里是 {@code AtomicBoolean} + lambda：每次 map 多两个对象，而且 lambda 的参数位置上写着
     * {@code data.duplicate()}，参数是<b>先求值后传参</b>的，所以哨兵即使关着（默认关闭）也照样每次
     * 分配一个 ByteBuffer。现在回收状态挂在这个对象上（视图对象本身反正要分配），duplicate 移进
     * ENABLED 判断里面。
     */
    private static final class ViewRelease implements Runnable {
        private final LavaFlowGpuBuffer buffer;
        private final boolean writes;
        private final long offset;
        private final ByteBuffer data;
        private boolean released;

        ViewRelease(LavaFlowGpuBuffer buffer, boolean writes, long offset, ByteBuffer data) {
            this.buffer = buffer;
            this.writes = writes;
            this.offset = offset;
            this.data = data;
        }

        @Override public void run() {
            synchronized (buffer) {
                if (released) return;
                released = true;
                buffer.liveViews--;
            }
            // 诊断：主机写完这一段后再扫一遍，查非有限值与量级离谱的坐标。
            if (writes && LavaFlowDataWatch.ENABLED) {
                LavaFlowDataWatch.onUpload("mapped write", buffer.usage(), buffer, offset,
                        data.duplicate().position(0).limit(data.capacity()));
            }
        }
    }

    /**
     * Establishes the persistent mapping for {@code slot} and returns its base.
     *
     * <p>Vulkan allows one mapping per VkDeviceMemory, so write() and map() share this one rather than
     * each mapping a range of its own. It covers the whole buffer, is created on first use, and is
     * released by close().
     */
    private long ensureMapped(int slot) {
        long base = mappedBases[slot];
        if (base != 0) return base;
        try (MemoryStack stack = stackPush()) {
            PointerBuffer pointer = stack.mallocPointer(1);
            check(vkMapMemory(context.device(), memories[slot], 0, size(), 0, pointer), "vkMapMemory");
            base = pointer.get(0);
        }
        mappedBases[slot] = base;
        return base;
    }

    @Override public synchronized boolean isClosed() { return closed; }

    @Override public synchronized void close() {
        if (closed) return;
        if (liveViews != 0) throw new IllegalStateException("Cannot close a buffer with an open mapping");
        closed = true;
        if (slotCopies) device.unregisterSlotBuffer(this);
        if (LavaFlowDevice.DEBUG_BUFFERS) {
            LavaFlowDevice.recordDebug("buf close h=" + Long.toHexString(buffers[0]) + " u=0x" + Integer.toHexString(usage())
                    + " sz=" + size() + " f=" + LavaFlowFrameStats.totalFrames());
        }
        for (int slot = 0; slot < buffers.length; slot++) {
            if (mappedBases[slot] != 0) {
                vkUnmapMemory(context.device(), memories[slot]);
                mappedBases[slot] = 0;
            }
        }
        if (shadow != NULL) MemoryUtil.nmemFree(shadow);
        LavaFlowFrameStats.bufferRetired();
        for (long buffer : buffers) device.invalidateDescriptorCache(buffer);
        device.defer(this::destroyNow);
    }

    private void destroyNow() {
        if (LavaFlowDevice.DEBUG_BUFFERS) {
            LavaFlowDevice.recordDebug("buf destroy h=" + Long.toHexString(buffers[0]) + " f=" + LavaFlowFrameStats.totalFrames());
        }
        for (int slot = 0; slot < buffers.length; slot++) {
            vkDestroyBuffer(context.device(), buffers[slot], null);
            vkFreeMemory(context.device(), memories[slot], null);
        }
    }
}
