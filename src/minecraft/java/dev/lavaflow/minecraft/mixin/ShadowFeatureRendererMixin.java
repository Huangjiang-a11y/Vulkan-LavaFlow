package dev.lavaflow.minecraft.mixin;

import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.lavaflow.minecraft.shadow.LavaFlowShadowWriter;
import net.minecraft.client.renderer.feature.ShadowFeatureRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * {@code -Dlavaflow.fastShadow=true} 时替换 {@link ShadowFeatureRenderer#prepare} 的顶点构建：
 * 不再每个顶点分配 {@code Vector3f}，每个 submit 只读一次矩阵属性并直接写顶点。
 * 阴影的位置、UV、颜色、光照与法线保持原版一致。插件未启用或发现其他模组也注入该类时，
 * 本 mixin 不会被加载。
 */
@Mixin(ShadowFeatureRenderer.class)
abstract class ShadowFeatureRendererMixin {
    @Inject(method = "prepare", at = @At("HEAD"), cancellable = true)
    private void lavaflow$fastShadow(ShadowFeatureRenderer.Submit submit, VertexConsumer consumer,
                                     CallbackInfo ci) {
        LavaFlowShadowWriter.write(submit, consumer);
        ci.cancel();
    }
}
