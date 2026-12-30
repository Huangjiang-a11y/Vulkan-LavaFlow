package dev.lavaflow.minecraft.shadow;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 阴影优化 mixin 的真正取消条件：默认关闭、disable 开关与目标冲突。 */
class LavaFlowShadowMixinPluginTest {
    private String oldFastShadow;
    private String oldDisable;

    @BeforeEach
    void saveProperties() {
        oldFastShadow = System.getProperty(LavaFlowShadow.ENABLE_PROPERTY);
        oldDisable = System.getProperty("lavaflow.disable");
        System.clearProperty(LavaFlowShadow.ENABLE_PROPERTY);
        System.clearProperty("lavaflow.disable");
    }

    @AfterEach
    void restoreProperties() {
        restore(LavaFlowShadow.ENABLE_PROPERTY, oldFastShadow);
        restore("lavaflow.disable", oldDisable);
    }

    private static void restore(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }

    private static LavaFlowShadowMixinPlugin load() {
        LavaFlowShadowMixinPlugin plugin = new LavaFlowShadowMixinPlugin();
        plugin.onLoad("dev.lavaflow.minecraft.mixin");
        return plugin;
    }

    @Test
    void defaultOffReturnsNoMixinsAndDoesNotApply() {
        LavaFlowShadowMixinPlugin plugin = load();
        assertTrue(plugin.getMixins().isEmpty(), "default off must not load the shadow mixin");
        assertFalse(plugin.shouldApplyMixin("net.minecraft.client.renderer.feature.ShadowFeatureRenderer",
                "dev.lavaflow.minecraft.mixin.ShadowFeatureRendererMixin"));
        assertEquals("关（默认；-Dlavaflow.fastShadow=true 开启）", LavaFlowShadow.status());
    }

    @Test
    void disablePropertyAlsoReturnsNoMixins() {
        System.setProperty(LavaFlowShadow.ENABLE_PROPERTY, "true");
        System.setProperty("lavaflow.disable", "true");
        LavaFlowShadowMixinPlugin plugin = load();
        assertTrue(plugin.getMixins().isEmpty());
        assertFalse(plugin.shouldApplyMixin("net.minecraft.client.renderer.feature.ShadowFeatureRenderer",
                "dev.lavaflow.minecraft.mixin.ShadowFeatureRendererMixin"));
    }

    @Test
    void enabledWithoutConflictReturnsShadowMixin() {
        System.setProperty(LavaFlowShadow.ENABLE_PROPERTY, "true");
        LavaFlowShadowMixinPlugin plugin = load();
        plugin.acceptTargets(Set.of(), Set.of("net.minecraft.client.renderer.WeatherEffectRenderer"));
        assertEquals(List.of("ShadowFeatureRendererMixin"), plugin.getMixins());
        assertTrue(plugin.shouldApplyMixin("net.minecraft.client.renderer.feature.ShadowFeatureRenderer",
                "dev.lavaflow.minecraft.mixin.ShadowFeatureRendererMixin"));
        assertEquals("开", LavaFlowShadow.status());
    }

    @Test
    void conflictWithShadowRendererCancelsMixins() {
        System.setProperty(LavaFlowShadow.ENABLE_PROPERTY, "true");
        LavaFlowShadowMixinPlugin plugin = load();
        plugin.acceptTargets(Set.of(),
                Set.of("net.minecraft.client.renderer.feature.ShadowFeatureRenderer"));
        assertTrue(plugin.getMixins().isEmpty(), "conflict must cancel mixins before postInitialise");
        assertFalse(plugin.shouldApplyMixin("net.minecraft.client.renderer.feature.ShadowFeatureRenderer",
                "dev.lavaflow.minecraft.mixin.ShadowFeatureRendererMixin"));
        assertEquals("关（其他模组已注入 net.minecraft.client.renderer.feature.ShadowFeatureRenderer）",
                LavaFlowShadow.status());
    }
}
