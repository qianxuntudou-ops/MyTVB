package com.mytvb

import org.junit.Assume

/**
 * 会真网连接的探针测试的统一门控。
 * 单元测试默认绝不联网；只有显式设置环境变量 MYTVB_NET_PROBE=true（或系统属性 mytvb.netProbe=true）时才运行。
 * 在 @Before 或联网方法开头调用 [assumeEnabled]，默认路径下抛 AssumptionViolatedException，该测试记为跳过。
 * 两个通道都保留：Gradle 的 -D 默认不会传到测试 JVM（环境变量会继承），真网验证时优先用环境变量。
 */
object NetProbeGuard {
    fun assumeEnabled() {
        Assume.assumeTrue("联网探针默认不运行；确需真网验证时设置 MYTVB_NET_PROBE=true", enabled)
    }

    private val enabled: Boolean
        get() = probeFlag(System.getenv("MYTVB_NET_PROBE")) ||
            probeFlag(System.getProperty("mytvb.netProbe"))

    private fun probeFlag(raw: String?): Boolean = raw == "true" || raw == "1"
}
