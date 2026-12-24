package com.mytvb.feature.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito
import org.mockito.Mockito.times
import org.mockito.Mockito.verify

/**
 * issue#203①：分 P 播放首段弹幕请求失败（gateway 多级兜底全失败返回 null）的恢复路径。
 *
 * 验证三类行为：
 * 1. 首段请求失败按 on-demand 分段路径同款模式 delay(2000) 重试一次；
 * 2. 失败态不落账（loaded/published 不记录、不发布空 replace），位置回调可自动重拉恢复开关；
 * 3. 真空段（请求成功但空 proto）仍照常落账终止重试，不产生重复网络请求。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DanmakuFirstSegmentLoadRetryTest {

    private val mainDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun firstSegmentFailure_retriesOnce_doesNotFinalize_andRecoversOnPositionRetry() = runTest {
        val cid = 88001L
        val aid = 88001L
        val gateway = Mockito.mock(VideoPlayerPlayInfoGateway::class.java)
        val context = FakeDanmakuContext(cid, aid)
        val controller = DanmakuPlaybackController(
            playInfoGateway = gateway,
            scope = CoroutineScope(backgroundScope.coroutineContext),
            context = context
        )
        stubViewRequest(gateway, null)
        Mockito.`when`(
            gateway.requestDanmakuSegmentBytes(anyLong(), anyLong(), anyInt(), anyInt(), any(), any())
        ).thenReturn(null, null, singleElemSegmentBytes(progressMs = 1_000, content = "recovered"))

        controller.loadDanmaku(cid = cid, aid = aid, durationMs = 300_000L)
        testScheduler.advanceUntilIdle()
        pumpUntilSettled()

        // 重试发生：失败后 delay(2000) 再请求一次，共 2 次调用
        verify(gateway, times(2)).requestDanmakuSegmentBytes(anyLong(), anyLong(), anyInt(), anyInt(), any(), any())
        // 失败态不发布空 replace：开关数据流保持为空（未被错误地置为「无弹幕」事件）
        assertTrue(controller.danmaku.value.isEmpty())
        assertEquals(cid, controller.loadedCid)

        // 恢复：位置回调触发同段重载（失败态未落账才能走到这里），第 3 次请求拿到数据
        controller.onPositionChanged(1_000L)
        pumpUntil { controller.danmaku.value.isNotEmpty() }

        assertTrue(controller.danmaku.value.isNotEmpty())
        verify(gateway, times(3)).requestDanmakuSegmentBytes(anyLong(), anyLong(), anyInt(), anyInt(), any(), any())
    }

    @Test
    fun firstSegmentRetrySucceeds_switchBecomesVisible() = runTest {
        val cid = 88002L
        val aid = 88002L
        val gateway = Mockito.mock(VideoPlayerPlayInfoGateway::class.java)
        val context = FakeDanmakuContext(cid, aid)
        val controller = DanmakuPlaybackController(
            playInfoGateway = gateway,
            scope = CoroutineScope(backgroundScope.coroutineContext),
            context = context
        )
        stubViewRequest(gateway, null)
        Mockito.`when`(
            gateway.requestDanmakuSegmentBytes(anyLong(), anyLong(), anyInt(), anyInt(), any(), any())
        ).thenReturn(null, singleElemSegmentBytes(progressMs = 500, content = "second-attempt"))

        controller.loadDanmaku(cid = cid, aid = aid, durationMs = 300_000L)
        testScheduler.advanceUntilIdle()
        pumpUntil { controller.danmaku.value.isNotEmpty() }

        // 第 1 次失败、第 2 次成功：开关数据流出现可用标记
        assertTrue(controller.danmaku.value.isNotEmpty())
        verify(gateway, times(2)).requestDanmakuSegmentBytes(anyLong(), anyLong(), anyInt(), anyInt(), any(), any())
    }

    @Test
    fun trueEmptySegment_finalizesWithoutRetryLoop() = runTest {
        val cid = 88003L
        val aid = 88003L
        val gateway = Mockito.mock(VideoPlayerPlayInfoGateway::class.java)
        val context = FakeDanmakuContext(cid, aid)
        val controller = DanmakuPlaybackController(
            playInfoGateway = gateway,
            scope = CoroutineScope(backgroundScope.coroutineContext),
            context = context
        )
        stubViewRequest(gateway, null)
        Mockito.`when`(
            gateway.requestDanmakuSegmentBytes(anyLong(), anyLong(), anyInt(), anyInt(), any(), any())
        ).thenReturn(emptyStateOnlySegmentBytes())

        controller.loadDanmaku(cid = cid, aid = aid, durationMs = 300_000L)
        testScheduler.advanceUntilIdle()
        pumpUntilSettled()

        // 真空段（请求成功、proto 为空）：一次请求即落账，不重试
        verify(gateway, times(1)).requestDanmakuSegmentBytes(anyLong(), anyLong(), anyInt(), anyInt(), any(), any())
        assertTrue(controller.danmaku.value.isEmpty())

        // 落账后位置回调不再重拉同一空段（防风控放大：真空段不可反复请求）
        controller.onPositionChanged(1_000L)
        pumpUntilSettled()
        verify(gateway, times(1)).requestDanmakuSegmentBytes(anyLong(), anyLong(), anyInt(), anyInt(), any(), any())
    }

    // ===== 测试辅助 =====

    private suspend fun stubViewRequest(gateway: VideoPlayerPlayInfoGateway, value: ByteArray?) {
        Mockito.`when`(gateway.requestDanmakuViewBytes(anyLong(), anyLong())).thenReturn(value)
    }

    /**
     * 推进虚拟时间并等待真实线程池（Dispatchers.IO/Default 上的 gateway 调用与发布）落地。
     * 注意：advanceUntilIdle 不会为 backgroundScope 的 delay 推进虚拟时间，
     * 重试等待必须用显式 advanceTimeBy 步进。
     */
    private suspend fun TestScope.pumpUntilSettled(repeats: Int = 60) {
        repeat(repeats) {
            testScheduler.runCurrent()
            testScheduler.advanceUntilIdle()
            testScheduler.advanceTimeBy(50L)
            Thread.sleep(5)
        }
    }

    private suspend fun TestScope.pumpUntil(timeoutMs: Long = 10_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) {
                throw AssertionError("condition not met within ${timeoutMs}ms")
            }
            testScheduler.runCurrent()
            testScheduler.advanceUntilIdle()
            testScheduler.advanceTimeBy(50L)
            Thread.sleep(5)
        }
    }

    private class FakeDanmakuContext(
        private val cid: Long,
        private val aid: Long
    ) : DanmakuPlaybackController.DanmakuPlaybackContext {
        override val currentCid: Long get() = cid
        override val currentAid: Long? get() = aid
        override val hasReachedFirstFrame: Boolean get() = true
        override val pendingSeekPositionMs: Long get() = 0L
        override val currentPositionMs: Long get() = 0L
        override val durationMs: Long get() = 0L
        // 空 traceId 让 PlaybackStartupTrace 全部 early-return，测试不依赖 trace 状态。
        override val startupTraceId: String get() = PlaybackStartupTrace.NO_TRACE
        override val startupTraceStartElapsedMs: Long get() = 0L
        override val videoLoadGeneration: Long get() = 1L
        override fun isActiveVideoLoad(loadGeneration: Long): Boolean = true
    }

    /** varint 编码（protobuf base-128）。 */
    private fun varint(value: Long): ByteArray {
        var v = value
        val out = ArrayList<Byte>(5)
        do {
            var b = (v and 0x7F).toInt()
            v = v ushr 7
            if (v != 0L) b = b or 0x80
            out.add(b.toByte())
        } while (v != 0L)
        return out.toByteArray()
    }

    /**
     * 手工构造 DmSegMobileReply 单 elem 字节：
     * field 1 (elems, length-delimited) > field 2 (progress, varint) + field 7 (content, string)。
     */
    private fun singleElemSegmentBytes(progressMs: Int, content: String): ByteArray {
        val contentBytes = content.toByteArray(Charsets.UTF_8)
        val progressBytes = varint(progressMs.toLong())
        val elem = byteArrayOf(0x10, *progressBytes, 0x3A, contentBytes.size.toByte(), *contentBytes)
        return byteArrayOf(0x0A, elem.size.toByte(), *elem)
    }

    /** 请求成功但 proto 为空（仅 state 字段）：模拟该段时间内确实无弹幕。 */
    private fun emptyStateOnlySegmentBytes(): ByteArray = byteArrayOf(0x10, 0x01)
}
