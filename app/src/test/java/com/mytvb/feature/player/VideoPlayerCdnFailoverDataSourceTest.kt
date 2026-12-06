package com.mytvb.feature.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VideoPlayerCdnFailoverDataSource 的 JVM 可测部分：
 * - rotate 续传的 Range 数学（position 累加 / 确定长度扣减 / UNSET 透传）；
 * - state 的 rotate 请求标志语义（置位一次消费一次，不依赖 Uri）。
 * 连接切换全流程依赖 android.net.Uri（JVM 为 stub），由 MuMu 实测覆盖
 * （debug 包临时调高 CdnProfile.MARGIN_STARVING 验证 cdn_rotate 全链）。
 */
class VideoPlayerCdnFailoverDataSourceTest {

    // ===== Range 续传数学 =====

    @Test
    fun `rotated range advances position by bytes read`() {
        val (position, length) = computeRotatedRange(
            position = 1_000_000L, length = 5_000_000L, bytesSinceOpen = 1_200_000L
        )
        assertEquals(2_200_000L, position)
        assertEquals(3_800_000L, length)
    }

    @Test
    fun `rotated range passes unset length through`() {
        // 负值（LENGTH_UNSET 语义）透传：读到资源尾的请求换线后仍读到尾
        val unsetLength = Long.MIN_VALUE + 1
        val (position, length) = computeRotatedRange(
            position = 500L, length = unsetLength, bytesSinceOpen = 3_000L
        )
        assertEquals(3_500L, position)
        assertEquals(unsetLength, length)
    }

    @Test
    fun `rotated range at chunk boundary keeps zero remaining`() {
        val (position, length) = computeRotatedRange(
            position = 100L, length = 1_000L, bytesSinceOpen = 1_000L
        )
        assertEquals(1_100L, position)
        assertEquals(0L, length)
    }

    // ===== 吞吐窗口结算决策（小窗保留合并，不再丢弃塌方样本）=====

    @Test
    fun `settle action waits for full window`() {
        // 窗口满 5s 但字节不足 256KB：不丢弃不清零，保留累计等下一拍合并结算
        assertEquals(
            SettleAction.NONE,
            settleAction(windowMs = 5_000L, bytes = 100 * 1024L, force = false)
        )
    }

    @Test
    fun `settle action reports full window`() {
        // 窗口满 5s 且字节达 256KB：常规稳态样本，照常上报
        assertEquals(
            SettleAction.REPORT,
            settleAction(windowMs = 5_000L, bytes = 300 * 1024L, force = false)
        )
    }

    @Test
    fun `settle action force reports`() {
        // close / rotate 收尾的 force：只豁免"满 5s"的时长门槛，字节达 256KB 照常上报
        assertEquals(
            SettleAction.REPORT,
            settleAction(windowMs = 1_000L, bytes = 300 * 1024L, force = true)
        )
    }

    @Test
    fun `settle action force skips tiny residue`() {
        // force 不豁免字节门槛：极短小残片（1s + 10KB）速率估计噪声大，不上报
        assertEquals(
            SettleAction.NONE,
            settleAction(windowMs = 1_000L, bytes = 10 * 1024L, force = true)
        )
    }

    @Test
    fun `settle action floor at 30s regardless of bytes`() {
        // 极慢节点 30s 强制结算兜底，防止吞吐塌方样本被无限推迟
        assertEquals(
            SettleAction.REPORT,
            settleAction(windowMs = 30_000L, bytes = 10 * 1024L, force = false)
        )
    }

    // ===== rotate 请求标志语义 =====

    @Test
    fun `rotate request consumed exactly once`() {
        val state = VideoPlayerCdnFailoverState(candidates = emptyList())
        assertFalse(state.isRotatePending())
        assertFalse(state.consumeRotateRequest())

        state.requestRotate()
        assertTrue(state.isRotatePending())
        assertTrue("首次消费返回 true", state.consumeRotateRequest())
        assertFalse("标志已清，重复消费返回 false", state.consumeRotateRequest())
        assertFalse(state.isRotatePending())
    }

    // ===== 字节到达新鲜度（首帧看门狗判因的数据源）=====

    @Test
    fun `recent bytes only counts streams that actually received data`() {
        var nowMs = 1_000L
        val state = VideoPlayerCdnFailoverState(candidates = emptyList(), clock = { nowMs })
        assertFalse("未 open 的流不算有数据", state.hasRecentBytes(1_000L))
        assertEquals(0L, state.lastByteAtElapsedMs())

        state.markPreferred(0)
        assertFalse("open 过但从未收到字节也不算", state.hasRecentBytes(1_000L))

        state.markBytesReceived()
        assertTrue(state.hasRecentBytes(1_000L))
        assertEquals(1_000L, state.lastByteAtElapsedMs())

        nowMs += 2_000L
        assertFalse("超过窗口没有新字节 = 断粮", state.hasRecentBytes(1_000L))

        nowMs += 5_000L
        state.markBytesReceived()
        assertEquals("最近一次到达时刻随之更新", 8_000L, state.lastByteAtElapsedMs())
    }

    @Test
    fun `last byte time of an unopened stream stays zero`() {
        val state = VideoPlayerCdnFailoverState(candidates = emptyList(), clock = { 5_000L })
        // 字节打点先于 markPreferred 不会让未 open 的流"看起来有数据"
        state.markBytesReceived()
        assertEquals(0L, state.lastByteAtElapsedMs())
        assertFalse(state.hasRecentBytes(10_000L))
    }
}
