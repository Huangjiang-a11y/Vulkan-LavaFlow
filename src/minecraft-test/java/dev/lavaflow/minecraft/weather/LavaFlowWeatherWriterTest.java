package dev.lavaflow.minecraft.weather;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.PrimitiveTopology;
import net.minecraft.client.renderer.WeatherEffectRenderer.ColumnInstance;
import net.minecraft.util.ARGB;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 直写顶点与走原版 {@code BufferBuilder}（prepareInstances 的公式）写出的字节逐字节对照。
 * 正对照是同样的雨/雪柱；负对照是把雪的亮度参数写错，输出必须不同。
 */
class LavaFlowWeatherWriterTest {
    private static final int RADIUS = 10;
    private static final float INTENSITY = 0.85F;
    private static final Vec3 CAMERA = new Vec3(1.25D, 50.0D, -2.5D);
    private static final List<ColumnInstance> RAIN = List.of(
            new ColumnInstance(0, 0, 45, 61, 0.0F, 0.125F, 0xF000F0),
            new ColumnInstance(-7, 4, 41, 62, 0.25F, 0.5F, 0x00AB1234));
    private static final List<ColumnInstance> SNOW = List.of(
            new ColumnInstance(9, -8, 38, 59, 0.75F, 0.875F, 0x123456));

    private static float[] makeSizes(float base) {
        float[] sizes = new float[1024];
        for (int i = 0; i < sizes.length; i++) sizes[i] = base + (i % 7) * 0.03F;
        return sizes;
    }

    @Test
    void particleLayoutIsSupported() {
        assertTrue(LavaFlowWeatherWriter.SUPPORTED,
                "DefaultVertexFormat.PARTICLE 的布局必须仍是直写假定的 28 字节布局");
        assertEquals(28, DefaultVertexFormat.PARTICLE.getVertexSize());
        assertEquals(3 * 4 * LavaFlowWeatherWriter.VERTEX_SIZE,
                LavaFlowWeatherWriter.requiredBytes(3));
    }

    @Test
    void writesSameBytesAsVanillaBufferBuilderForRainAndSnow() {
        float[] sizeX = makeSizes(0.2F);
        float[] sizeZ = makeSizes(0.15F);
        byte[] expected = vanillaBytes(RAIN, SNOW, 1.0F, 0.8F, sizeX, sizeZ);

        int columns = RAIN.size() + SNOW.size();
        int bytes = columns * 4 * LavaFlowWeatherWriter.VERTEX_SIZE;
        ByteBuffer actual = MemoryUtil.memAlloc(bytes);
        try {
            int offset = LavaFlowWeatherWriter.write(actual, 0, RAIN, CAMERA,
                    1.0F, RADIUS, INTENSITY, sizeX, sizeZ);
            int end = LavaFlowWeatherWriter.write(actual, offset, SNOW, CAMERA,
                    0.8F, RADIUS, INTENSITY, sizeX, sizeZ);
            assertEquals(columns * 4, end);
            byte[] got = new byte[bytes];
            actual.position(0);
            actual.get(got);
            assertArrayEquals(expected, got);

            // 负对照：雪的亮度参数写错，输出字节必须与正对照不同。
            byte[] wrong = vanillaBytes(RAIN, SNOW, 1.0F, 0.5F, sizeX, sizeZ);
            assertFalse(Arrays.equals(expected, wrong), "亮度不同必须写出不同顶点");
            ByteBuffer wrongActual = MemoryUtil.memAlloc(bytes);
            try {
                int wrongOffset = LavaFlowWeatherWriter.write(wrongActual, 0, RAIN, CAMERA,
                        1.0F, RADIUS, INTENSITY, sizeX, sizeZ);
                LavaFlowWeatherWriter.write(wrongActual, wrongOffset, SNOW, CAMERA,
                        0.5F, RADIUS, INTENSITY, sizeX, sizeZ);
                byte[] wrongGot = new byte[bytes];
                wrongActual.position(0);
                wrongActual.get(wrongGot);
                assertArrayEquals(wrong, wrongGot);
            } finally {
                MemoryUtil.memFree(wrongActual);
            }
        } finally {
            MemoryUtil.memFree(actual);
        }
    }

    private static byte[] vanillaBytes(List<ColumnInstance> rain, List<ColumnInstance> snow,
                                       float rainBrightness, float snowBrightness,
                                       float[] sizeX, float[] sizeZ) {
        int columns = rain.size() + snow.size();
        VertexFormat format = DefaultVertexFormat.PARTICLE;
        ByteBufferBuilder arena = ByteBufferBuilder.exactlySized(columns * format.getVertexSize() * 4);
        try (arena) {
            BufferBuilder builder = new BufferBuilder(arena, PrimitiveTopology.QUADS, format);
            writeVanillaInstances(builder, rain, rainBrightness, sizeX, sizeZ);
            writeVanillaInstances(builder, snow, snowBrightness, sizeX, sizeZ);
            MeshData mesh = builder.buildOrThrow();
            try (mesh) {
                ByteBuffer buffer = mesh.vertexBuffer();
                byte[] out = new byte[buffer.remaining()];
                buffer.get(out);
                return out;
            }
        }
    }

    private static void writeVanillaInstances(VertexConsumer consumer, List<ColumnInstance> columns,
                                              float brightness, float[] sizeX, float[] sizeZ) {
        if (columns.isEmpty()) return;
        float radiusSquared = (float) (RADIUS * RADIUS);
        int cameraBlockX = Mth.floor(CAMERA.x);
        int cameraBlockZ = Mth.floor(CAMERA.z);
        for (ColumnInstance column : columns) {
            float dx = (float) ((double) column.x() + 0.5D - CAMERA.x);
            float dz = (float) ((double) column.z() + 0.5D - CAMERA.z);
            float distanceSquared = (float) Mth.lengthSquared((double) dx, (double) dz);
            float alpha = Mth.lerp(Math.min(distanceSquared / radiusSquared, 1.0F), brightness, 0.5F)
                    * INTENSITY;
            int color = ARGB.white(alpha);
            int sizeIndex = (column.z() - cameraBlockZ + 16) * 32 + column.x() - cameraBlockX + 16;
            float halfX = sizeX[sizeIndex] / 2.0F;
            float halfZ = sizeZ[sizeIndex] / 2.0F;
            float xMin = dx - halfX;
            float xMax = dx + halfX;
            float top = (float) ((double) column.topY() - CAMERA.y);
            float bottom = (float) ((double) column.bottomY() - CAMERA.y);
            float zMin = dz - halfZ;
            float zMax = dz + halfZ;
            float u0 = column.uOffset() + 0.0F;
            float u1 = column.uOffset() + 1.0F;
            float vBottom = (float) column.bottomY() * 0.25F + column.vOffset();
            float vTop = (float) column.topY() * 0.25F + column.vOffset();
            int light = column.lightCoords();
            consumer.addVertex(xMin, top, zMin).setUv(u0, vBottom).setColor(color).setLight(light);
            consumer.addVertex(xMax, top, zMax).setUv(u1, vBottom).setColor(color).setLight(light);
            consumer.addVertex(xMax, bottom, zMax).setUv(u1, vTop).setColor(color).setLight(light);
            consumer.addVertex(xMin, bottom, zMin).setUv(u0, vTop).setColor(color).setLight(light);
        }
    }
}
