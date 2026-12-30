package dev.lavaflow.minecraft.shadow;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.entity.state.EntityRenderState.ShadowPiece;
import net.minecraft.client.renderer.feature.ShadowFeatureRenderer.Submit;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.util.ARGB;
import net.minecraft.world.phys.AABB;
import org.joml.Math;
import org.joml.Matrix4fc;

/**
 * 直写实体阴影四边形顶点的 CPU 写手。
 *
 * <p>原版 {@code ShadowFeatureRenderer.prepare} 每个顶点都 {@code new Vector3f()} 再调用
 * {@code Matrix4fc.transformPosition}。这里改为直接计算结果并一次写入 {@link VertexConsumer}，
 * 每个 submit 只读取一次矩阵属性；坐标变换与 JOML 的 identity / translation / 通用 FMA 路径
 * 保持同样的运算顺序，UV、颜色、光照与法线公式也与原版一致。
 */
public final class LavaFlowShadowWriter {
    private static final int LIGHT = 15728880;

    private LavaFlowShadowWriter() {}

    public static void write(Submit submit, VertexConsumer consumer) {
        Matrix4fc pose = submit.pose();
        int properties = pose.properties();
        float radius = submit.radius();
        for (ShadowPiece piece : submit.pieces()) {
            AABB bounds = piece.shapeBelow().bounds();
            float minX = piece.relativeX() + (float) bounds.minX;
            float maxX = piece.relativeX() + (float) bounds.maxX;
            float minY = piece.relativeY() + (float) bounds.minY;
            float minZ = piece.relativeZ() + (float) bounds.minZ;
            float maxZ = piece.relativeZ() + (float) bounds.maxZ;
            float u0 = -minX / 2.0F / radius + 0.5F;
            float u1 = -maxX / 2.0F / radius + 0.5F;
            float v0 = -minZ / 2.0F / radius + 0.5F;
            float v1 = -maxZ / 2.0F / radius + 0.5F;
            int color = ARGB.white(piece.alpha());
            vertex(pose, properties, consumer, color, minX, minY, minZ, u0, v0);
            vertex(pose, properties, consumer, color, minX, minY, maxZ, u0, v1);
            vertex(pose, properties, consumer, color, maxX, minY, maxZ, u1, v1);
            vertex(pose, properties, consumer, color, maxX, minY, minZ, u1, v0);
        }
    }

    private static void vertex(Matrix4fc pose, int properties, VertexConsumer consumer, int color,
                               float x, float y, float z, float u, float v) {
        float tx;
        float ty;
        float tz;
        if ((properties & Matrix4fc.PROPERTY_IDENTITY) != 0) {
            tx = x;
            ty = y;
            tz = z;
        } else if ((properties & Matrix4fc.PROPERTY_TRANSLATION) != 0) {
            tx = x + pose.m30();
            ty = y + pose.m31();
            tz = z + pose.m32();
        } else {
            tx = Math.fma(pose.m00(), x, Math.fma(pose.m10(), y, Math.fma(pose.m20(), z, pose.m30())));
            ty = Math.fma(pose.m01(), x, Math.fma(pose.m11(), y, Math.fma(pose.m21(), z, pose.m31())));
            tz = Math.fma(pose.m02(), x, Math.fma(pose.m12(), y, Math.fma(pose.m22(), z, pose.m32())));
        }
        consumer.addVertex(tx, ty, tz, color, u, v, OverlayTexture.NO_OVERLAY, LIGHT, 0.0F, 1.0F, 0.0F);
    }
}
