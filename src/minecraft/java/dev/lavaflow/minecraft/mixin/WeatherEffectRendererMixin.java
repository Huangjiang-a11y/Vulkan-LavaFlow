package dev.lavaflow.minecraft.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import dev.lavaflow.minecraft.weather.LavaFlowWeather;
import dev.lavaflow.minecraft.weather.LavaFlowWeatherWriter;
import net.minecraft.client.renderer.WeatherEffectRenderer;
import net.minecraft.client.renderer.state.level.WeatherRenderState;
import net.minecraft.client.renderer.texture.TextureHandle;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.system.MemoryUtil;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.ByteBuffer;

/**
 * {@code -Dlavaflow.fastWeather=true} 时替换 {@link WeatherEffectRenderer#prepare} 的 CPU 侧构建：
 * 复用一块 direct 缓冲直接写 {@code QUADS / PARTICLE} 顶点，不再每帧分配/释放
 * {@code ByteBufferBuilder}、{@code BufferBuilder}、{@code MeshData} 并逐顶点走虚接口。
 * 顶点公式与顺序保持原版一致；布局识别不了时直接不取消，让原版实现照常运行。
 *
 * <p>同时按 {@code -Dlavaflow.fastWeatherKeep}（默认 75%）从 state 的雨/雪柱列表里抽样删掉
 * 一部分柱，画出来的柱少了，GPU 半透明混合的填充量也随之下降；删掉的柱从列表里移除，
 * 所以后续 {@code render} 按 {@code rainColumns.size() / snowColumns.size()} 传的绘制范围
 * 与我们写进缓冲的顶点段一一对应。设 100 则完全不删柱。
 */
@Mixin(WeatherEffectRenderer.class)
abstract class WeatherEffectRendererMixin {
    @Unique private ByteBuffer lavaflow$vertexScratch;

    @Shadow @Final private float[] columnSizeX;
    @Shadow @Final private float[] columnSizeZ;
    @Shadow @Final private TextureManager textureManager;
    @Shadow private TextureHandle rainTexture;
    @Shadow private TextureHandle snowTexture;
    @Shadow private PrimitiveTopology primitiveTopology;
    @Shadow private int indexCount;
    @Shadow @Final private static final Identifier RAIN_LOCATION = null;
    @Shadow @Final private static final Identifier SNOW_LOCATION = null;

    @Shadow private void uploadVertexBuffer(ByteBuffer byteBuffer) {}

    @Inject(method = "prepare", at = @At("HEAD"), cancellable = true)
    private void lavaflow$fastPrepare(Vec3 cameraPos, WeatherRenderState state, CallbackInfo ci) {
        if (!LavaFlowWeatherWriter.SUPPORTED) return;
        int keepPercent = LavaFlowWeather.keepPercent();
        if (keepPercent < 100) {
            state.rainColumns.removeIf(
                    column -> !LavaFlowWeather.keepColumn(column.x(), column.z(), keepPercent));
            state.snowColumns.removeIf(
                    column -> !LavaFlowWeather.keepColumn(column.x(), column.z(), keepPercent));
        }
        int columns = state.rainColumns.size() + state.snowColumns.size();
        if (columns == 0) {
            ci.cancel();
            return;
        }

        long requiredLong = (long) columns * 4L * LavaFlowWeatherWriter.VERTEX_SIZE;
        if (requiredLong > Integer.MAX_VALUE) return;
        int bytes = (int) requiredLong;

        ByteBuffer scratch = lavaflow$vertexScratch;
        if (scratch == null || scratch.capacity() < bytes) {
            if (scratch != null) MemoryUtil.memFree(scratch);
            scratch = MemoryUtil.memAlloc(bytes);
            lavaflow$vertexScratch = scratch;
        }
        int vertexOffset = 0;
        vertexOffset = LavaFlowWeatherWriter.write(scratch, vertexOffset, state.rainColumns,
                cameraPos, 1.0F, state.radius, state.intensity, columnSizeX, columnSizeZ);
        vertexOffset = LavaFlowWeatherWriter.write(scratch, vertexOffset, state.snowColumns,
                cameraPos, 0.8F, state.radius, state.intensity, columnSizeX, columnSizeZ);
        scratch.position(0);
        scratch.limit(bytes);
        uploadVertexBuffer(scratch);

        primitiveTopology = PrimitiveTopology.QUADS;
        indexCount = vertexOffset / 4 * 6;
        RenderSystem.getSequentialBuffer(primitiveTopology).requestIndexCount(indexCount);
        rainTexture = textureManager.getTexture(RAIN_LOCATION);
        snowTexture = textureManager.getTexture(SNOW_LOCATION);
        ci.cancel();
    }

    /** 没有雪（或没有雨）时原版仍会绑定一次纹理并提交一笔 0 索引绘制；直接跳过，画面不变。 */
    @Inject(method = "renderWeather", at = @At("HEAD"), cancellable = true)
    private void lavaflow$skipEmptyWeatherDraw(RenderPass pass, TextureHandle texture,
                                                int firstColumn, int columnCount, CallbackInfo ci) {
        if (columnCount <= 0) ci.cancel();
    }

    @Inject(method = "close", at = @At("TAIL"))
    private void lavaflow$freeWeatherScratch(CallbackInfo ci) {
        if (lavaflow$vertexScratch != null) {
            MemoryUtil.memFree(lavaflow$vertexScratch);
            lavaflow$vertexScratch = null;
        }
    }
}
