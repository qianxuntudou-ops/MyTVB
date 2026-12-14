package com.mytvb.feature.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class VideoFrameStallDetectorTest {

    private val item = Any()
    private val intervalMs = 2000L

    /** 连续上报 count 拍「位置每拍前进 2 秒、渲染帧数恒为 [renderedFrames]」。 */
    private fun feedStalled(
        detector: VideoFrameStallDetector,
        startPositionMs: Long,
        count: Int,
        renderedFrames: Int = 100
    ): List<VideoFrameStallDetector.Trigger> {
        val triggers = mutableListOf<VideoFrameStallDetector.Trigger>()
        var positionMs = startPositionMs
        repeat(count) {
            detector.onTick(positionMs, renderedFrames = renderedFrames, mediaItem = item, tickIntervalMs = intervalMs)
                ?.let(triggers::add)
            positionMs += intervalMs
        }
        return triggers
    }

    @Test
    fun firesAfterThreeConsecutiveStalledTicks() {
        val detector = VideoFrameStallDetector()
        // 第 1 拍只记基线，随后连续 3 拍停摆才触发
        assertNull(detector.onTick(100_000L, 100, item, intervalMs))
        assertNull(detector.onTick(102_000L, 100, item, intervalMs))
        assertNull(detector.onTick(104_000L, 100, item, intervalMs))
        val trigger = detector.onTick(106_000L, 100, item, intervalMs)
        assertNotNull(trigger)
        assertEquals(1, trigger!!.attempt)
        assertEquals(106_000L, trigger.positionMs)
        assertEquals(6000L, trigger.stalledMs)
    }

    @Test
    fun neverFiresWhileFramesKeepComing() {
        val detector = VideoFrameStallDetector()
        var positionMs = 0L
        repeat(20) { index ->
            assertNull(detector.onTick(positionMs, renderedFrames = 60 * (index + 1), item, intervalMs))
            positionMs += intervalMs
        }
    }

    @Test
    fun countersResetWhenPositionStopsAdvancing() {
        val detector = VideoFrameStallDetector()
        feedStalled(detector, startPositionMs = 0L, count = 3) // 基线 + 2 拍停摆
        // 位置不动的一拍（暂停/缓冲）打断连续计数
        assertNull(detector.onTick(4000L, renderedFrames = 100, item, intervalMs))
        // 打断拍位置也是 4000，重试段从 6000 起才能满足「位置增量 >= 500」
        val triggers = feedStalled(detector, startPositionMs = 6000L, count = 3)
        assertEquals(1, triggers.size)
        assertEquals(1, triggers.single().attempt)
    }

    @Test
    fun countersResetWhenFramesResume() {
        val detector = VideoFrameStallDetector()
        feedStalled(detector, startPositionMs = 0L, count = 3) // 基线 + 2 拍停摆
        // 中间出了一帧（位置照常前进、帧数 +60），连续计数清零，之后要再凑满 3 拍
        assertNull(detector.onTick(6000L, renderedFrames = 160, item, intervalMs))
        val triggers = feedStalled(detector, startPositionMs = 8000L, count = 3, renderedFrames = 160)
        assertEquals(1, triggers.size)
        assertEquals(1, triggers.single().attempt)
    }

    @Test
    fun givesUpAfterMaxRecoveriesPerVideo() {
        val detector = VideoFrameStallDetector()
        // 持续停摆：第 1 拍基线，此后每 3 拍触发一次 → 重建 1、重建 2、放弃提示，之后不再回调
        val triggers = feedStalled(detector, startPositionMs = 0L, count = 30)
        assertEquals(listOf(1, 2, 0), triggers.map { it.attempt })
    }

    @Test
    fun resetClearsConsecutiveTicksButKeepsQuota() {
        val detector = VideoFrameStallDetector()
        feedStalled(detector, startPositionMs = 0L, count = 4) // 触发第 1 次重建
        feedStalled(detector, startPositionMs = 10_000L, count = 2) // 2 拍停摆
        detector.reset() // 检测前提暂时不满足
        val triggers = feedStalled(detector, startPositionMs = 20_000L, count = 4)
        // reset 后需要重新 1 拍基线 + 3 拍停摆才触发，且配额继续累计为第 2 次
        assertEquals(listOf(2), triggers.map { it.attempt })
    }

    @Test
    fun quotaRestartsWhenMediaItemChanges() {
        val detector = VideoFrameStallDetector()
        assertEquals(listOf(1, 2, 0), feedStalled(detector, startPositionMs = 0L, count = 10).map { it.attempt })
        // 换视频：配额重新计数，7 拍 = 基线 + 3 + 3 → 重建 1、重建 2
        val other = Any()
        var positionMs = 50_000L
        val triggers = mutableListOf<VideoFrameStallDetector.Trigger>()
        repeat(7) {
            detector.onTick(positionMs, renderedFrames = 0, mediaItem = other, tickIntervalMs = intervalMs)
                ?.let(triggers::add)
            positionMs += intervalMs
        }
        assertEquals(listOf(1, 2), triggers.map { it.attempt })
    }

    @Test
    fun treatsFrameCounterRollbackAsChange() {
        val detector = VideoFrameStallDetector()
        feedStalled(detector, startPositionMs = 0L, count = 3) // 基线 + 2 拍停摆（帧数 100）
        // 重建解码器后计数器从头开始：帧数回落同样算「有变化」，连续计数清零
        assertNull(detector.onTick(6000L, renderedFrames = 1, item, intervalMs))
        assertNull(detector.onTick(8000L, renderedFrames = 1, item, intervalMs))
        assertNull(detector.onTick(10000L, renderedFrames = 1, item, intervalMs))
        val trigger = detector.onTick(12000L, renderedFrames = 1, item, intervalMs)
        assertEquals(1, trigger!!.attempt)
    }

    // ===== 起播零帧宽限（issue#196）：READY 已到而首帧未出的慢热豁免 =====

    /** 帧数恒为 0（起播零帧）连喂 count 拍。 */
    private fun feedZeroFrames(
        detector: VideoFrameStallDetector,
        startPositionMs: Long,
        count: Int,
        mediaItem: Any? = item
    ): List<VideoFrameStallDetector.Trigger> {
        val triggers = mutableListOf<VideoFrameStallDetector.Trigger>()
        var positionMs = startPositionMs
        repeat(count) {
            detector.onTick(positionMs, renderedFrames = 0, mediaItem = mediaItem, tickIntervalMs = intervalMs)
                ?.let(triggers::add)
            positionMs += intervalMs
        }
        return triggers
    }

    @Test
    fun startupGraceDelaysZeroFrameTriggerToTenSeconds() {
        val detector = VideoFrameStallDetector()
        detector.armStartupZeroFrameGrace()
        // 宽限 2 拍（含基线拍）+ 停摆 3 拍 = 第 5 拍（约 10s）才触发；峰米 4K AV1 首帧
        // 2.2s（第 2 拍内出帧）落在宽限内，绝不误触
        val triggers = feedZeroFrames(detector, startPositionMs = 0L, count = 5)
        assertEquals(1, triggers.size)
        assertEquals(1, triggers.single().attempt)
        assertEquals(8000L, triggers.single().positionMs)
        assertEquals(6000L, triggers.single().stalledMs)
    }

    @Test
    fun zeroFrameStartupFollowsRebuildQuotaAfterGrace() {
        val detector = VideoFrameStallDetector()
        detector.armStartupZeroFrameGrace()
        // 持续零帧：宽限 2 拍豁免后每 3 拍触发一次 → 重建 1（第5拍）、重建 2（第8拍）、
        // 放弃提示（第11拍），之后不再回调——与常规模式同一条配额链
        val triggers = feedZeroFrames(detector, startPositionMs = 0L, count = 12)
        assertEquals(listOf(1, 2, 0), triggers.map { it.attempt })
        assertEquals(listOf(8000L, 14000L, 20000L), triggers.map { it.positionMs })
    }

    @Test
    fun firstFrameRenderedDuringGraceRestoresNormalPacing() {
        val detector = VideoFrameStallDetector()
        detector.armStartupZeroFrameGrace()
        // 第 1 拍（t=2s）仍在宽限内零帧；首帧 2.2s 渲染：宿主撤宽限，第 2 拍帧数变化
        assertNull(detector.onTick(0L, renderedFrames = 0, item, intervalMs))
        detector.onFirstFrameRendered()
        assertNull(detector.onTick(2000L, renderedFrames = 100, item, intervalMs))
        // 撤宽限后回到常规口径：再 3 拍停摆即触发，无额外宽限延迟
        val triggers = feedStalled(detector, startPositionMs = 4000L, count = 3)
        assertEquals(1, triggers.size)
        assertEquals(1, triggers.single().attempt)
        assertEquals(6000L, triggers.single().stalledMs)
    }

    @Test
    fun disarmBeforeFirstTickKeepsNormalPacing() {
        val detector = VideoFrameStallDetector()
        detector.armStartupZeroFrameGrace()
        detector.onFirstFrameRendered()
        // 等价于从未 arm：基线 + 3 拍停摆，第 4 拍触发
        val triggers = feedStalled(detector, startPositionMs = 0L, count = 4)
        assertEquals(listOf(1), triggers.map { it.attempt })
        assertEquals(6000L, triggers.single().stalledMs)
    }

    @Test
    fun mediaItemChangeKeepsGraceForNewVideoStartup() {
        val detector = VideoFrameStallDetector()
        detector.armStartupZeroFrameGrace()
        // 旧视频第 1 拍零帧（宽限 2→1）后切集：换 mediaItem 清 tick 状态但保留宽限，
        // 新视频起播慢热仍在豁免期内（宿主在新 READY 会重新 arm 置满，此处验证不清零）
        assertNull(detector.onTick(0L, renderedFrames = 0, item, intervalMs))
        val other = Any()
        val triggers = feedZeroFrames(detector, startPositionMs = 2000L, count = 5, mediaItem = other)
        assertEquals(1, triggers.size)
        assertEquals(1, triggers.single().attempt)
    }

    @Test
    fun rearmResetsGraceTicksForNextVideo() {
        val detector = VideoFrameStallDetector()
        detector.armStartupZeroFrameGrace()
        assertNull(detector.onTick(0L, renderedFrames = 0, item, intervalMs)) // 宽限 2→1
        detector.armStartupZeroFrameGrace() // 新视频 READY：重新置满
        // 重新拿满 2 拍宽限 + 3 拍停摆 = 第 5 拍（自重新 arm 起）触发
        val triggers = feedZeroFrames(detector, startPositionMs = 2000L, count = 5)
        assertEquals(1, triggers.size)
        assertEquals(1, triggers.single().attempt)
    }

    @Test
    fun graceTicksDoNotConsumeRebuildQuota() {
        val detector = VideoFrameStallDetector()
        detector.armStartupZeroFrameGrace()
        // 宽限拍只豁免不停摆计数，首个 trigger 仍是 attempt=1（配额从 0 起算）
        val triggers = feedZeroFrames(detector, startPositionMs = 0L, count = 8)
        assertEquals(listOf(1, 2), triggers.map { it.attempt })
    }
}
