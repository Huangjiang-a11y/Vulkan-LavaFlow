package dev.lavaflow.minecraft.weather;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 雨天优化 mixin 的真正取消条件：默认关闭、disable 开关与目标冲突。 */
class LavaFlowWeatherMixinPluginTest {
    private String oldFastWeather;
    private String oldDisable;
    private String oldKeep;

    @BeforeEach
    void saveProperties() {
        oldFastWeather = System.getProperty(LavaFlowWeather.ENABLE_PROPERTY);
        oldDisable = System.getProperty("lavaflow.disable");
        oldKeep = System.getProperty("lavaflow.fastWeatherKeep");
        System.clearProperty(LavaFlowWeather.ENABLE_PROPERTY);
        System.clearProperty("lavaflow.disable");
        System.clearProperty("lavaflow.fastWeatherKeep");
    }

    @AfterEach
    void restoreProperties() {
        restore(LavaFlowWeather.ENABLE_PROPERTY, oldFastWeather);
        restore("lavaflow.disable", oldDisable);
        restore("lavaflow.fastWeatherKeep", oldKeep);
    }

    private static void restore(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }

    private static LavaFlowWeatherMixinPlugin load() {
        LavaFlowWeatherMixinPlugin plugin = new LavaFlowWeatherMixinPlugin();
        plugin.onLoad("dev.lavaflow.minecraft.mixin");
        return plugin;
    }

    @Test
    void defaultOffReturnsNoMixinsAndDoesNotApply() {
        LavaFlowWeatherMixinPlugin plugin = load();
        assertTrue(plugin.getMixins().isEmpty(), "default off must not load the weather mixin");
        assertFalse(plugin.shouldApplyMixin("net.minecraft.client.renderer.WeatherEffectRenderer",
                "dev.lavaflow.minecraft.mixin.WeatherEffectRendererMixin"));
        assertEquals("关（默认；-Dlavaflow.fastWeather=true 开启）", LavaFlowWeather.status());
    }

    @Test
    void disablePropertyAlsoReturnsNoMixins() {
        System.setProperty(LavaFlowWeather.ENABLE_PROPERTY, "true");
        System.setProperty("lavaflow.disable", "true");
        LavaFlowWeatherMixinPlugin plugin = load();
        assertTrue(plugin.getMixins().isEmpty());
        assertFalse(plugin.shouldApplyMixin("net.minecraft.client.renderer.WeatherEffectRenderer",
                "dev.lavaflow.minecraft.mixin.WeatherEffectRendererMixin"));
    }

    @Test
    void enabledWithoutConflictReturnsWeatherMixin() {
        System.setProperty(LavaFlowWeather.ENABLE_PROPERTY, "true");
        System.setProperty("lavaflow.fastWeatherKeep", "10");
        LavaFlowWeatherMixinPlugin plugin = load();
        plugin.acceptTargets(Set.of(), Set.of("net.minecraft.client.renderer.GameRenderer"));
        assertEquals(List.of("WeatherEffectRendererMixin"), plugin.getMixins());
        assertTrue(plugin.shouldApplyMixin("net.minecraft.client.renderer.WeatherEffectRenderer",
                "dev.lavaflow.minecraft.mixin.WeatherEffectRendererMixin"));
        assertEquals("开（保留雨柱 80%）", LavaFlowWeather.status(),
                "保留比例固定 80，忽略 fastWeatherKeep 参数");
    }

    @Test
    void conflictWithWeatherRendererCancelsMixins() {
        System.setProperty(LavaFlowWeather.ENABLE_PROPERTY, "true");
        LavaFlowWeatherMixinPlugin plugin = load();
        plugin.acceptTargets(Set.of(),
                Set.of("net.minecraft.client.renderer.WeatherEffectRenderer"));
        assertTrue(plugin.getMixins().isEmpty(), "conflict must cancel mixins before postInitialise");
        assertFalse(plugin.shouldApplyMixin("net.minecraft.client.renderer.WeatherEffectRenderer",
                "dev.lavaflow.minecraft.mixin.WeatherEffectRendererMixin"));
        assertEquals("关（其他模组已注入 net.minecraft.client.renderer.WeatherEffectRenderer）",
                LavaFlowWeather.status());
    }
}
