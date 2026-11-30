package com.mytvb.feature.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 首帧看门狗的起播判因：区分"解码/初始化慢"（换线无益，继续等）与"线路断粮/太慢"（该换线）。
 * 背景：峰米 4K AV1 续播首帧 2.6s，缓冲早已下满，2.5s 看门狗却判成线路慢并换线重建，
 * 陷入"超时→重建→超时"死循环。
 */
class StartupTriageStateTest {

    private fun diag(bufferedAheadMs: Long) = PlaybackDiag(
        state = 4 /* READY */, playWhenReady = true, isLoading = true,
        positionMs = 0L, bufferedAheadMs = bufferedAheadMs, videoWidth = 3840, videoHeight = 2160
    )

    @Test
    fun `enough buffered data means healthy regardless of byte freshness`() {
        val triage = VideoPlayerViewModel.StartupTriageState()
        // 下载快时 2.5s 内数据早已下完、加载已停（没有新字节），照样不该换线
        assertTrue(triage.isDataHealthy(diag(30_000L), nowMs = 2_500L, hasRecentBytes = false))
    }

    @Test
    fun `no buffered data and no recent bytes means starved`() {
        val triage = VideoPlayerViewModel.StartupTriageState()
        assertFalse(triage.isDataHealthy(diag(0L), nowMs = 2_500L, hasRecentBytes = false))
    }

    @Test
    fun `bytes still arriving with unknown growth is given the benefit of the doubt`() {
        val triage = VideoPlayerViewModel.StartupTriageState()
        // 首次检查没有上一次的水位可比：有字节在到就先等
        assertTrue(triage.isDataHealthy(diag(200L), nowMs = 2_500L, hasRecentBytes = true))
    }

    @Test
    fun `slow but steady trickle stops being healthy once growth is measured`() {
        val triage = VideoPlayerViewModel.StartupTriageState()
        assertTrue(triage.isDataHealthy(diag(200L), nowMs = 2_500L, hasRecentBytes = true))
        // 1 秒只涨了 100ms 的量：下载速度不到实时的 1/10，等下去也攒不够起播
        assertFalse(triage.isDataHealthy(diag(300L), nowMs = 3_500L, hasRecentBytes = true))
    }

    @Test
    fun `buffer growing at least half realtime keeps waiting`() {
        val triage = VideoPlayerViewModel.StartupTriageState()
        assertTrue(triage.isDataHealthy(diag(200L), nowMs = 2_500L, hasRecentBytes = true))
        // 1 秒涨了 800ms 的量：够得上起播，继续等
        assertTrue(triage.isDataHealthy(diag(1_000L), nowMs = 3_500L, hasRecentBytes = true))
    }

    @Test
    fun `trickle is overridden by bytes having stopped`() {
        val triage = VideoPlayerViewModel.StartupTriageState()
        assertTrue(triage.isDataHealthy(diag(200L), nowMs = 2_500L, hasRecentBytes = true))
        // 即使增速判据还没成立，字节断了就是断粮
        assertFalse(triage.isDataHealthy(diag(250L), nowMs = 3_500L, hasRecentBytes = false))
    }
}
