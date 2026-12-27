package dev.lavaflow.minecraft.weather;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import net.minecraft.client.renderer.WeatherEffectRenderer.ColumnInstance;
import net.minecraft.util.ARGB;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

/**
 * 直接往复用缓冲里写天气雨柱顶点的 CPU 写手。
 *
 * <p>原版 {@code WeatherEffectRenderer.prepare} 每帧新建一个原生 {@code ByteBufferBuilder}，
 * 再经 {@code BufferBuilder} 的逐顶点接口回调构建 {@code MeshData}；这里改成复用同一块 direct
 * 缓冲，按 {@code DefaultVertexFormat.PARTICLE} 的字节布局直接写。顶点顺序、坐标与 UV 公式和
 * 原版 {@code prepareInstances} 保持一致。
 */
public final class LavaFlowWeatherWriter {
    public static final int VERTEX_SIZE = 28;
    private static final int POSITION_OFFSET = 0;
    private static final int UV0_OFFSET = 12;
    private static final int COLOR_OFFSET = 20;
    private static final int UV2_OFFSET = 24;
    private static final boolean LITTLE_ENDIAN = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;

    /** 当前 Minecraft 的 PARTICLE 顶点布局是否就是这里直写的 28 字节布局；不是就退回原版路径。 */
    public static final boolean SUPPORTED = detectLayout();

    private LavaFlowWeatherWriter() {}

    private static boolean detectLayout() {
        try {
            VertexFormat format = DefaultVertexFormat.PARTICLE;
            if (format.getVertexSize() != VERTEX_SIZE) return false;
            VertexFormatElement pos = format.getElement(DefaultVertexFormat.POSITION_SEMANTIC_NAME);
            VertexFormatElement uv = format.getElement(DefaultVertexFormat.UV0_SEMANTIC_NAME);
            VertexFormatElement color = format.getElement(DefaultVertexFormat.COLOR_SEMANTIC_NAME);
            VertexFormatElement light = format.getElement(DefaultVertexFormat.UV2_SEMANTIC_NAME);
            return pos != null && pos.offset() == POSITION_OFFSET
                    && uv != null && uv.offset() == UV0_OFFSET
                    && color != null && color.offset() == COLOR_OFFSET
                    && light != null && light.offset() == UV2_OFFSET;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static int requiredBytes(int columns) {
        return Math.multiplyExact(Math.multiplyExact(columns, 4), VERTEX_SIZE);
    }

    /**
     * 把一组雨/雪柱写成 {@code QUADS, PARTICLE} 顶点，从 {@code vertexOffset} 条顶点开始接着写。
     * 返回写完后的顶点数（即旧顶点数 + 4 × columns.size()）。
     */
    public static int write(ByteBuffer destination, int vertexOffset, List<ColumnInstance> columns,
                            Vec3 camera, float brightness, int radius, float intensity,
                            float[] columnSizeX, float[] columnSizeZ) {
        if (columns.isEmpty()) return vertexOffset;
        destination.position(0);
        long base = MemoryUtil.memAddress(destination) + (long) vertexOffset * VERTEX_SIZE;
        long addr = base;

        int cameraBlockX = Mth.floor(camera.x);
        int cameraBlockZ = Mth.floor(camera.z);
        float radiusSquared = (float) (radius * radius);

        for (ColumnInstance column : columns) {
            float dx = (float) ((double) column.x() + 0.5D - camera.x);
            float dz = (float) ((double) column.z() + 0.5D - camera.z);
            float distanceSquared = (float) Mth.lengthSquared((double) dx, (double) dz);
            float alpha = Mth.lerp(Math.min(distanceSquared / radiusSquared, 1.0F), brightness, 0.5F)
                    * intensity;
            int color = ARGB.white(alpha);
            int sizeIndex = (column.z() - cameraBlockZ + 16) * 32 + column.x() - cameraBlockX + 16;
            float halfX = columnSizeX[sizeIndex] / 2.0F;
            float halfZ = columnSizeZ[sizeIndex] / 2.0F;
            float xMin = dx - halfX;
            float xMax = dx + halfX;
            float top = (float) ((double) column.topY() - camera.y);
            float bottom = (float) ((double) column.bottomY() - camera.y);
            float zMin = dz - halfZ;
            float zMax = dz + halfZ;
            float u0 = column.uOffset() + 0.0F;
            float u1 = column.uOffset() + 1.0F;
            float vBottom = (float) column.bottomY() * 0.25F + column.vOffset();
            float vTop = (float) column.topY() * 0.25F + column.vOffset();
            int light = column.lightCoords();

            addr = vertex(addr, xMin, top, zMin, u0, vBottom, color, light);
            addr = vertex(addr, xMax, top, zMax, u1, vBottom, color, light);
            addr = vertex(addr, xMax, bottom, zMax, u1, vTop, color, light);
            addr = vertex(addr, xMin, bottom, zMin, u0, vTop, color, light);
        }
        return vertexOffset + columns.size() * 4;
    }

    private static long vertex(long addr, float x, float y, float z, float u, float v, int color, int light) {
        MemoryUtil.memPutFloat(addr + POSITION_OFFSET, x);
        MemoryUtil.memPutFloat(addr + POSITION_OFFSET + 4, y);
        MemoryUtil.memPutFloat(addr + POSITION_OFFSET + 8, z);
        MemoryUtil.memPutFloat(addr + UV0_OFFSET, u);
        MemoryUtil.memPutFloat(addr + UV0_OFFSET + 4, v);
        int abgr = ARGB.toABGR(color);
        MemoryUtil.memPutInt(addr + COLOR_OFFSET, LITTLE_ENDIAN ? abgr : Integer.reverseBytes(abgr));
        writePackedUv(addr + UV2_OFFSET, light);
        return addr + VERTEX_SIZE;
    }

    /** 对齐 BufferBuilder.putPackedUv：小端写整个 int，大端按两个 short 写。 */
    private static void writePackedUv(long addr, int packed) {
        if (LITTLE_ENDIAN) {
            MemoryUtil.memPutInt(addr, packed);
        } else {
            MemoryUtil.memPutShort(addr, (short) (packed & 0xFFFF));
            MemoryUtil.memPutShort(addr + 2, (short) ((packed >>> 16) & 0xFFFF));
        }
    }
}
