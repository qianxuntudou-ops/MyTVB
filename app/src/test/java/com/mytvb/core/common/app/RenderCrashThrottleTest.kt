package com.mytvb.core.common.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 渲染进程崩溃限次器行为基线：窗口内限次重建、超窗重新计数、边界落同一窗。
 */
class RenderCrashThrottleTest {

    /** 默认参数（30s 窗口 / 上限 2 次）：窗口内前两次放行，第三次起拒绝。 */
    @Test
    fun firstTwoRebuildsAllowedThenRejectedWithinWindow() {
        val throttle = RenderCrashThrottle()
        assertTrue(throttle.record(1_000))
        assertTrue(throttle.record(5_000))
        assertFalse(throttle.record(9_000))
        assertFalse(throttle.record(10_000))
    }

    /** 超过窗口后窗口重置、计数清零，重新放行。 */
    @Test
    fun counterResetsAfterWindowElapses() {
        val throttle = RenderCrashThrottle()
        assertTrue(throttle.record(0))
        assertTrue(throttle.record(1_000))
        assertFalse(throttle.record(2_000))
        assertTrue(throttle.record(31_001))
    }

    /** 刚好落在 windowMs 边界（间隔 == windowMs）仍算同一窗口，不重置；超过后才重新计数。 */
    @Test
    fun boundaryTimestampStillCountsIntoSameWindow() {
        val throttle = RenderCrashThrottle(windowMs = 1_000, maxRebuilds = 1)
        assertTrue(throttle.record(0))
        assertFalse(throttle.record(1_000))
        assertTrue(throttle.record(1_001))
    }

    /** 自定义 windowMs / maxRebuilds 均生效。 */
    @Test
    fun customWindowAndLimitRespected() {
        val throttle = RenderCrashThrottle(windowMs = 1_000, maxRebuilds = 1)
        assertTrue(throttle.record(0))
        assertFalse(throttle.record(500))
    }
}
