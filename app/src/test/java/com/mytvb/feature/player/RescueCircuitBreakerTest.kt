package com.mytvb.feature.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 首帧超时救援熔断器：同一次观看意图内最多放行 N 次，用尽后停手，复位后重新放行。
 * 背景：峰米 4K AV1 续播首帧 2.6s 略超 2.5s 看门狗，"超时→换线→超时→刷新"连触发 6 次。
 */
class RescueCircuitBreakerTest {

    @Test
    fun `allows up to max rescues then opens`() {
        val breaker = PlaybackFallbackController.RescueCircuitBreaker(maxRescues = 2)
        assertTrue(breaker.tryAcquire())
        assertTrue(breaker.tryAcquire())
        assertFalse("第 3 次必须被拒：继续换线只会反复丢掉已下载的数据", breaker.tryAcquire())
        assertFalse("熔断后持续拒绝", breaker.tryAcquire())
        assertEquals(2, breaker.count())
    }

    @Test
    fun `reset reopens the circuit for the next video`() {
        val breaker = PlaybackFallbackController.RescueCircuitBreaker(maxRescues = 1)
        assertTrue(breaker.tryAcquire())
        assertFalse(breaker.tryAcquire())
        breaker.reset()
        assertTrue("切视频后配额复位", breaker.tryAcquire())
        assertEquals(1, breaker.count())
    }

    @Test
    fun `zero max never allows a rescue`() {
        val breaker = PlaybackFallbackController.RescueCircuitBreaker(maxRescues = 0)
        assertFalse(breaker.tryAcquire())
        assertEquals(0, breaker.count())
    }
}
