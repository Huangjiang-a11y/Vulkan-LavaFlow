package dev.lavaflow.minecraft.mixin;

import com.mojang.blaze3d.PrimitiveTopology;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuTextureView;
import dev.lavaflow.minecraft.weather.LavaFlowWeather;
import dev.lavaflow.minecraft.weather.LavaFlowWeatherWriter;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.WeatherEffectRenderer;
import net.minecraft.client.renderer.rendertype.OutputTarget;
import net.minecraft.client.renderer.state.level.WeatherRenderState;
import net.minecraft.client.renderer.texture.AbstractTexture;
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
import java.util.Optional;
import java.util.OptionalDouble;

/**
 * 26.2 的 {@code WeatherEffectRenderer} 没有独立的 prepare，顶点构建、上传和绘制都在
 * {@code render(Vec3, WeatherRenderState)} 里。{@code -Dlavaflow.fastWeather=true} 时在 HEAD
 * 整体接管这个方法：先按固定比例 {@link LavaFlowWeather#KEEP_PERCENT}（80%）从 state 的雨/雪柱
 * 列表里抽样删掉一部分柱，再复用一块 direct 缓冲直接写 {@code QUADS / PARTICLE} 顶点并上传，
 * 最后按原版的 RenderPass、管线与 uniform 设置发两次 {@code renderWeather}。
 *
 * <p>顶点公式与顺序和原版 {@code renderInstances} 保持一致；布局识别不了时直接不取消，
 * 让原版实现照常运行。
 */
@Mixin(WeatherEffectRenderer.class)
abstract class WeatherEffectRendererMixin {
    @Unique private ByteBuffer lavaflow$vertexScratch;

    @Shadow @Final private float[] columnSizeX;
    @Shadow @Final private float[] columnSizeZ;
    @Shadow @Final private static final Identifier RAIN_LOCATION = null;
    @Shadow @Final private static final Identifier SNOW_LOCATION = null;

    @Shadow private GpuBuffer uploadVertexBuffer(ByteBuffer byteBuffer) { return null; }

    @Shadow private void renderWeather(RenderPass pass, AbstractTexture texture,
                                       int firstColumn, int columnCount) {}

    @Inject(method = "render", at = @At("HEAD"), cancellable = true)
    private void lavaflow$fastRender(Vec3 cameraPos, WeatherRenderState state, CallbackInfo ci) {
        if (!LavaFlowWeatherWriter.SUPPORTED) return;
        int keepPercent = LavaFlowWeather.KEEP_PERCENT;
        state.rainColumns.removeIf(
                column -> !LavaFlowWeather.keepColumn(column.x(), column.z(), keepPercent));
        state.snowColumns.removeIf(
                column -> !LavaFlowWeather.keepColumn(column.x(), column.z(), keepPercent));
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

        Minecraft minecraft = Minecraft.getInstance();
        TextureManager textureManager = minecraft.getTextureManager();
        AbstractTexture rainTexture = textureManager.getTexture(RAIN_LOCATION);
        AbstractTexture snowTexture = textureManager.getTexture(SNOW_LOCATION);
        RenderTarget target = OutputTarget.WEATHER_TARGET.getRenderTarget();
        GpuTextureView colorView = target.getColorTextureView();
        GpuTextureView depthView = target.getDepthTextureView();
        RenderPipeline pipeline = minecraft.gameRenderer.gameRenderState().useShaderTransparency()
                ? RenderPipelines.WEATHER_DEPTH_WRITE
                : RenderPipelines.WEATHER_NO_DEPTH_WRITE;

        GpuBuffer vertexBuffer = uploadVertexBuffer(scratch);
        int indexCount = vertexOffset / 4 * 6;
        RenderSystem.AutoStorageIndexBuffer sequential =
                RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
        GpuBuffer indexBuffer = sequential.getBuffer(indexCount);
        GpuBufferSlice transform = RenderSystem.getDynamicUniforms()
                .writeTransform(RenderSystem.getModelViewMatrixCopy());

        try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                () -> "Weather Effect", colorView, Optional.empty(), depthView, OptionalDouble.empty())) {
            pass.setPipeline(pipeline);
            RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform("DynamicTransforms", transform);
            pass.bindTexture("Sampler2", minecraft.gameRenderer.lightmap(),
                    RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
            pass.setIndexBuffer(indexBuffer, sequential.type());
            pass.setVertexBuffer(0, vertexBuffer.slice());
            renderWeather(pass, rainTexture, 0, state.rainColumns.size());
            renderWeather(pass, snowTexture, state.rainColumns.size(), state.snowColumns.size());
        }
        ci.cancel();
    }

    /** 没有雪（或没有雨）时原版仍会绑定一次纹理并提交一笔 0 索引绘制；直接跳过，画面不变。 */
    @Inject(method = "renderWeather", at = @At("HEAD"), cancellable = true)
    private void lavaflow$skipEmptyWeatherDraw(RenderPass pass, AbstractTexture texture,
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
