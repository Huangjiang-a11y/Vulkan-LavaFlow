package dev.lavaflow.minecraft.vulkan;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.PolygonMode;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;

import static dev.lavaflow.minecraft.vulkan.LavaFlowTestSupport.displayAvailable;
import static dev.lavaflow.minecraft.vulkan.LavaFlowTestSupport.exposeVulkanLoaderToLwjgl;
import static dev.lavaflow.minecraft.vulkan.LavaFlowTestSupport.restore;
import static dev.lavaflow.minecraft.vulkan.LavaFlowTestSupport.setSwitches;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.lwjgl.sdl.SDLInit.SDL_INIT_VIDEO;
import static org.lwjgl.sdl.SDLInit.SDL_Init;
import static org.lwjgl.sdl.SDLInit.SDL_Quit;
import static org.lwjgl.util.shaderc.Shaderc.shaderc_glsl_fragment_shader;
import static org.lwjgl.util.shaderc.Shaderc.shaderc_glsl_vertex_shader;

/**
 * A render pass is split — ended, its sampled textures transitioned, begun again — only when it has to be.
 *
 * <p>A barrier cannot be recorded inside a render pass, so a texture that is still in another layout when a
 * draw samples it forces the pass to be torn down and rebuilt around the transition. Blaze3D usually knows
 * which textures a pass will sample before the pass starts drawing, so the first draw of a pass never needs
 * that: the transition can be recorded before the pass begins. The split is then left to the case that
 * genuinely cannot avoid it — a pass that is already open and only then binds a texture it has not sampled
 * before.
 *
 * <p>That distinction is worth the test because the two cases look identical from the outside (a draw that
 * samples a texture that is not in the sampled layout) and differ by an end/begin pair per pass. On a tiled
 * GPU, where an end/begin pair is a tile flush and reload, paying it on the first draw of every sampling
 * pass is the most expensive per-frame command this backend can record for a handful of draws.
 *
 * <p>The second assertion is the negative control for the first: if splitting stopped happening altogether,
 * "did not split" would be satisfied by a backend that never transitioned anything — and the validation
 * layer, which is on here, would have caught the resulting layout mismatch long before this ran.
 */
class LavaFlowPassSplitTest {

    private static final int SIZE = 64;
    private static final int ATTACHMENT_USAGE =
            GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING;
    private static final String VERTEX_SOURCE =
            "#version 450\nvoid main() { gl_Position = vec4(0.0, 0.0, 0.0, 1.0); }";
    // The sampler has to be used, or shaderc drops the binding and the pipeline's layout no longer matches
    // the shader the driver was handed.
    private static final String FRAGMENT_SOURCE =
            "#version 450\n"
                    + "layout(set = 0, binding = 0) uniform sampler2D tex;\n"
                    + "layout(location = 0) out vec4 outColor;\n"
                    + "void main() { outColor = texture(tex, vec2(0.5, 0.5)); }";

    @Test
    void onlyAFirstDrawThatCannotAvoidItSplitsThePass() throws Exception {
        assumeTrue(displayAvailable(), "需要显示服务器才能初始化 SDL 视频子系统（本地可用 xvfb-run）");
        assertTrue(LavaFlowFrameStats.enabled(),
                "计数由 -Dlavaflow.frameStats=true 门控，关着时恒为 0，这条断言会空过；"
                        + "属性只能设在 minecraftTest 任务上（见 build.gradle.kts）");
        Map<String, String> saved = setSwitches(Map.of("lavaflow.validation", "true"));
        LavaFlowDevice device = null;
        LavaFlowGpuTexture color = null;
        LavaFlowGpuTexture depth = null;
        LavaFlowGpuTexture firstSampled = null;
        LavaFlowGpuTexture secondSampled = null;
        LavaFlowGpuSampler sampler = null;
        LavaFlowRenderPipeline pipeline = null;
        GpuTextureView colorView = null;
        GpuTextureView depthView = null;
        GpuTextureView firstSampledView = null;
        GpuTextureView secondSampledView = null;
        try {
            assumeTrue(SDL_Init(SDL_INIT_VIDEO), "SDL 视频子系统初始化失败");
            exposeVulkanLoaderToLwjgl();
            device = new LavaFlowDevice();
            LavaFlowVulkanContext context = device.context();
            CommandEncoderBackend encoder = device.createCommandEncoder();
            color = new LavaFlowGpuTexture(device, ATTACHMENT_USAGE, "pass split test color",
                    GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
            // The backend turns depth testing on unconditionally, so the pass needs a depth
            // attachment for the validation layer to accept the draw.
            depth = new LavaFlowGpuTexture(device, ATTACHMENT_USAGE, "pass split test depth",
                    GpuFormat.D32_FLOAT, SIZE, SIZE, 1, 1);
            // Both are created fresh, which leaves them in VK_IMAGE_LAYOUT_UNDEFINED: exactly the
            // "sampled texture that still sits in another layout" the transition — and the split — exists for.
            firstSampled = new LavaFlowGpuTexture(device, GpuTexture.USAGE_TEXTURE_BINDING,
                    "pass split test sampled one", GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
            secondSampled = new LavaFlowGpuTexture(device, GpuTexture.USAGE_TEXTURE_BINDING,
                    "pass split test sampled two", GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
            sampler = (LavaFlowGpuSampler) device.createSampler(
                    AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
                    FilterMode.NEAREST, FilterMode.NEAREST, 1, OptionalDouble.empty());
            pipeline = (LavaFlowRenderPipeline) device.compilePipeline(createInfo()).finishCompile();

            RenderPassLayout passLayout = RenderPassLayout.simple("lavaflow test", GpuFormat.RGBA8_UNORM, 1, GpuFormat.D32_FLOAT);
            RenderPassDescriptor.Builder passBuilder = RenderPassDescriptor.builder(() -> "pass split test pass", passLayout);
            passBuilder.withAttachment(colorView = device.createTextureView(color, 0, 1), new Vector4f(0, 0, 0, 1));
            passBuilder.withAttachment(depthView = device.createTextureView(depth, 0, 1), 1.0f);
            RenderPassDescriptor descriptor = passBuilder.build(new RenderPass.RenderArea(0, 0, SIZE, SIZE));
            RenderPassBackend pass = encoder.createRenderPass(descriptor);

            long splitsBefore = LavaFlowFrameStats.passSplitsTotal();

            // First draw of the pass, sampling a texture that is not in the sampled layout yet. The pass has
            // not begun, so the transition goes in before it starts and the pass never has to be split.
            pass.setPipeline(pipeline);
            firstSampledView = device.createTextureView(firstSampled, 0, 1);
            pass.setUniform(0, new TextureViewAndSampler(firstSampledView, sampler));
            pass.draw(3, 1, 0, 0);
            assertEquals(0, LavaFlowFrameStats.passSplitsTotal() - splitsBefore,
                    "本趟的第一个 draw 不必拆通道：通道还没开，采样纹理的布局转换录在 begin 之前就行");

            // Second draw, now sampling a texture the pass has not seen. The pass is already open, so this one
            // really does have to be split — and that keeps the assertion above from passing vacuously.
            secondSampledView = device.createTextureView(secondSampled, 0, 1);
            pass.setUniform(0, new TextureViewAndSampler(secondSampledView, sampler));
            pass.draw(3, 1, 0, 0);
            assertEquals(1, LavaFlowFrameStats.passSplitsTotal() - splitsBefore,
                    "通道已开、又绑了一张没采样过的纹理，这一趟只能拆：负面对照，说明上面那条不是恒真");
            encoder.submitRenderPass();

            device.completePending();
            pipeline.close(); pipeline = null;
            firstSampledView.close(); firstSampledView = null;
            secondSampledView.close(); secondSampledView = null;
            firstSampled.close(); firstSampled = null;
            secondSampled.close(); secondSampled = null;
            sampler.close(); sampler = null;
            colorView.close(); colorView = null;
            depthView.close(); depthView = null;
            color.close(); color = null;
            depth.close(); depth = null;
            device.completePending();
            device.close(); device = null;

            // 断言放在设备销毁之后：Object Tracking 的泄漏消息只在 vkDestroyDevice 那一刻冒出来，
            // 写在整个回收阶段之前的话，对后面的归还全是瞎的。验证层缺席时这条守卫让用例跳过，
            // 由 CI 的"跑了而非跳过"步骤揪出来（那一步在层装齐的环境里断言 skipped=0）。
            assumeTrue(context.validationEnabled(),
                    "验证层没装上：回收阶段没人看，这条断言没有意义，跳过（CI 指名断言会揪出跳过）");
            assertTrue(context.validationMessages().isEmpty(),
                    () -> "采样贴图分割通道路径（含回收全程）产生了验证层告警： "
                            + context.validationMessages());

        } finally {
            if (pipeline != null) pipeline.close();
            if (sampler != null) sampler.close();
            if (firstSampled != null) firstSampled.close();
            if (secondSampled != null) secondSampled.close();
            if (color != null) color.close();
            if (depth != null) depth.close();
            if (device != null) {
                device.completePending();
                device.close();
            }
            restore(saved);
            SDL_Quit();
        }
    }

    /**
     * 单通道顶点预算（lavaflow.maxPassVertices）的正负对照：开 7 时三笔各 3 顶点，第三笔进来前
     * 累计 6 会超过 7，于是且仅于是这一次拆通道；关掉（换成 1000）同样三笔、每笔 2 实例共 18 顶点，
     * 一次都不拆，顶点计数照样按 实例数×顶点数 入账。
     */
    @Test
    void geometryBudgetSplitsOnlyWhenEnabledAndThresholdExceeded() throws Exception {
        assumeTrue(displayAvailable(), "需要显示服务器才能初始化 SDL 视频子系统（本地可用 xvfb-run）");
        assertTrue(LavaFlowFrameStats.enabled(),
                "计数由 -Dlavaflow.frameStats=true 门控，关着时恒为 0，这条断言会空过；"
                        + "属性只能设在 minecraftTest 任务上（见 build.gradle.kts）");
        Map<String, String> saved = setSwitches(Map.of(
                "lavaflow.validation", "true",
                "lavaflow.maxPassVertices", "7"));
        LavaFlowDevice device = null;
        LavaFlowGpuTexture color = null;
        LavaFlowGpuTexture depth = null;
        LavaFlowGpuTexture sampled = null;
        LavaFlowGpuSampler sampler = null;
        LavaFlowRenderPipeline pipeline = null;
        GpuTextureView colorView = null;
        GpuTextureView depthView = null;
        GpuTextureView sampledView = null;
        try {
            assumeTrue(SDL_Init(SDL_INIT_VIDEO), "SDL 视频子系统初始化失败");
            exposeVulkanLoaderToLwjgl();
            device = new LavaFlowDevice();
            LavaFlowVulkanContext context = device.context();
            CommandEncoderBackend encoder = device.createCommandEncoder();
            color = new LavaFlowGpuTexture(device, ATTACHMENT_USAGE, "geometry budget test color",
                    GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
            depth = new LavaFlowGpuTexture(device, ATTACHMENT_USAGE, "geometry budget test depth",
                    GpuFormat.D32_FLOAT, SIZE, SIZE, 1, 1);
            sampled = new LavaFlowGpuTexture(device, GpuTexture.USAGE_TEXTURE_BINDING,
                    "geometry budget test sampled", GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
            sampledView = device.createTextureView(sampled, 0, 1);
            sampler = (LavaFlowGpuSampler) device.createSampler(
                    AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
                    FilterMode.NEAREST, FilterMode.NEAREST, 1, OptionalDouble.empty());
            pipeline = (LavaFlowRenderPipeline) device.compilePipeline(createInfo()).finishCompile();
            colorView = device.createTextureView(color, 0, 1);
            depthView = device.createTextureView(depth, 0, 1);
            RenderPassLayout passLayout = RenderPassLayout.simple("lavaflow test",
                    GpuFormat.RGBA8_UNORM, 1, GpuFormat.D32_FLOAT);
            RenderPassDescriptor.Builder builder = RenderPassDescriptor.builder(
                    () -> "geometry budget positive", passLayout);
            builder.withAttachment(colorView, new Vector4f(0, 0, 0, 1));
            builder.withAttachment(depthView, 1.0f);
            RenderPassDescriptor descriptor = builder.build(new RenderPass.RenderArea(0, 0, SIZE, SIZE));
            RenderPassBackend pass = encoder.createRenderPass(descriptor);
            pass.setPipeline(pipeline);
            pass.setUniform(0, new TextureViewAndSampler(sampledView, sampler));

            long splitsBefore = LavaFlowFrameStats.passSplitsTotal();
            long geometryBefore = LavaFlowFrameStats.passGeometrySplitsTotal();
            long verticesBefore = LavaFlowFrameStats.passVerticesTotal();
            pass.draw(3, 1, 0, 0);
            pass.draw(3, 1, 0, 0);
            assertEquals(0, LavaFlowFrameStats.passSplitsTotal() - splitsBefore,
                    "6 个顶点还没超过预算 7，前两笔不拆");
            pass.draw(3, 1, 0, 0);
            assertEquals(1, LavaFlowFrameStats.passSplitsTotal() - splitsBefore,
                    "第三笔进来前累计 6、再加 3 超过 7，这一笔之前必须拆一次");
            assertEquals(1, LavaFlowFrameStats.passGeometrySplitsTotal() - geometryBefore,
                    "这笔拆分要记在几何预算账上，不能和采样转换拆分混成同一笔");
            // 顶点数在 submitRenderPass -> pass.end() 时入账，所以要在关闭通道之后再看。
            encoder.submitRenderPass();
            assertEquals(9, LavaFlowFrameStats.passVerticesTotal() - verticesBefore,
                    "三笔各 3 顶点，顶点统计不受拆通道影响");

            // 负面对照：把阈值调高到 1000，同样三笔、每笔 2 实例共 18 顶点，一次都不该拆。
            System.setProperty("lavaflow.maxPassVertices", "1000");
            RenderPassDescriptor.Builder controlBuilder = RenderPassDescriptor.builder(
                    () -> "geometry budget negative", passLayout);
            controlBuilder.withAttachment(colorView, new Vector4f(0, 0, 0, 1));
            controlBuilder.withAttachment(depthView, 1.0f);
            RenderPassDescriptor controlDescriptor =
                    controlBuilder.build(new RenderPass.RenderArea(0, 0, SIZE, SIZE));
            RenderPassBackend control = encoder.createRenderPass(controlDescriptor);
            control.setPipeline(pipeline);
            control.setUniform(0, new TextureViewAndSampler(sampledView, sampler));
            long controlSplitsBefore = LavaFlowFrameStats.passSplitsTotal();
            long controlGeometryBefore = LavaFlowFrameStats.passGeometrySplitsTotal();
            long controlVerticesBefore = LavaFlowFrameStats.passVerticesTotal();
            control.draw(3, 2, 0, 0);
            control.draw(3, 2, 0, 0);
            control.draw(3, 2, 0, 0);
            assertEquals(0, LavaFlowFrameStats.passSplitsTotal() - controlSplitsBefore,
                    "负面对照：18 顶点低于阈值 1000，不应拆通道");
            assertEquals(0, LavaFlowFrameStats.passGeometrySplitsTotal() - controlGeometryBefore,
                    "负面对照：几何预算计数也不应增加");
            encoder.submitRenderPass();
            assertEquals(18, LavaFlowFrameStats.passVerticesTotal() - controlVerticesBefore,
                    "2 实例的 3 顶点绘制要按 6 顶点计，三笔共 18");

            device.completePending();
            pipeline.close(); pipeline = null;
            sampledView.close(); sampledView = null;
            colorView.close(); colorView = null;
            depthView.close(); depthView = null;
            sampled.close(); sampled = null;
            sampler.close(); sampler = null;
            color.close(); color = null;
            depth.close(); depth = null;
            device.completePending();
            device.close(); device = null;

            assumeTrue(context.validationEnabled(),
                    "验证层没装上：回收阶段没人看，这条断言没有意义，跳过（CI 指名断言会揪出跳过）");
            assertTrue(context.validationMessages().isEmpty(),
                    () -> "几何预算拆通道路径（含回收全程）产生了验证层告警： "
                            + context.validationMessages());
        } finally {
            if (pipeline != null) pipeline.close();
            if (sampler != null) sampler.close();
            if (sampledView != null) sampledView.close();
            if (colorView != null) colorView.close();
            if (depthView != null) depthView.close();
            if (sampled != null) sampled.close();
            if (color != null) color.close();
            if (depth != null) depth.close();
            if (device != null) {
                device.completePending();
                device.close();
            }
            restore(saved);
            SDL_Quit();
        }
    }

    /**
     * 间接绘制的几何预算正负对照：纯间接参数缓冲走 host-visible 直写后，drawIndexedIndirect 能在
     * CPU 上读出每条的顶点数。预算 7 时三笔各 3 顶点的间接绘制在前两笔累计 6、第三笔进来前拆一次；
     * 阈值调到 1000 时同样三笔一次不拆。负面对照挡住“看不见间接顶点就永远不拆”的回归。
     */
    @Test
    void geometryBudgetSplitsIndirectDrawsWhoseParametersAreHostReadable() throws Exception {
        assumeTrue(displayAvailable(), "需要显示服务器才能初始化 SDL 视频子系统（本地可用 xvfb-run）");
        assertTrue(LavaFlowFrameStats.enabled(),
                "计数由 -Dlavaflow.frameStats=true 门控，关着时恒为 0，这条断言会空过；"
                        + "属性只能设在 minecraftTest 任务上（见 build.gradle.kts）");
        Map<String, String> saved = setSwitches(Map.of(
                "lavaflow.validation", "true",
                "lavaflow.maxPassVertices", "7"));
        LavaFlowDevice device = null;
        LavaFlowGpuTexture color = null;
        LavaFlowGpuTexture depth = null;
        LavaFlowGpuTexture sampled = null;
        LavaFlowGpuSampler sampler = null;
        LavaFlowRenderPipeline pipeline = null;
        GpuTextureView colorView = null;
        GpuTextureView depthView = null;
        GpuTextureView sampledView = null;
        GpuBuffer indices = null;
        LavaFlowGpuBuffer indirect = null;
        try {
            assumeTrue(SDL_Init(SDL_INIT_VIDEO), "SDL 视频子系统初始化失败");
            exposeVulkanLoaderToLwjgl();
            device = new LavaFlowDevice();
            LavaFlowVulkanContext context = device.context();
            CommandEncoderBackend encoder = device.createCommandEncoder();
            color = new LavaFlowGpuTexture(device, ATTACHMENT_USAGE, "indirect budget test color",
                    GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
            depth = new LavaFlowGpuTexture(device, ATTACHMENT_USAGE, "indirect budget test depth",
                    GpuFormat.D32_FLOAT, SIZE, SIZE, 1, 1);
            sampled = new LavaFlowGpuTexture(device, GpuTexture.USAGE_TEXTURE_BINDING,
                    "indirect budget test sampled", GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
            sampledView = device.createTextureView(sampled, 0, 1);
            sampler = (LavaFlowGpuSampler) device.createSampler(
                    AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
                    FilterMode.NEAREST, FilterMode.NEAREST, 1, OptionalDouble.empty());
            pipeline = (LavaFlowRenderPipeline) device.compilePipeline(createInfo()).finishCompile();
            colorView = device.createTextureView(color, 0, 1);
            depthView = device.createTextureView(depth, 0, 1);
            indices = device.createBuffer(() -> "indirect budget test indices", GpuBuffer.USAGE_INDEX, 64);
            int indirectUsage = GpuBuffer.USAGE_INDIRECT_PARAMETERS | GpuBuffer.USAGE_COPY_DST;
            // 显式 force=true：本用例固定覆盖“参数主机可读”的路径，不依赖 CI 设备是否 UMA；
            // UMA 默认路径由 MappedMemoryCoherenceTest 单独正负对照。
            indirect = new LavaFlowGpuBuffer(device, indirectUsage, 3 * 20, true);
            ByteBuffer commands = ByteBuffer.allocateDirect(3 * 20).order(ByteOrder.nativeOrder());
            for (int i = 0; i < 3; i++) {
                commands.putInt(3).putInt(1).putInt(0).putInt(0).putInt(0);
            }
            commands.flip();
            encoder.writeToBuffer(indirect.slice(0, 3 * 20), commands);
            assertTrue(indirect.hostAuthoritative(),
                    "纯间接参数直写成功后主机副本必须是权威来源，否则 CPU 读不到顶点数");

            RenderPassLayout passLayout = RenderPassLayout.simple("lavaflow test",
                    GpuFormat.RGBA8_UNORM, 1, GpuFormat.D32_FLOAT);
            RenderPass.RenderArea area = new RenderPass.RenderArea(0, 0, SIZE, SIZE);
            RenderPassDescriptor.Builder positiveBuilder = RenderPassDescriptor.builder(
                    () -> "indirect geometry budget positive", passLayout);
            positiveBuilder.withAttachment(colorView, new Vector4f(0, 0, 0, 1));
            positiveBuilder.withAttachment(depthView, 1.0f);
            RenderPassBackend pass = encoder.createRenderPass(positiveBuilder.build(area));
            pass.setPipeline(pipeline);
            pass.setUniform(0, new TextureViewAndSampler(sampledView, sampler));
            pass.setIndexBuffer(indices, IndexType.INT);

            long splitsBefore = LavaFlowFrameStats.passSplitsTotal();
            long geometryBefore = LavaFlowFrameStats.passGeometrySplitsTotal();
            long verticesBefore = LavaFlowFrameStats.passVerticesTotal();
            for (int i = 0; i < 3; i++) {
                pass.drawIndexedIndirect(indirect.slice(i * 20L, 20), 1);
            }
            assertEquals(1, LavaFlowFrameStats.passSplitsTotal() - splitsBefore,
                    "三笔各 3 顶点的间接绘制：前两笔 6 未超 7，第三笔前必须拆一次");
            assertEquals(1, LavaFlowFrameStats.passGeometrySplitsTotal() - geometryBefore,
                    "间接绘制的拆通道也要记在几何预算账上");
            encoder.submitRenderPass();
            assertEquals(9, LavaFlowFrameStats.passVerticesTotal() - verticesBefore,
                    "间接绘制的顶点数要按 indexCount×instanceCount 入账");

            System.setProperty("lavaflow.maxPassVertices", "1000");
            RenderPassDescriptor.Builder negativeBuilder = RenderPassDescriptor.builder(
                    () -> "indirect geometry budget negative", passLayout);
            negativeBuilder.withAttachment(colorView, new Vector4f(0, 0, 0, 1));
            negativeBuilder.withAttachment(depthView, 1.0f);
            RenderPassBackend control = encoder.createRenderPass(negativeBuilder.build(area));
            control.setPipeline(pipeline);
            control.setUniform(0, new TextureViewAndSampler(sampledView, sampler));
            control.setIndexBuffer(indices, IndexType.INT);
            long controlSplitsBefore = LavaFlowFrameStats.passSplitsTotal();
            long controlGeometryBefore = LavaFlowFrameStats.passGeometrySplitsTotal();
            long controlVerticesBefore = LavaFlowFrameStats.passVerticesTotal();
            for (int i = 0; i < 3; i++) {
                control.drawIndexedIndirect(indirect.slice(i * 20L, 20), 1);
            }
            assertEquals(0, LavaFlowFrameStats.passSplitsTotal() - controlSplitsBefore,
                    "负面对照：9 顶点低于阈值 1000，不应拆通道");
            assertEquals(0, LavaFlowFrameStats.passGeometrySplitsTotal() - controlGeometryBefore,
                    "负面对照：几何预算计数也不应增加");
            encoder.submitRenderPass();
            assertEquals(9, LavaFlowFrameStats.passVerticesTotal() - controlVerticesBefore,
                    "负面对照同样按 9 顶点入账");

            device.completePending();
            indirect.close(); indirect = null;
            indices.close(); indices = null;
            pipeline.close(); pipeline = null;
            sampledView.close(); sampledView = null;
            colorView.close(); colorView = null;
            depthView.close(); depthView = null;
            sampled.close(); sampled = null;
            sampler.close(); sampler = null;
            color.close(); color = null;
            depth.close(); depth = null;
            device.completePending();
            device.close(); device = null;

            assumeTrue(context.validationEnabled(),
                    "验证层没装上：回收阶段没人看，这条断言没有意义，跳过（CI 指名断言会揪出跳过）");
            assertTrue(context.validationMessages().isEmpty(),
                    () -> "间接绘制几何预算拆通道路径（含回收全程）产生了验证层告警： "
                            + context.validationMessages());
        } finally {
            if (indirect != null) indirect.close();
            if (indices != null) indices.close();
            if (pipeline != null) pipeline.close();
            if (sampler != null) sampler.close();
            if (sampledView != null) sampledView.close();
            if (colorView != null) colorView.close();
            if (depthView != null) depthView.close();
            if (sampled != null) sampled.close();
            if (color != null) color.close();
            if (depth != null) depth.close();
            if (device != null) {
                device.completePending();
                device.close();
            }
            restore(saved);
            SDL_Quit();
        }
    }

    /**
     * 真机 legacy 路径：新建纹理当附件的布局转换必须在 vkCmdBeginRenderPass 之前发出。
     *
     * <p>旧缺陷：createRenderPass 已把 renderPassOpen 置真但通道还没 begin，transitionTo 把这些
     * 转换排进"通道内"队列，通道内再也发不出去（flushPendingBarriersIn 在 dynamicRendering 下直接
     * 返回；legacy 下在 begun 通道内发 TOP_OF_PIPE / UNDEFINED 非法），并且晚于 initialLayout。
     * 这里断言：begin 一次、没有任何通道内屏障、两个队列都清空、实际布局已到附件布局、验证层无告警。
     */
    @Test
    void legacyFreshAttachmentsTransitionBeforeBegin() throws Exception {
        assumeTrue(displayAvailable(), "需要显示服务器才能初始化 SDL 视频子系统（本地可用 xvfb-run）");
        assertTrue(LavaFlowFrameStats.enabled(),
                "计数由 -Dlavaflow.frameStats=true 门控，关着时恒为 0，这条断言会空过");
        Map<String, String> saved = setSwitches(Map.of(
                "lavaflow.forceLegacyRenderPass", "true",
                "lavaflow.validation", "true"));
        LavaFlowDevice device = null;
        LavaFlowGpuTexture color = null;
        LavaFlowGpuTexture depth = null;
        LavaFlowRenderPipeline pipeline = null;
        GpuTextureView colorView = null;
        GpuTextureView depthView = null;
        try {
            assumeTrue(SDL_Init(SDL_INIT_VIDEO), "SDL 视频子系统初始化失败");
            exposeVulkanLoaderToLwjgl();
            device = new LavaFlowDevice();
            LavaFlowVulkanContext context = device.context();
            assertTrue(!context.dynamicRendering(),
                    "forceLegacyRenderPass 没生效：这条用例必须覆盖真机 legacy 路径");
            assumeTrue(context.validationEnabled(),
                    "lavaflow.validation 请求了但验证层没装上，断言没有意义");
            LavaFlowCommandEncoder encoder = (LavaFlowCommandEncoder) device.createCommandEncoder();
            color = new LavaFlowGpuTexture(device, ATTACHMENT_USAGE, "legacy timing color",
                    GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
            depth = new LavaFlowGpuTexture(device, ATTACHMENT_USAGE, "legacy timing depth",
                    GpuFormat.D32_FLOAT, SIZE, SIZE, 1, 1);
            pipeline = (LavaFlowRenderPipeline) device.compilePipeline(plainCreateInfo()).finishCompile();
            colorView = device.createTextureView(color, 0, 1);
            depthView = device.createTextureView(depth, 0, 1);

            RenderPassLayout passLayout = RenderPassLayout.simple("lavaflow test",
                    GpuFormat.RGBA8_UNORM, 1, GpuFormat.D32_FLOAT);
            RenderPassDescriptor.Builder builder = RenderPassDescriptor.builder(
                    () -> "legacy timing pass", passLayout);
            builder.withAttachment(colorView, new Vector4f(0, 0, 0, 1));
            builder.withAttachment(depthView, 1.0f);
            RenderPassDescriptor descriptor = builder.build(new RenderPass.RenderArea(0, 0, SIZE, SIZE));
            long invalidBefore = encoder.invalidInPassBarriersRecorded();
            long inPassBefore = encoder.inPassBarriersRecorded();
            long beginsBefore = encoder.passBeginCommands();

            RenderPassBackend pass = encoder.createRenderPass(descriptor);
            pass.setPipeline(pipeline);
            pass.draw(3, 1, 0, 0);
            encoder.submitRenderPass();

            assertEquals(1, encoder.passBeginCommands() - beginsBefore, "这一份通道只应真的 begin 一次");
            assertEquals(0, encoder.inPassBarriersRecorded() - inPassBefore,
                    "新建附件的布局转换必须在 begin 之前发完，通道内不应有屏障");
            assertEquals(0, encoder.invalidInPassBarriersRecorded() - invalidBefore,
                    "通道内不允许出现非法阶段/UNDEFINED 转换屏障");
            assertEquals(0, encoder.pendingTransitionsInCount(), "通道内队列应保持为空");
            assertEquals(0, encoder.pendingTransitionsOutCount(), "begin 前的转换应已全部发出");
            assertEquals(LavaFlowVk.colorAttachmentLayout(), color.layout(),
                    "颜色附件应在 begin 前转好布局");
            assertEquals(LavaFlowVk.depthAttachmentLayout(), depth.layout(),
                    "深度附件应在 begin 前转好布局");
            device.completePending();

            depthView.close(); depthView = null;
            colorView.close(); colorView = null;
            pipeline.close(); pipeline = null;
            depth.close(); depth = null;
            color.close(); color = null;
            device.completePending();
            device.close(); device = null;

            assertTrue(context.validationMessages().isEmpty(),
                    () -> "legacy 新建附件转换路径产生了验证层告警： " + context.validationMessages());
        } finally {
            if (pipeline != null) pipeline.close();
            if (colorView != null) colorView.close();
            if (depthView != null) depthView.close();
            if (color != null) color.close();
            if (depth != null) depth.close();
            if (device != null) {
                device.completePending();
                device.close();
            }
            restore(saved);
            SDL_Quit();
        }
    }

    /**
     * 挂起合并的正负对照：无转换/屏障时能续画（begin 命令不增加、mergeHits 增加）；下一份需要
     * 布局转换时必须先收掉挂起通道（begin 命令增加、mergeHits 不增加），不能恒合并或恒不合并。
     */
    @Test
    void legacyMergeContinuesOnlyWithoutPendingTransitionsOrBarriers() throws Exception {
        assumeTrue(displayAvailable(), "需要显示服务器才能初始化 SDL 视频子系统（本地可用 xvfb-run）");
        assertTrue(LavaFlowFrameStats.enabled(),
                "mergeHits 计数由 -Dlavaflow.frameStats=true 门控，关着时恒为 0，这条断言会空过");
        Map<String, String> saved = setSwitches(Map.of(
                "lavaflow.forceLegacyRenderPass", "true",
                "lavaflow.validation", "true"));
        LavaFlowDevice device = null;
        LavaFlowGpuTexture color = null;
        LavaFlowGpuTexture depth = null;
        LavaFlowGpuTexture sampledA = null;
        LavaFlowGpuTexture sampledB = null;
        LavaFlowGpuSampler sampler = null;
        LavaFlowRenderPipeline pipeline = null;
        GpuTextureView colorView = null;
        GpuTextureView depthView = null;
        GpuTextureView sampledAView = null;
        GpuTextureView sampledBView = null;
        try {
            assumeTrue(SDL_Init(SDL_INIT_VIDEO), "SDL 视频子系统初始化失败");
            exposeVulkanLoaderToLwjgl();
            device = new LavaFlowDevice();
            LavaFlowVulkanContext context = device.context();
            assertTrue(!context.dynamicRendering(), "forceLegacyRenderPass 没生效");
            assumeTrue(context.validationEnabled(),
                    "lavaflow.validation 请求了但验证层没装上，断言没有意义");
            LavaFlowCommandEncoder encoder = (LavaFlowCommandEncoder) device.createCommandEncoder();
            color = new LavaFlowGpuTexture(device, ATTACHMENT_USAGE, "legacy merge color",
                    GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
            depth = new LavaFlowGpuTexture(device, ATTACHMENT_USAGE, "legacy merge depth",
                    GpuFormat.D32_FLOAT, SIZE, SIZE, 1, 1);
            sampledA = new LavaFlowGpuTexture(device, GpuTexture.USAGE_TEXTURE_BINDING,
                    "legacy merge sampled A", GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
            sampledB = new LavaFlowGpuTexture(device, GpuTexture.USAGE_TEXTURE_BINDING,
                    "legacy merge sampled B", GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
            colorView = device.createTextureView(color, 0, 1);
            depthView = device.createTextureView(depth, 0, 1);
            sampledAView = device.createTextureView(sampledA, 0, 1);
            sampledBView = device.createTextureView(sampledB, 0, 1);
            sampler = (LavaFlowGpuSampler) device.createSampler(
                    AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
                    FilterMode.NEAREST, FilterMode.NEAREST, 1, OptionalDouble.empty());
            pipeline = (LavaFlowRenderPipeline) device.compilePipeline(createInfo()).finishCompile();
            RenderPassLayout passLayout = RenderPassLayout.simple("lavaflow test",
                    GpuFormat.RGBA8_UNORM, 1, GpuFormat.D32_FLOAT);
            RenderPass.RenderArea area = new RenderPass.RenderArea(0, 0, SIZE, SIZE);

            long beginsBefore = encoder.passBeginCommands();
            long mergesBefore = LavaFlowFrameStats.mergeHitsTotal();

            // 正面对照：A 画一笔，submitRenderPass 推迟结束（默认白名单里的模糊通道标签）。
            // 两段不能带清屏值：带清屏值会多出 CLEAR loadOp，A 与 B 的 render pass 句柄不同，
            // resumeIntoPass 就合不上——那验的是句柄不同，不是续画合并。
            RenderPassDescriptor.Builder aBuilder = RenderPassDescriptor.builder(
                    () -> "Post pass minecraft:blur/5", passLayout);
            aBuilder.withAttachment(colorView);
            aBuilder.withAttachment(depthView);
            RenderPassBackend a = encoder.createRenderPass(aBuilder.build(area));
            a.setPipeline(pipeline);
            a.setUniform(0, new TextureViewAndSampler(sampledAView, sampler));
            a.draw(3, 1, 0, 0);
            encoder.submitRenderPass();

            // B 同附件同区域、不带清屏、不触发转换/屏障：应接着 A 的物理通道续画，不重新 begin。
            RenderPassDescriptor.Builder bBuilder = RenderPassDescriptor.builder(
                    () -> "merge positive next", passLayout);
            bBuilder.withAttachment(colorView);
            bBuilder.withAttachment(depthView);
            RenderPassBackend b = encoder.createRenderPass(bBuilder.build(area));
            b.setPipeline(pipeline);
            b.setUniform(0, new TextureViewAndSampler(sampledAView, sampler));
            b.draw(3, 1, 0, 0);
            encoder.submitRenderPass();
            assertEquals(1, encoder.passBeginCommands() - beginsBefore,
                    "A begin 一次、B 续画不 begin");
            assertEquals(1, LavaFlowFrameStats.mergeHitsTotal() - mergesBefore,
                    "无转换/屏障的下一份通道应续画合并");
            assertEquals(0, encoder.invalidInPassBarriersRecorded(),
                    "正面对照不应产生任何非法通道内屏障");

            // 负面对照：C 再挂起一次，D 绑定新建采样纹理（必须布局转换）→ 合并必须先被收掉再重开。
            RenderPassDescriptor.Builder cBuilder = RenderPassDescriptor.builder(
                    () -> "Post pass minecraft:blur/5", passLayout);
            cBuilder.withAttachment(colorView);
            cBuilder.withAttachment(depthView);
            RenderPassBackend c = encoder.createRenderPass(cBuilder.build(area));
            c.setPipeline(pipeline);
            c.setUniform(0, new TextureViewAndSampler(sampledAView, sampler));
            c.draw(3, 1, 0, 0);
            encoder.submitRenderPass();
            assertEquals(2, encoder.passBeginCommands() - beginsBefore, "C 是新的一份通道，需要 begin");

            RenderPassDescriptor.Builder dBuilder = RenderPassDescriptor.builder(
                    () -> "merge negative next", passLayout);
            dBuilder.withAttachment(colorView);
            dBuilder.withAttachment(depthView);
            RenderPassBackend d = encoder.createRenderPass(dBuilder.build(area));
            d.setPipeline(pipeline);
            d.setUniform(0, new TextureViewAndSampler(sampledBView, sampler));
            d.draw(3, 1, 0, 0);
            encoder.submitRenderPass();
            assertEquals(3, encoder.passBeginCommands() - beginsBefore,
                    "D 有转换要发，挂起的 C 必须先收掉，D 重新 begin");
            assertEquals(1, LavaFlowFrameStats.mergeHitsTotal() - mergesBefore,
                    "有转换时不得续画合并（负面对照，证明不是恒合并）");
            assertEquals(0, encoder.invalidInPassBarriersRecorded(),
                    "负面对照的转换同样必须发生在 begin 之前");
            assertEquals(0, encoder.pendingTransitionsInCount(), "通道内队列应保持为空");
            assertEquals(0, encoder.pendingTransitionsOutCount(), "通道外转换应已及时发出");
            assertEquals(LavaFlowVk.sampledLayout(), sampledB.layout(),
                    "D 的新建采样纹理应在 D begin 前转成采样布局");
            device.completePending();

            sampledBView.close(); sampledBView = null;
            sampledAView.close(); sampledAView = null;
            depthView.close(); depthView = null;
            colorView.close(); colorView = null;
            pipeline.close(); pipeline = null;
            sampler.close(); sampler = null;
            sampledB.close(); sampledB = null;
            sampledA.close(); sampledA = null;
            depth.close(); depth = null;
            color.close(); color = null;
            device.completePending();
            device.close(); device = null;

            assertTrue(context.validationMessages().isEmpty(),
                    () -> "legacy 合并正负对照产生了验证层告警： " + context.validationMessages());
        } finally {
            if (pipeline != null) pipeline.close();
            if (sampler != null) sampler.close();
            if (sampledAView != null) sampledAView.close();
            if (sampledBView != null) sampledBView.close();
            if (colorView != null) colorView.close();
            if (depthView != null) depthView.close();
            if (sampledA != null) sampledA.close();
            if (sampledB != null) sampledB.close();
            if (color != null) color.close();
            if (depth != null) depth.close();
            if (device != null) {
                device.completePending();
                device.close();
            }
            restore(saved);
            SDL_Quit();
        }
    }

    /**
     * 兼容续画：上一份带清屏（CLEAR loadOp）、下一份没有清屏（LOAD loadOp），VkRenderPass 句柄不同
     * 但附件视图/格式相同，规格上两个 render pass 兼容，应当续画成功；换一张同格式纹理做附件则
     * 绝不能合并，否则会把几何画进错误的附件。
     */
    @Test
    void legacyMergeContinuesAcrossCompatibleLoadOpsButNotDifferentAttachments() throws Exception {
        assumeTrue(displayAvailable(), "需要显示服务器才能初始化 SDL 视频子系统（本地可用 xvfb-run）");
        assertTrue(LavaFlowFrameStats.enabled(),
                "mergeHits 计数由 -Dlavaflow.frameStats=true 门控，关着时恒为 0，这条断言会空过");
        Map<String, String> saved = setSwitches(Map.of(
                "lavaflow.forceLegacyRenderPass", "true",
                "lavaflow.validation", "true"));
        LavaFlowDevice device = null;
        LavaFlowGpuTexture color = null, depth = null, otherColor = null, otherDepth = null;
        LavaFlowGpuTexture sampled = null;
        LavaFlowGpuSampler sampler = null;
        LavaFlowRenderPipeline pipeline = null;
        GpuTextureView colorView = null, depthView = null, otherColorView = null, otherDepthView = null;
        GpuTextureView sampledView = null;
        try {
            assumeTrue(SDL_Init(SDL_INIT_VIDEO), "SDL 视频子系统初始化失败");
            exposeVulkanLoaderToLwjgl();
            device = new LavaFlowDevice();
            LavaFlowVulkanContext context = device.context();
            assertTrue(!context.dynamicRendering(), "forceLegacyRenderPass 没生效");
            assumeTrue(context.validationEnabled(),
                    "lavaflow.validation 请求了但验证层没装上，断言没有意义");
            LavaFlowCommandEncoder encoder = (LavaFlowCommandEncoder) device.createCommandEncoder();
            color = new LavaFlowGpuTexture(device, ATTACHMENT_USAGE, "legacy merge loadops color",
                    GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
            depth = new LavaFlowGpuTexture(device, ATTACHMENT_USAGE, "legacy merge loadops depth",
                    GpuFormat.D32_FLOAT, SIZE, SIZE, 1, 1);
            otherColor = new LavaFlowGpuTexture(device, ATTACHMENT_USAGE, "legacy merge other color",
                    GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
            otherDepth = new LavaFlowGpuTexture(device, ATTACHMENT_USAGE, "legacy merge other depth",
                    GpuFormat.D32_FLOAT, SIZE, SIZE, 1, 1);
            sampled = new LavaFlowGpuTexture(device, GpuTexture.USAGE_TEXTURE_BINDING,
                    "legacy merge loadops sampled", GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
            colorView = device.createTextureView(color, 0, 1);
            depthView = device.createTextureView(depth, 0, 1);
            otherColorView = device.createTextureView(otherColor, 0, 1);
            otherDepthView = device.createTextureView(otherDepth, 0, 1);
            sampledView = device.createTextureView(sampled, 0, 1);
            sampler = (LavaFlowGpuSampler) device.createSampler(
                    AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
                    FilterMode.NEAREST, FilterMode.NEAREST, 1, OptionalDouble.empty());
            pipeline = (LavaFlowRenderPipeline) device.compilePipeline(createInfo()).finishCompile();
            RenderPassLayout passLayout = RenderPassLayout.simple("lavaflow test",
                    GpuFormat.RGBA8_UNORM, 1, GpuFormat.D32_FLOAT);
            RenderPass.RenderArea area = new RenderPass.RenderArea(0, 0, SIZE, SIZE);

            long beginsBefore = encoder.passBeginCommands();
            long mergesBefore = LavaFlowFrameStats.mergeHitsTotal();

            // A：白名单通道 + 颜色/深度清屏（CLEAR loadOp），结束时挂起不结束。
            RenderPassDescriptor.Builder aBuilder = RenderPassDescriptor.builder(
                    () -> "Post pass minecraft:blur/5", passLayout);
            aBuilder.withAttachment(colorView, new Vector4f(0, 0, 0, 1));
            aBuilder.withAttachment(depthView, 1.0f);
            RenderPassBackend a = encoder.createRenderPass(aBuilder.build(area));
            a.setPipeline(pipeline);
            a.setUniform(0, new TextureViewAndSampler(sampledView, sampler));
            a.draw(3, 1, 0, 0);
            encoder.submitRenderPass();

            // B：同视图、无清屏（LOAD loadOp，VkRenderPass 句柄与 A 不同）→ 必须续画进 A。
            RenderPassDescriptor.Builder bBuilder = RenderPassDescriptor.builder(
                    () -> "merge loadops next", passLayout);
            bBuilder.withAttachment(colorView);
            bBuilder.withAttachment(depthView);
            RenderPassBackend b = encoder.createRenderPass(bBuilder.build(area));
            b.setPipeline(pipeline);
            b.setUniform(0, new TextureViewAndSampler(sampledView, sampler));
            b.draw(3, 1, 0, 0);
            encoder.submitRenderPass();
            assertEquals(1, encoder.passBeginCommands() - beginsBefore,
                    "A 与 B loadOp 不同但附件兼容：B 必须续画，不重新 begin");
            assertEquals(1, LavaFlowFrameStats.mergeHitsTotal() - mergesBefore,
                    "同附件同区域、下一份无清屏的兼容 render pass 应续画合并");
            assertEquals(0, encoder.invalidInPassBarriersRecorded(),
                    "兼容续画不应产生任何非法通道内屏障");

            // C：白名单通道、同附件、无清屏，挂起等下一份。
            RenderPassDescriptor.Builder cBuilder = RenderPassDescriptor.builder(
                    () -> "Post pass minecraft:blur/5", passLayout);
            cBuilder.withAttachment(colorView);
            cBuilder.withAttachment(depthView);
            RenderPassBackend c = encoder.createRenderPass(cBuilder.build(area));
            c.setPipeline(pipeline);
            c.setUniform(0, new TextureViewAndSampler(sampledView, sampler));
            c.draw(3, 1, 0, 0);
            encoder.submitRenderPass();

            // D：同格式但换了两张附件纹理 → 绝不能合并进 C，必须结束 C 后重新 begin。
            RenderPassDescriptor.Builder dBuilder = RenderPassDescriptor.builder(
                    () -> "merge different attachments next", passLayout);
            dBuilder.withAttachment(otherColorView);
            dBuilder.withAttachment(otherDepthView);
            RenderPassBackend d = encoder.createRenderPass(dBuilder.build(area));
            d.setPipeline(pipeline);
            d.setUniform(0, new TextureViewAndSampler(sampledView, sampler));
            d.draw(3, 1, 0, 0);
            encoder.submitRenderPass();
            assertEquals(3, encoder.passBeginCommands() - beginsBefore,
                    "A、C、D 各 begin 一次；B 续画 A 不 begin，D 附件不同不得续画 C");
            assertEquals(1, LavaFlowFrameStats.mergeHitsTotal() - mergesBefore,
                    "只有 B 续画成功，换附件纹理的 D 不得合并");
            assertEquals(0, encoder.invalidInPassBarriersRecorded(),
                    "负面对照不应产生任何非法通道内屏障");
            device.completePending();

            for (GpuTextureView v : new GpuTextureView[] {otherDepthView, otherColorView,
                    depthView, colorView, sampledView}) if (v != null) v.close();
            otherDepthView = otherColorView = depthView = colorView = sampledView = null;
            pipeline.close(); pipeline = null;
            sampler.close(); sampler = null;
            sampled.close(); sampled = null;
            otherDepth.close(); otherDepth = null;
            otherColor.close(); otherColor = null;
            depth.close(); depth = null;
            color.close(); color = null;
            device.completePending();
            device.close(); device = null;

            assertTrue(context.validationMessages().isEmpty(),
                    () -> "兼容续画/换附件负面对照产生了验证层告警： " + context.validationMessages());
        } finally {
            if (pipeline != null) pipeline.close();
            if (sampler != null) sampler.close();
            if (otherDepthView != null) otherDepthView.close();
            if (otherColorView != null) otherColorView.close();
            if (depthView != null) depthView.close();
            if (colorView != null) colorView.close();
            if (sampledView != null) sampledView.close();
            if (otherDepth != null) otherDepth.close();
            if (otherColor != null) otherColor.close();
            if (sampled != null) sampled.close();
            if (depth != null) depth.close();
            if (color != null) color.close();
            if (device != null) {
                device.completePending();
                device.close();
            }
            restore(saved);
            SDL_Quit();
        }
    }

    /**
     * begun 通道里调通道外命令（writeToBuffer -> vkCmdCopyBuffer、clearColorTexture ->
     * vkCmdClearColorImage）必须先结束通道、把命令录在通道外，再以 LOAD 续上：
     *   - 正面对照：每次调用各拆一次（passBeginCommands 每笔 +1），绘制继续，验证层无非法命令/布局告警；
     *   - 负面对照：同样的两笔绘制不给中间塞命令时不拆、只 begin 一次，证明上面不是恒拆。
     */
    @Test
    void legacyNonDrawCommandsInBegunPassEndAndResumeThePass() throws Exception {
        assumeTrue(displayAvailable(), "需要显示服务器才能初始化 SDL 视频子系统（本地可用 xvfb-run）");
        assertTrue(LavaFlowFrameStats.enabled(),
                "计数由 -Dlavaflow.frameStats=true 门控，关着时恒为 0，这条断言会空过");
        Map<String, String> saved = setSwitches(Map.of(
                "lavaflow.forceLegacyRenderPass", "true",
                "lavaflow.validation", "true"));
        LavaFlowDevice device = null;
        LavaFlowGpuTexture color = null;
        LavaFlowGpuTexture depth = null;
        LavaFlowGpuTexture clearTarget = null;
        LavaFlowGpuBuffer upload = null;
        LavaFlowRenderPipeline pipeline = null;
        GpuTextureView colorView = null;
        GpuTextureView depthView = null;
        GpuTextureView clearTargetView = null;
        try {
            assumeTrue(SDL_Init(SDL_INIT_VIDEO), "SDL 视频子系统初始化失败");
            exposeVulkanLoaderToLwjgl();
            device = new LavaFlowDevice();
            LavaFlowVulkanContext context = device.context();
            assertTrue(!context.dynamicRendering(),
                    "forceLegacyRenderPass 没生效：这条用例必须覆盖真机 legacy 路径");
            assumeTrue(context.validationEnabled(),
                    "lavaflow.validation 请求了但验证层没装上，断言没有意义");
            LavaFlowCommandEncoder encoder = (LavaFlowCommandEncoder) device.createCommandEncoder();
            color = new LavaFlowGpuTexture(device, ATTACHMENT_USAGE, "exclusive command color",
                    GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
            depth = new LavaFlowGpuTexture(device, ATTACHMENT_USAGE, "exclusive command depth",
                    GpuFormat.D32_FLOAT, SIZE, SIZE, 1, 1);
            clearTarget = new LavaFlowGpuTexture(device,
                    GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST,
                    "exclusive command clear target", GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
            clearTargetView = device.createTextureView(clearTarget, 0, 1);
            upload = new LavaFlowGpuBuffer(device,
                    GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, 64);
            pipeline = (LavaFlowRenderPipeline) device.compilePipeline(plainCreateInfo()).finishCompile();
            colorView = device.createTextureView(color, 0, 1);
            depthView = device.createTextureView(depth, 0, 1);
            RenderPassLayout passLayout = RenderPassLayout.simple("lavaflow test",
                    GpuFormat.RGBA8_UNORM, 1, GpuFormat.D32_FLOAT);
            RenderPass.RenderArea area = new RenderPass.RenderArea(0, 0, SIZE, SIZE);

            long splitsBefore = LavaFlowFrameStats.passSplitsTotal();
            long invalidBefore = encoder.invalidInPassBarriersRecorded();
            long beginsBefore = encoder.passBeginCommands();

            RenderPassDescriptor.Builder builder = RenderPassDescriptor.builder(
                    () -> "exclusive command positive", passLayout);
            builder.withAttachment(colorView, new Vector4f(0, 0, 0, 1));
            builder.withAttachment(depthView, 1.0f);
            RenderPassBackend pass = encoder.createRenderPass(builder.build(area));
            pass.setPipeline(pipeline);
            pass.draw(3, 1, 0, 0);
            assertEquals(1, encoder.passBeginCommands() - beginsBefore,
                    "第一笔绘制首次 begin");
            assertEquals(0, LavaFlowFrameStats.passSplitsTotal() - splitsBefore,
                    "尚未调通道外命令，不应拆通道");

            // 通道已 begin：writeToBuffer -> copyToBuffer 必须被挪到通道外
            ByteBuffer source = ByteBuffer.allocateDirect(32);
            for (int i = 0; i < 32; i++) source.put((byte) (i + 1));
            source.flip();
            encoder.writeToBuffer(upload.slice(0, 32), source);
            assertEquals(1, LavaFlowFrameStats.passSplitsTotal() - splitsBefore,
                    "begun 通道里的 writeToBuffer 必须拆一次通道");
            assertEquals(2, encoder.passBeginCommands() - beginsBefore,
                    "拆开后必须以 LOAD 重开通道（第二次 begin）");
            assertEquals(0, encoder.invalidInPassBarriersRecorded() - invalidBefore,
                    "通道外命令前后不得出现非法通道内屏障");

            // 同通道再调 clearColorTexture：同样必须通道外执行，再续上
            encoder.clearColorTexture(clearTarget, new Vector4f(1f, 0f, 0f, 1f));
            assertEquals(2, LavaFlowFrameStats.passSplitsTotal() - splitsBefore,
                    "begun 通道里的 clearColorTexture 也必须再拆一次");
            assertEquals(3, encoder.passBeginCommands() - beginsBefore,
                    "清屏完成后必须再次以 LOAD 重开通道（第三次 begin）");
            assertEquals(LavaFlowVk.sampledLayout(), clearTarget.effectiveLayout(),
                    "清屏后目标纹理应恢复到采样布局");

            // 续上的通道仍可继续绘制，且通道对象只结束一次
            pass.draw(3, 1, 0, 0);
            encoder.submitRenderPass();
            assertEquals(3, encoder.passBeginCommands() - beginsBefore,
                    "逻辑通道结束时不应再多 begin 一次（拆通道次数与物理 begin 次数对账）");

            // 负面对照：同样的两笔绘制，中间没有通道外命令，不应拆通道
            long controlSplitsBefore = LavaFlowFrameStats.passSplitsTotal();
            long controlBeginsBefore = encoder.passBeginCommands();
            RenderPassDescriptor.Builder controlBuilder = RenderPassDescriptor.builder(
                    () -> "exclusive command negative", passLayout);
            controlBuilder.withAttachment(colorView, new Vector4f(0, 0, 0, 1));
            controlBuilder.withAttachment(depthView, 1.0f);
            RenderPassBackend control = encoder.createRenderPass(controlBuilder.build(area));
            control.setPipeline(pipeline);
            control.draw(3, 1, 0, 0);
            control.draw(3, 1, 0, 0);
            encoder.submitRenderPass();
            assertEquals(0, LavaFlowFrameStats.passSplitsTotal() - controlSplitsBefore,
                    "负面对照：没有通道外命令时两笔绘制不应拆通道");
            assertEquals(1, encoder.passBeginCommands() - controlBeginsBefore,
                    "负面对照：整个通道只 begin 一次");

            device.completePending();
            clearTargetView.close(); clearTargetView = null;
            pipeline.close(); pipeline = null;
            upload.close(); upload = null;
            depthView.close(); depthView = null;
            colorView.close(); colorView = null;
            clearTarget.close(); clearTarget = null;
            depth.close(); depth = null;
            color.close(); color = null;
            device.completePending();
            device.close(); device = null;

            assertTrue(context.validationMessages().isEmpty(),
                    () -> "begun 通道内通道外命令的拆通道/续画路径产生了验证层告警： "
                            + context.validationMessages());
        } finally {
            if (pipeline != null) pipeline.close();
            if (upload != null) upload.close();
            if (clearTargetView != null) clearTargetView.close();
            if (colorView != null) colorView.close();
            if (depthView != null) depthView.close();
            if (clearTarget != null) clearTarget.close();
            if (color != null) color.close();
            if (depth != null) depth.close();
            if (device != null) {
                device.completePending();
                device.close();
            }
            restore(saved);
            SDL_Quit();
        }
    }

    private static CompiledRenderPipeline.CreateInfo plainCreateInfo() {
        return new CompiledRenderPipeline.CreateInfo(
                "legacy timing pass test",
                List.of(
                        new CompiledShader("vertex", "main",
                                LavaFlowShaderc.compile(VERTEX_SOURCE,
                                        shaderc_glsl_vertex_shader, "legacy-timing-vertex"),
                                ShaderType.VERTEX),
                        new CompiledShader("fragment", "main",
                                LavaFlowShaderc.compile(
                                        "#version 450\nlayout(location = 0) out vec4 outColor;\n"
                                                + "void main() { outColor = vec4(1.0); }",
                                        shaderc_glsl_fragment_shader, "legacy-timing-fragment"),
                                ShaderType.FRAGMENT)),
                List.of(),
                List.of(),
                List.of(),
                0,
                DepthStencilState.DEFAULT,
                PolygonMode.FILL,
                false,
                List.of(new ColorTargetState(Optional.empty(),
                        ColorTargetState.WRITE_ALL)),
                PrimitiveTopology.TRIANGLES,
                RenderPassLayout.simple("lavaflow test", GpuFormat.RGBA8_UNORM, 1,
                        GpuFormat.D32_FLOAT).subpass(0));
    }

    private static CompiledRenderPipeline.CreateInfo createInfo() {
        return new CompiledRenderPipeline.CreateInfo(
                "pass split test",
                List.of(
                        new CompiledShader("vertex", "main", 
                                        LavaFlowShaderc.compile(VERTEX_SOURCE,
                                                shaderc_glsl_vertex_shader, "pass-split-v"),
                                        ShaderType.VERTEX),
                        new CompiledShader("fragment", "main", 
                                        LavaFlowShaderc.compile(FRAGMENT_SOURCE,
                                                shaderc_glsl_fragment_shader, "pass-split-f"),
                                        ShaderType.FRAGMENT)),
                List.of(),   // no vertex buffers: the shaders read no attributes
                List.of(),   // no attribute bindings
                List.of(new CompiledRenderPipeline.CreateInfo.Uniform("tex", -1, 0, UniformType.COMBINED_IMAGE_SAMPLER, null)),
                0,           // push constants size
                DepthStencilState.DEFAULT,
                PolygonMode.FILL,
                false,       // cull
                List.of(new ColorTargetState(Optional.empty(),
                        ColorTargetState.WRITE_ALL)),
                PrimitiveTopology.TRIANGLES, RenderPassLayout.simple("lavaflow test", GpuFormat.RGBA8_UNORM, 1, GpuFormat.D32_FLOAT).subpass(0));
    }
}
