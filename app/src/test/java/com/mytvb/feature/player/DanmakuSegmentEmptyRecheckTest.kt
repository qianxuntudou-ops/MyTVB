package com.mytvb.feature.player

import com.mytvb.model.dm.DmModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito
import org.mockito.Mockito.atLeastOnce
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.verification.VerificationMode
import java.io.ByteArrayOutputStream
import java.util.Collections

/**
 * issue#209：on-demand 分段加载的失败退避与空段重验。
 *
 * 验证五类行为：
 * 1. 高密度视频（平均每段 ≥ 200 条）某段拿到 0 条时延迟重拉有限次，重拉拿到数据则照常发布；
 * 2. 重拉仍空则按真空段落账（次数有上限），落账后位置回调不再重拉同段；
 * 3. 低密度视频空段保持直接落账，不产生额外请求；
 * 4. 空段重验请求失败时保留原空结果（不转失败态、不进重拉循环）；
 * 5. on-demand 分段请求连续失败按 2s/4s/8s 递增退避，共尝试 4 次后放弃；
 * 6. 时长未知（durationMs=0 且无 view 元数据）时段数不设上限，播过 6 分钟仍会加载第 2 段。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DanmakuSegmentEmptyRecheckTest {

    private val mainDispatcher = UnconfinedTestDispatcher()
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        // 普通作用域（非 backgroundScope）：delay 走虚拟时间，advanceUntilIdle 可推进重试/重验等待。
        scope = CoroutineScope(mainDispatcher + Job())
    }

    @After
    fun tearDown() {
        scope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun denseVideo_emptySegment_rechecksThenPublishes() = runTest {
        val cid = 88011L
        val aid = 88011L
        val gateway = Mockito.mock(VideoPlayerPlayInfoGateway::class.java)
        val context = FakeDanmakuContext(cid, aid)
        val controller = DanmakuPlaybackController(
            playInfoGateway = gateway,
            scope = scope,
            context = context,
            ioDispatcher = mainDispatcher
        )
        val publishedItems = collectPublishedItems(controller)
        stubViewRequest(gateway, denseViewBytes(totalCount = 600L, totalSegments = 2))
        stubSegment(gateway, cid, aid, 1, singleElemSegmentBytes(progressMs = 1_000, content = "seg1"))
        stubSegment(
            gateway, cid, aid, 2,
            emptyStateOnlySegmentBytes(),
            singleElemSegmentBytes(progressMs = 361_000, content = "seg2")
        )

        controller.loadDanmaku(cid = cid, aid = aid, durationMs = 720_000L)
        testScheduler.advanceUntilIdle()
        pumpUntil { controller.danmaku.value.isNotEmpty() }

        controller.onPositionChanged(365_000L)
        testScheduler.advanceUntilIdle()
        pumpUntil { synchronized(publishedItems) { publishedItems.any { it.progress == 361_000 } } }

        // 首次空段 + 1 次重验拿到数据即发布
        verifySegmentRequests(gateway, cid, aid, 2, times(2))
    }

    @Test
    fun denseVideo_trueEmptySegment_rechecksBoundedThenFinalizes() = runTest {
        val cid = 88012L
        val aid = 88012L
        val gateway = Mockito.mock(VideoPlayerPlayInfoGateway::class.java)
        val context = FakeDanmakuContext(cid, aid)
        val controller = DanmakuPlaybackController(
            playInfoGateway = gateway,
            scope = scope,
            context = context,
            ioDispatcher = mainDispatcher
        )
        stubViewRequest(gateway, denseViewBytes(totalCount = 600L, totalSegments = 2))
        stubSegment(gateway, cid, aid, 1, singleElemSegmentBytes(progressMs = 1_000, content = "seg1"))
        stubSegment(
            gateway, cid, aid, 2,
            emptyStateOnlySegmentBytes(),
            emptyStateOnlySegmentBytes(),
            emptyStateOnlySegmentBytes()
        )

        controller.loadDanmaku(cid = cid, aid = aid, durationMs = 720_000L)
        testScheduler.advanceUntilIdle()
        pumpUntil { controller.danmaku.value.isNotEmpty() }

        controller.onPositionChanged(365_000L)
        testScheduler.advanceUntilIdle()
        pumpUntilSettled()

        // 首次请求 + 2 次重验仍空：按真空段落账
        verifySegmentRequests(gateway, cid, aid, 2, times(3))

        // 落账后位置回调不再重拉同一空段
        repeat(5) {
            controller.onPositionChanged(370_000L + it * 500L)
            testScheduler.advanceUntilIdle()
        }
        pumpUntilSettled()
        verifySegmentRequests(gateway, cid, aid, 2, times(3))
    }

    @Test
    fun sparseVideo_emptySegment_finalizesWithoutRecheck() = runTest {
        val cid = 88013L
        val aid = 88013L
        val gateway = Mockito.mock(VideoPlayerPlayInfoGateway::class.java)
        val context = FakeDanmakuContext(cid, aid)
        val controller = DanmakuPlaybackController(
            playInfoGateway = gateway,
            scope = scope,
            context = context,
            ioDispatcher = mainDispatcher
        )
        stubViewRequest(gateway, denseViewBytes(totalCount = 100L, totalSegments = 2))
        stubSegment(gateway, cid, aid, 1, singleElemSegmentBytes(progressMs = 1_000, content = "seg1"))
        stubSegment(gateway, cid, aid, 2, emptyStateOnlySegmentBytes())

        controller.loadDanmaku(cid = cid, aid = aid, durationMs = 720_000L)
        testScheduler.advanceUntilIdle()
        pumpUntil { controller.danmaku.value.isNotEmpty() }

        controller.onPositionChanged(365_000L)
        testScheduler.advanceUntilIdle()
        pumpUntilSettled()

        // 低密度（平均每段 50 < 200）：空段直接落账，无重验请求
        verifySegmentRequests(gateway, cid, aid, 2, times(1))
    }

    @Test
    fun denseVideo_recheckRequestFailure_keepsEmptyResult() = runTest {
        val cid = 88014L
        val aid = 88014L
        val gateway = Mockito.mock(VideoPlayerPlayInfoGateway::class.java)
        val context = FakeDanmakuContext(cid, aid)
        val controller = DanmakuPlaybackController(
            playInfoGateway = gateway,
            scope = scope,
            context = context,
            ioDispatcher = mainDispatcher
        )
        val publishedItems = collectPublishedItems(controller)
        stubViewRequest(gateway, denseViewBytes(totalCount = 600L, totalSegments = 2))
        stubSegment(gateway, cid, aid, 1, singleElemSegmentBytes(progressMs = 1_000, content = "seg1"))
        stubSegment(
            gateway, cid, aid, 2,
            emptyStateOnlySegmentBytes(),
            null,
            emptyStateOnlySegmentBytes()
        )

        controller.loadDanmaku(cid = cid, aid = aid, durationMs = 720_000L)
        testScheduler.advanceUntilIdle()
        pumpUntil { controller.danmaku.value.isNotEmpty() }

        controller.onPositionChanged(365_000L)
        testScheduler.advanceUntilIdle()
        pumpUntilSettled()

        // 空段 + 重验失败（null，保留原空结果）+ 重验仍空：共 3 次请求后按真空段落账
        verifySegmentRequests(gateway, cid, aid, 2, times(3))
        assertTrue(synchronized(publishedItems) { publishedItems.none { it.progress >= 360_000 } })
    }

    @Test
    fun unknownDuration_withoutView_loadsBeyondFirstSegment() = runTest {
        val cid = 88015L
        val aid = 88015L
        val gateway = Mockito.mock(VideoPlayerPlayInfoGateway::class.java)
        val context = FakeDanmakuContext(cid, aid, contextDurationMs = 0L)
        val controller = DanmakuPlaybackController(
            playInfoGateway = gateway,
            scope = scope,
            context = context,
            ioDispatcher = mainDispatcher
        )
        val publishedItems = collectPublishedItems(controller)
        stubViewRequest(gateway, null)
        stubSegment(gateway, cid, aid, 1, singleElemSegmentBytes(progressMs = 1_000, content = "seg1"))
        stubSegment(gateway, cid, aid, 2, singleElemSegmentBytes(progressMs = 361_000, content = "seg2"))

        controller.loadDanmaku(cid = cid, aid = aid, durationMs = 0L)
        testScheduler.advanceUntilIdle()
        pumpUntil { controller.danmaku.value.isNotEmpty() }

        controller.onPositionChanged(365_000L)
        testScheduler.advanceUntilIdle()
        pumpUntilSettled()

        // 时长未知且无 view 元数据：段数不设上限，播过 6 分钟仍加载第 2 段并发布
        verify(gateway, atLeastOnce()).requestDanmakuSegmentBytes(
            eq(cid), eq(aid), eq(2), anyInt(), any(), any()
        )
        assertTrue(synchronized(publishedItems) { publishedItems.any { it.progress == 361_000 } })
    }

    @Test
    fun onDemandFailure_backsOffBeforeGivingUp() = runTest {
        val cid = 88016L
        val aid = 88016L
        val gateway = Mockito.mock(VideoPlayerPlayInfoGateway::class.java)
        val context = FakeDanmakuContext(cid, aid)
        val controller = DanmakuPlaybackController(
            playInfoGateway = gateway,
            scope = scope,
            context = context,
            ioDispatcher = mainDispatcher
        )
        val publishedItems = collectPublishedItems(controller)
        stubViewRequest(gateway, null)
        stubSegment(gateway, cid, aid, 1, singleElemSegmentBytes(progressMs = 1_000, content = "seg1"))
        // segment 2 不桩定：Mockito 对未额外桩定的调用返回 null

        controller.loadDanmaku(cid = cid, aid = aid, durationMs = 720_000L)
        testScheduler.advanceUntilIdle()
        pumpUntil { controller.danmaku.value.isNotEmpty() }

        controller.onPositionChanged(365_000L)
        testScheduler.advanceUntilIdle()
        pumpUntilSettled()

        // 1 次请求 + 3 次退避重试（2s/4s/8s）共 4 次，失败态不发布
        verifySegmentRequests(gateway, cid, aid, 2, times(4))
        assertTrue(synchronized(publishedItems) { publishedItems.none { it.progress >= 360_000 } })
    }

    @Test
    fun missingMetadata_denseObserved_rechecksThenPublishes() = runTest {
        val cid = 88017L
        val aid = 88017L
        val gateway = Mockito.mock(VideoPlayerPlayInfoGateway::class.java)
        val context = FakeDanmakuContext(cid, aid)
        val controller = DanmakuPlaybackController(
            playInfoGateway = gateway,
            scope = scope,
            context = context,
            ioDispatcher = mainDispatcher
        )
        val publishedItems = collectPublishedItems(controller)
        stubViewRequest(gateway, null)
        stubSegment(gateway, cid, aid, 1, multiElemSegmentBytes(count = 300))
        stubSegment(
            gateway, cid, aid, 2,
            emptyStateOnlySegmentBytes(),
            singleElemSegmentBytes(progressMs = 361_000, content = "seg2")
        )

        controller.loadDanmaku(cid = cid, aid = aid, durationMs = 720_000L)
        testScheduler.advanceUntilIdle()
        pumpUntil { controller.danmaku.value.isNotEmpty() }

        controller.onPositionChanged(365_000L)
        testScheduler.advanceUntilIdle()
        pumpUntil { synchronized(publishedItems) { publishedItems.any { it.progress == 361_000 } } }

        // 元数据缺失（expected=0）：已落账 segment 1 有 300 条 ≥ 100，空段重验 1 次拿到数据即发布
        verifySegmentRequests(gateway, cid, aid, 2, times(2))
    }

    @Test
    fun missingMetadata_sparseObserved_finalizesWithoutRecheck() = runTest {
        val cid = 88018L
        val aid = 88018L
        val gateway = Mockito.mock(VideoPlayerPlayInfoGateway::class.java)
        val context = FakeDanmakuContext(cid, aid)
        val controller = DanmakuPlaybackController(
            playInfoGateway = gateway,
            scope = scope,
            context = context,
            ioDispatcher = mainDispatcher
        )
        stubViewRequest(gateway, null)
        stubSegment(gateway, cid, aid, 1, multiElemSegmentBytes(count = 60))
        stubSegment(gateway, cid, aid, 2, emptyStateOnlySegmentBytes())

        controller.loadDanmaku(cid = cid, aid = aid, durationMs = 720_000L)
        testScheduler.advanceUntilIdle()
        pumpUntil { controller.danmaku.value.isNotEmpty() }

        controller.onPositionChanged(365_000L)
        testScheduler.advanceUntilIdle()
        pumpUntilSettled()

        // 元数据缺失：已落账 segment 1 仅 60 条 < 100，低密度观察值，空段直接落账
        verifySegmentRequests(gateway, cid, aid, 2, times(1))
    }

    @Test
    fun metadataDensityAtThreshold_triggersRecheck() = runTest {
        val cid = 88019L
        val aid = 88019L
        val gateway = Mockito.mock(VideoPlayerPlayInfoGateway::class.java)
        val context = FakeDanmakuContext(cid, aid)
        val controller = DanmakuPlaybackController(
            playInfoGateway = gateway,
            scope = scope,
            context = context,
            ioDispatcher = mainDispatcher
        )
        stubViewRequest(gateway, denseViewBytes(totalCount = 200L, totalSegments = 2))
        stubSegment(gateway, cid, aid, 1, singleElemSegmentBytes(progressMs = 1_000, content = "seg1"))
        stubSegment(
            gateway, cid, aid, 2,
            emptyStateOnlySegmentBytes(),
            emptyStateOnlySegmentBytes(),
            emptyStateOnlySegmentBytes()
        )

        controller.loadDanmaku(cid = cid, aid = aid, durationMs = 720_000L)
        testScheduler.advanceUntilIdle()
        pumpUntil { controller.danmaku.value.isNotEmpty() }

        controller.onPositionChanged(365_000L)
        testScheduler.advanceUntilIdle()
        pumpUntilSettled()

        // 期望密度恰为 100（200/2），达到放宽后的阈值：首次 + 2 次重验仍空后落账
        verifySegmentRequests(gateway, cid, aid, 2, times(3))
    }

    @Test
    fun truncatedSegmentBytes_treatedAsRequestFailure() = runTest {
        val cid = 88021L
        val aid = 88021L
        val gateway = Mockito.mock(VideoPlayerPlayInfoGateway::class.java)
        val context = FakeDanmakuContext(cid, aid)
        val controller = DanmakuPlaybackController(
            playInfoGateway = gateway,
            scope = scope,
            context = context,
            ioDispatcher = mainDispatcher
        )
        val publishedItems = collectPublishedItems(controller)
        stubViewRequest(gateway, null)
        stubSegment(gateway, cid, aid, 1, singleElemSegmentBytes(progressMs = 1_000, content = "seg1"))
        stubSegment(
            gateway, cid, aid, 2,
            truncatedSegmentBytes(),
            truncatedSegmentBytes(),
            truncatedSegmentBytes(),
            truncatedSegmentBytes()
        )

        controller.loadDanmaku(cid = cid, aid = aid, durationMs = 720_000L)
        testScheduler.advanceUntilIdle()
        pumpUntil { controller.danmaku.value.isNotEmpty() }

        controller.onPositionChanged(365_000L)
        testScheduler.advanceUntilIdle()
        pumpUntilSettled()

        // 解析扫描中途失败（数据被截断）：按请求失败走退避重试，1 次请求 + 3 次退避重试共 4 次，不发布
        verifySegmentRequests(gateway, cid, aid, 2, times(4))
        assertTrue(synchronized(publishedItems) { publishedItems.none { it.progress >= 360_000 } })

        // 未落账：后续位置回调继续重试该段，请求次数继续增长
        controller.onPositionChanged(366_000L)
        testScheduler.advanceUntilIdle()
        controller.onPositionChanged(367_000L)
        testScheduler.advanceUntilIdle()
        pumpUntilSettled()
        verifySegmentRequests(gateway, cid, aid, 2, Mockito.atLeast(5))
    }

    // ===== 测试辅助 =====

    /** 收集控制器发布的全部弹幕（danmakuUpdates 的 items 增量合并），供内容断言。 */
    private fun collectPublishedItems(controller: DanmakuPlaybackController): MutableList<DmModel> {
        val publishedItems = Collections.synchronizedList(mutableListOf<DmModel>())
        scope.launch {
            controller.danmakuUpdates.collect { update ->
                publishedItems.addAll(update.items)
            }
        }
        return publishedItems
    }

    private suspend fun stubViewRequest(gateway: VideoPlayerPlayInfoGateway, value: ByteArray?) {
        Mockito.`when`(gateway.requestDanmakuViewBytes(anyLong(), anyLong())).thenReturn(value)
    }

    /** 按段号桩定分段请求的响应序列（null 表示请求失败）。 */
    private suspend fun stubSegment(
        gateway: VideoPlayerPlayInfoGateway,
        cid: Long,
        aid: Long,
        segmentIndex: Int,
        vararg responses: ByteArray?
    ) {
        if (responses.isEmpty()) return
        Mockito.`when`(
            gateway.requestDanmakuSegmentBytes(
                eq(cid), eq(aid), eq(segmentIndex), anyInt(), any(), any()
            )
        ).thenReturn(responses.first(), *responses.drop(1).toTypedArray())
    }

    private suspend fun verifySegmentRequests(
        gateway: VideoPlayerPlayInfoGateway,
        cid: Long,
        aid: Long,
        segmentIndex: Int,
        mode: VerificationMode
    ) {
        Mockito.verify(gateway, mode).requestDanmakuSegmentBytes(
            Mockito.eq(cid), Mockito.eq(aid), Mockito.eq(segmentIndex), Mockito.anyInt(), Mockito.any(), Mockito.any()
        )
    }

    /**
     * 推进虚拟时间并等待真实线程池（Dispatchers.Default 上的发布）落地。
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
        private val aid: Long,
        private val contextDurationMs: Long = 0L
    ) : DanmakuPlaybackController.DanmakuPlaybackContext {
        override val currentCid: Long get() = cid
        override val currentAid: Long? get() = aid
        override val hasReachedFirstFrame: Boolean get() = true
        override val pendingSeekPositionMs: Long get() = 0L
        override val currentPositionMs: Long get() = 0L
        override val durationMs: Long get() = contextDurationMs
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

    /** varint 字段（wire type 0）：tag = fieldNumber shl 3。 */
    private fun varintField(fieldNumber: Int, value: Long): ByteArray {
        return byteArrayOf(((fieldNumber shl 3)).toByte(), *varint(value))
    }

    /**
     * 手工构造 DmWebViewReply view 元数据字节（高密度视频元数据）：
     * field 4 (dmSge, length-delimited) > field 1 (segmentDurationMs, varint) + field 2 (totalSegments, varint)；
     * field 8 (totalCount, varint int64)。
     */
    private fun denseViewBytes(totalCount: Long, totalSegments: Int): ByteArray {
        val dmSge = varintField(1, 360_000L) + varintField(2, totalSegments.toLong())
        return byteArrayOf(0x22, dmSge.size.toByte(), *dmSge) + varintField(8, totalCount)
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

    /**
     * 手工构造 DmSegMobileReply 多 elem 字节：布局同 singleElemSegmentBytes
     * （顶层 field 1 repeated length-delimited，elem = field 2 progress varint + field 7 content string），
     * 生成 count 条，progress 从 firstProgressMs 起每条递增 stepMs。所有长度均按 varint 编码。
     */
    private fun multiElemSegmentBytes(
        count: Int,
        firstProgressMs: Int = 1_000,
        stepMs: Int = 500
    ): ByteArray {
        val output = ByteArrayOutputStream()
        repeat(count) { index ->
            val progressMs = firstProgressMs + index * stepMs
            val contentBytes = "elem$index".toByteArray(Charsets.UTF_8)
            val elem = ByteArrayOutputStream().apply {
                write(0x10)
                write(varint(progressMs.toLong()))
                write(0x3A)
                write(varint(contentBytes.size.toLong()))
                write(contentBytes)
            }.toByteArray()
            output.write(0x0A)
            output.write(varint(elem.size.toLong()))
            output.write(elem)
        }
        return output.toByteArray()
    }

    /** 请求成功但 proto 为空（仅 state 字段）：模拟空段/风控空包。 */
    private fun emptyStateOnlySegmentBytes(): ByteArray = byteArrayOf(0x10, 0x01)

    /** 一份被截断的分段：首条弹幕声明 127 字节却只有 2 字节，解析扫描会中途失败。 */
    private fun truncatedSegmentBytes(): ByteArray = byteArrayOf(0x0A, 0x7F, 0x10, 0x01)
}
