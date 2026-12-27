package dev.lavaflow.minecraft.weather;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 雨天优化开关、保留比例与目标冲突判断的纯逻辑测试。 */
class LavaFlowWeatherTest {
    @Test
    void switchDefaultsToOffAndAcceptsExplicitOnSpellings() {
        assertFalse(LavaFlowWeather.parseEnabled(null));
        assertFalse(LavaFlowWeather.parseEnabled(""));
        assertFalse(LavaFlowWeather.parseEnabled("false"));
        assertFalse(LavaFlowWeather.parseEnabled("0"));
        assertFalse(LavaFlowWeather.parseEnabled("off"));
        assertTrue(LavaFlowWeather.parseEnabled("true"));
        assertTrue(LavaFlowWeather.parseEnabled(" TRUE "));
        assertTrue(LavaFlowWeather.parseEnabled("1"));
        assertTrue(LavaFlowWeather.parseEnabled("on"));
        assertTrue(LavaFlowWeather.parseEnabled("Yes"));
    }

    @Test
    void keepPercentIsFixedAtEighty() {
        assertEquals(80, LavaFlowWeather.KEEP_PERCENT);
        String old = System.getProperty("lavaflow.fastWeatherKeep");
        try {
            System.setProperty("lavaflow.fastWeatherKeep", "10");
            assertEquals(80, LavaFlowWeather.KEEP_PERCENT, "保留比例固定 80，不读取该参数");
        } finally {
            if (old == null) System.clearProperty("lavaflow.fastWeatherKeep");
            else System.setProperty("lavaflow.fastWeatherKeep", old);
        }
    }

    @Test
    void keepColumnBoundariesAndUniformSampling() {
        assertTrue(LavaFlowWeather.keepColumn(0, 0, 100));
        assertTrue(LavaFlowWeather.keepColumn(Integer.MIN_VALUE, Integer.MAX_VALUE, 100));
        assertFalse(LavaFlowWeather.keepColumn(0, 0, 0));
        assertFalse(LavaFlowWeather.keepColumn(123, -456, 0));

        int kept50 = 0;
        int kept80 = 0;
        int total = 0;
        for (int z = -10; z <= 10; z++) {
            for (int x = -10; x <= 10; x++) {
                boolean first = LavaFlowWeather.keepColumn(x, z, 50);
                assertEquals(first, LavaFlowWeather.keepColumn(x, z, 50), "抽样必须对同一坐标稳定");
                if (first) kept50++;
                if (LavaFlowWeather.keepColumn(x, z, LavaFlowWeather.KEEP_PERCENT)) kept80++;
                total++;
            }
        }
        assertEquals(441, total);
        assertTrue(kept50 > 100 && kept50 < 341, "50% 抽样既不能全留也不能全删，实际=" + kept50);
        assertTrue(kept80 > 300 && kept80 < 400, "80% 抽样应接近五分之四，实际=" + kept80);
        assertTrue(kept80 > kept50, "保留比例越高留下的柱必须越多");
    }

    @Test
    void conflictDetectsOtherModsTargetingWeatherRenderer() {
        assertNull(LavaFlowWeather.conflictWith(null));
        assertNull(LavaFlowWeather.conflictWith(List.of()));
        assertNull(LavaFlowWeather.conflictWith(List.of("net.minecraft.client.renderer.GameRenderer",
                "com.example.UnrelatedMixin")));
        assertNull(LavaFlowWeather.conflictWith(List.of("net.minecraft.client.renderer.state.level.WeatherRenderState")),
                "WeatherRenderState 是另一个类，不会和 WeatherEffectRenderer 的注入冲突");
        assertEquals("net.minecraft.client.renderer.WeatherEffectRenderer",
                LavaFlowWeather.conflictWith(List.of("net.minecraft.client.renderer.GameRenderer",
                        "net.minecraft.client.renderer.WeatherEffectRenderer")));
        assertEquals("net.minecraft.client.renderer.WeatherEffectRenderer",
                LavaFlowWeather.conflictWith(List.of("net/minecraft/client/renderer/WeatherEffectRenderer")));
        assertEquals("net.minecraft.client.renderer.WeatherEffectRenderer",
                LavaFlowWeather.conflictWith(List.of(
                        "net.minecraft.client.renderer.WeatherEffectRenderer$ColumnInstance")),
                "内部类也属于同一个天气渲染器");
    }
}
