package com.mytvb.feature.hongguo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HongguoEndStallDetectorTest {

    private val durationMs = 60_000L

    /** 恰好进入 500ms 片尾窗口的位置（durationMs - endWindowMs）。 */
    private val endPositionMs = durationMs - 500L

    /** 从 [startNowMs] 起在片尾以固定位置连报 count 拍（拍间隔 500ms），返回每拍结果。 */
    private fun feedIdleAtEnd(
        detector: HongguoEndStallDetector,
        startNowMs: Long,
        count: Int,
        positionMs: Long = endPositionMs,
        duration: Long = durationMs,
        playing: Boolean = true
    ): List<Boolean> {
        val results = mutableListOf<Boolean>()
        var nowMs = startNowMs
        repeat(count) {
            results += detector.onTick(positionMs, duration, playing, nowMs)
            nowMs += 500L
        }
        return results
    }

    @Test
    fun firesAfterStallTimeoutAtEnd() {
        val detector = HongguoEndStallDetector()
        // 第 1 拍只记基线不判超时，同一位置满 1500ms 才触发
        assertEquals(
            listOf(false, false, false, true),
            feedIdleAtEnd(detector, startNowMs = 0L, count = 4)
        )
    }

    @Test
    fun neverFiresWhilePositionStillAdvancing() {
        val detector = HongguoEndStallDetector()
        // 播放头在片尾仍在极慢前进，每拍位置都算变化，计时一直被清零
        var nowMs = 0L
        var positionMs = endPositionMs
        repeat(10) {
            assertFalse(detector.onTick(positionMs, durationMs, playing = true, nowMs))
            positionMs += 1L
            nowMs += 500L
        }
    }

    @Test
    fun noFireWhileNotPlayingAndRestartCountingAfterResume() {
        val detector = HongguoEndStallDetector()
        // 暂停期间停在片尾也不触发，且计时被清零
        assertFalse(detector.onTick(endPositionMs, durationMs, playing = false, nowMs = 0L))
        assertFalse(detector.onTick(endPositionMs, durationMs, playing = false, nowMs = 500L))
        assertFalse(detector.onTick(endPositionMs, durationMs, playing = false, nowMs = 1000L))
        // 恢复播放后从恢复那一刻重新数满 1500ms
        assertEquals(
            listOf(false, false, false, true),
            feedIdleAtEnd(detector, startNowMs = 1500L, count = 4)
        )
    }

    @Test
    fun noFireOutsideEndWindow() {
        val detector = HongguoEndStallDetector()
        // 离结尾还有 1 秒，不在 500ms 窗口内，无论停多久都不触发
        val results = feedIdleAtEnd(detector, startNowMs = 0L, count = 6, positionMs = durationMs - 1000L)
        assertFalse(results.any { it })
    }

    @Test
    fun noFireForTooShortDuration() {
        val detector = HongguoEndStallDetector()
        // 时长 1.5s < 2s，即便停在最后一帧也不触发
        val shortDurationMs = 1_500L
        val results = feedIdleAtEnd(detector, startNowMs = 0L, count = 6, duration = shortDurationMs)
        assertFalse(results.any { it })
    }

    @Test
    fun firesOnlyOnceUntilReset() {
        val detector = HongguoEndStallDetector()
        assertEquals(
            listOf(false, false, false, true),
            feedIdleAtEnd(detector, startNowMs = 0L, count = 4)
        )
        // 已触发后即使继续满足条件也一直返回 false
        assertFalse(detector.onTick(endPositionMs, durationMs, playing = true, nowMs = 3000L))
        assertFalse(detector.onTick(endPositionMs, durationMs, playing = true, nowMs = 6000L))
        // reset 后重新计时，可再次触发
        detector.reset()
        assertEquals(
            listOf(false, false, false, true),
            feedIdleAtEnd(detector, startNowMs = 7000L, count = 4)
        )
    }

    @Test
    fun restartsTimingAfterLeavingEndWindow() {
        val detector = HongguoEndStallDetector()
        // 片尾静止 2 拍（未满 1500ms）
        assertEquals(
            listOf(false, false, false),
            feedIdleAtEnd(detector, startNowMs = 0L, count = 3)
        )
        // 位置跳回窗口外（如 seek 回退），计时清零
        assertFalse(detector.onTick(durationMs - 2000L, durationMs, playing = true, nowMs = 1500L))
        // 再进片尾：重新记基线，之前已静止的时长不算
        assertEquals(
            listOf(false, false, false, true),
            feedIdleAtEnd(detector, startNowMs = 2000L, count = 4)
        )
    }
}
