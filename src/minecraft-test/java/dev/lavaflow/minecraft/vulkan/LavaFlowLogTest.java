package dev.lavaflow.minecraft.vulkan;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Boolean switches must tolerate launchers that fold another JVM argument into the same -D value. */
class LavaFlowLogTest {
    @Test
    void appendedArgumentStillEnablesTheFlag() {
        String key = "lavaflow.testFlag";
        try {
            System.setProperty(key, "true");
            assertTrue(LavaFlowLog.flag(key), "整值 true 必须判为开");
            System.setProperty(key, "true\n-Dlavaflow.mergeCandidates=true");
            assertTrue(LavaFlowLog.flag(key), "启动器拼进来的换行与后续参数不能让已开的开关静默失效");
            System.setProperty(key, "\n-Dlavaflow.mergeCandidates=true");
            assertTrue(LavaFlowLog.flag(key), "值里出现 true 时与 mergeCandidates 的处理保持一致");
            System.setProperty(key, "true\n-Dlavaflow.other=true");
            assertTrue(LavaFlowLog.flagDefaultTrue(key), "默认开的开关遇到 true 后面拼参数仍应保持开");
            System.clearProperty(key);
            assertTrue(LavaFlowLog.flagDefaultTrue(key), "默认开的开关未设置时必须保持开");
        } finally {
            System.clearProperty(key);
        }
    }

    @Test
    void falseOrMissingIsOff() {
        String key = "lavaflow.testFlag";
        try {
            System.clearProperty(key);
            assertFalse(LavaFlowLog.flag(key), "未设置必须是关");
            System.setProperty(key, "false");
            assertFalse(LavaFlowLog.flag(key), "false 必须是关");
            System.setProperty(key, "false\n-Dlavaflow.other=true");
            assertFalse(LavaFlowLog.flagDefaultTrue(key), "默认开的开关写成 false 后拼参数也必须能关掉");
        } finally {
            System.clearProperty(key);
        }
    }
}
