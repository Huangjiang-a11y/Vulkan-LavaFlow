package dev.lavaflow.minecraft.shadow;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.entity.state.EntityRenderState.ShadowPiece;
import net.minecraft.client.renderer.feature.ShadowFeatureRenderer;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.util.ARGB;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.Shapes;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 优化后的阴影顶点构建与原版逐顶点公式（包含 JOML transformPosition）对照。
 * 正对照覆盖通用矩阵、纯平移矩阵、单位矩阵与多块阴影；负对照改半径后 UV 必须不同。
 */
class LavaFlowShadowWriterTest {
    private static final int LIGHT = 15728880;

    @Test
    void writesSameVerticesAsVanillaShadowBuilder() {
        List<ShadowPiece> pieces = List.of(
                new ShadowPiece(0.25F, 0.0F, -0.5F,
                        Shapes.box(0.0, 0.0, 0.0, 1.0, 1.0, 1.0), 0.6F),
                new ShadowPiece(-1.5F, 0.25F, 2.0F,
                        Shapes.create(new AABB(-0.5, 0.0, -0.25, 0.75, 0.5, 1.5)), 1.0F));
        Matrix4f generic = new Matrix4f()
                .translate(1.5F, -2.0F, 0.75F)
                .rotateY(0.37F)
                .scale(0.8F, 1.2F, 0.9F);

        assertMatchesVanilla(new ShadowFeatureRenderer.Submit(generic, 1.25F, pieces));
        assertMatchesVanilla(new ShadowFeatureRenderer.Submit(
                new Matrix4f().translate(3.0F, 4.0F, -5.0F), 0.75F, pieces));
        assertMatchesVanilla(new ShadowFeatureRenderer.Submit(new Matrix4f(), 0.5F, pieces));
        assertMatchesVanilla(new ShadowFeatureRenderer.Submit(generic, 1.25F, List.of()));

        RecordingConsumer actual = optimized(new ShadowFeatureRenderer.Submit(generic, 1.25F, pieces));
        RecordingConsumer wrongRadius = vanilla(new ShadowFeatureRenderer.Submit(generic, 2.5F, pieces));
        assertFalse(equivalent(actual, wrongRadius), "半径不同必须写出不同 UV");
        assertFalse(actual.positions.isEmpty(), "正对照必须真的写出顶点");
    }

    private static void assertMatchesVanilla(ShadowFeatureRenderer.Submit submit) {
        RecordingConsumer expected = vanilla(submit);
        RecordingConsumer actual = optimized(submit);
        assertTrue(equivalent(expected, actual),
                "优化写手必须与原版阴影顶点逐项一致：expected=" + expected.positions.size()
                        + " actual=" + actual.positions.size());
        if (submit.pieces().isEmpty()) {
            assertTrue(actual.positions.isEmpty(), "空 submit 不能写出顶点");
        }
    }

    private static RecordingConsumer optimized(ShadowFeatureRenderer.Submit submit) {
        RecordingConsumer consumer = new RecordingConsumer();
        LavaFlowShadowWriter.write(submit, consumer);
        return consumer;
    }

    /** 原版 ShadowFeatureRenderer.prepare / shadowVertex 的逐顶点公式。 */
    private static RecordingConsumer vanilla(ShadowFeatureRenderer.Submit submit) {
        RecordingConsumer consumer = new RecordingConsumer();
        Matrix4fc pose = submit.pose();
        for (ShadowPiece piece : submit.pieces()) {
            AABB bounds = piece.shapeBelow().bounds();
            float minX = piece.relativeX() + (float) bounds.minX;
            float maxX = piece.relativeX() + (float) bounds.maxX;
            float minY = piece.relativeY() + (float) bounds.minY;
            float minZ = piece.relativeZ() + (float) bounds.minZ;
            float maxZ = piece.relativeZ() + (float) bounds.maxZ;
            float radius = submit.radius();
            float u0 = -minX / 2.0F / radius + 0.5F;
            float u1 = -maxX / 2.0F / radius + 0.5F;
            float v0 = -minZ / 2.0F / radius + 0.5F;
            float v1 = -maxZ / 2.0F / radius + 0.5F;
            int color = ARGB.white(piece.alpha());
            shadowVertex(pose, consumer, color, minX, minY, minZ, u0, v0);
            shadowVertex(pose, consumer, color, minX, minY, maxZ, u0, v1);
            shadowVertex(pose, consumer, color, maxX, minY, maxZ, u1, v1);
            shadowVertex(pose, consumer, color, maxX, minY, minZ, u1, v0);
        }
        return consumer;
    }

    private static void shadowVertex(Matrix4fc pose, VertexConsumer consumer, int color,
                                     float x, float y, float z, float u, float v) {
        Vector3f pos = pose.transformPosition(x, y, z, new Vector3f());
        consumer.addVertex(pos.x(), pos.y(), pos.z(), color, u, v,
                OverlayTexture.NO_OVERLAY, LIGHT, 0.0F, 1.0F, 0.0F);
    }

    private static boolean equivalent(RecordingConsumer a, RecordingConsumer b) {
        if (a.positions.size() != b.positions.size() || a.attributes.size() != b.attributes.size()) {
            return false;
        }
        for (int i = 0; i < a.positions.size(); i++) {
            if (!Arrays.equals(a.positions.get(i), b.positions.get(i))
                    || !Arrays.equals(a.attributes.get(i), b.attributes.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static final class RecordingConsumer implements VertexConsumer {
        final List<float[]> positions = new ArrayList<>();
        final List<int[]> attributes = new ArrayList<>();

        @Override
        public VertexConsumer addVertex(float x, float y, float z, int color, float u, float v,
                                        int overlay, int light, float normalX, float normalY, float normalZ) {
            positions.add(new float[] {x, y, z, u, v, normalX, normalY, normalZ});
            attributes.add(new int[] {color, overlay, light});
            return this;
        }

        @Override public VertexConsumer addVertex(float x, float y, float z) {
            throw new AssertionError("optimized writer must use the bulk addVertex path");
        }
        @Override public VertexConsumer setColor(int red, int green, int blue, int alpha) {
            throw new AssertionError("unexpected separate attribute call");
        }
        @Override public VertexConsumer setColor(int color) {
            throw new AssertionError("unexpected separate attribute call");
        }
        @Override public VertexConsumer setUv(float u, float v) {
            throw new AssertionError("unexpected separate attribute call");
        }
        @Override public VertexConsumer setUv1(int u, int v) {
            throw new AssertionError("unexpected separate attribute call");
        }
        @Override public VertexConsumer setUv2(int u, int v) {
            throw new AssertionError("unexpected separate attribute call");
        }
        @Override public VertexConsumer setUv3(float u, float v) {
            throw new AssertionError("unexpected separate attribute call");
        }
        @Override public VertexConsumer setNormal(float x, float y, float z) {
            throw new AssertionError("unexpected separate attribute call");
        }
        @Override public VertexConsumer setLineWidth(float width) {
            throw new AssertionError("unexpected separate attribute call");
        }
    }
}
