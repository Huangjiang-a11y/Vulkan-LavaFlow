package dev.lavaflow.minecraft.weather;

import java.util.Collection;

/**
 * 雨天天气渲染（{@code WeatherEffectRenderer}）的优化开关与状态。
 *
 * <p>纯逻辑放在这里、不引用任何 Minecraft 类：mixin 配置插件在游戏类加载前就要能调用它，
 * 单元测试也直接测这些规则。真正的顶点直写见 {@code LavaFlowWeatherWriter}，
 * 注入点见 {@code WeatherEffectRendererMixin}。
 *
 * <p>默认关闭，{@code -Dlavaflow.fastWeather=true} 手动开启；其他模组的 mixin 配置也声明了
 * {@code WeatherEffectRenderer} 时放弃注入，避免两边抢同一个方法。
 *
 * <p>开启后除了 CPU 侧顶点直写，还会按固定世界坐标抽样保留 {@code -Dlavaflow.fastWeatherKeep}
 * 百分比的雨/雪柱（默认 75），减少半透明混合的 GPU 填充量；设为 100 则不改观感、只省 CPU。
 */
public final class LavaFlowWeather {
    /** 手动开启开关：{@code -Dlavaflow.fastWeather=true}（缺省关闭）。 */
    public static final String ENABLE_PROPERTY = "lavaflow.fastWeather";
    /** 保留雨/雪柱的百分比 {@code 0..100}，缺省 75；100 表示不抽稀、观感与原来一致。 */
    public static final String KEEP_PROPERTY = "lavaflow.fastWeatherKeep";
    public static final int DEFAULT_KEEP_PERCENT = 75;

    /** 本模组注入的类；其他 mixin 配置也盯着它时由插件放弃注入，交给对方。 */
    private static final String[] MIXIN_TARGETS = {
            "net.minecraft.client.renderer.WeatherEffectRenderer",
    };

    private static volatile String status = "未加载";

    private LavaFlowWeather() {}

    /** 解析开关值：缺省关闭，只有 true/1/on/yes 才开启。 */
    public static boolean parseEnabled(String raw) {
        if (raw == null) return false;
        String value = raw.trim();
        return value.equalsIgnoreCase("true") || value.equals("1")
                || value.equalsIgnoreCase("on") || value.equalsIgnoreCase("yes");
    }

    public static boolean propertyEnabled() {
        return parseEnabled(System.getProperty(ENABLE_PROPERTY));
    }

    /** 解析保留百分比：缺省 75，非法值回退缺省，越界夹到 0..100。 */
    public static int parseKeepPercent(String raw) {
        if (raw == null) return DEFAULT_KEEP_PERCENT;
        String value = raw.trim();
        if (value.isEmpty()) return DEFAULT_KEEP_PERCENT;
        try {
            int percent = Integer.parseInt(value);
            if (percent < 0) return 0;
            if (percent > 100) return 100;
            return percent;
        } catch (NumberFormatException ignored) {
            return DEFAULT_KEEP_PERCENT;
        }
    }

    public static int keepPercent() {
        return parseKeepPercent(System.getProperty(KEEP_PROPERTY));
    }

    /**
     * 该柱是否保留：按固定世界坐标 (x, z) 哈希抽样，与相机位置无关，所以每根柱要么一直在、
     * 要么一直不在，不会随相机移动闪烁；同一格子的雨柱和雪柱结果也一致。
     */
    public static boolean keepColumn(int x, int z, int percent) {
        if (percent >= 100) return true;
        if (percent <= 0) return false;
        int hash = x * 374761393 + z * 668265263;
        hash = (hash ^ (hash >>> 13)) * 1274126177;
        hash ^= hash >>> 16;
        return Integer.remainderUnsigned(hash, 100) < percent;
    }

    /**
     * 其他 mixin 配置声明的目标类里，有没有我们即将注入的 {@code WeatherEffectRenderer}。
     * 有就返回命中的类名，让插件放弃注入；只按类判断，宁可少优化也不和别人的注入抢同一个方法。
     */
    public static String conflictWith(Collection<String> otherTargets) {
        if (otherTargets == null) return null;
        for (String target : otherTargets) {
            if (target == null) continue;
            String normalized = target.replace('/', '.');
            for (String mine : MIXIN_TARGETS) {
                if (mine.equals(normalized) || normalized.startsWith(mine + "$")) return mine;
            }
        }
        return null;
    }

    public static void setStatus(String value) {
        status = value;
    }

    public static String status() {
        return status;
    }
}
