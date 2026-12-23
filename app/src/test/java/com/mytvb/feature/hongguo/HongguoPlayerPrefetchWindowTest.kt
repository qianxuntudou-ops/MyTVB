package com.mytvb.feature.hongguo

import com.mytvb.feature.hongguo.net.HongguoPlay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 起播预取窗口单测（2026-12-23 预取批量化返工）：起播/切集一次预取接下来最多
 * [HongguoPlay.PREFETCH_BATCH_SIZE] 集（1 次批量请求的容量）——旧「起播 take(1) 下一集 +
 * 播到一半补下下集」的逐集限速节流已删（prefetchNextNextEpisode 移除）。
 */
class HongguoPlayerPrefetchWindowTest {

    private val tenEpisodes = (1L..10L).map { it.toString() }

    @Test
    fun windowMatchesPrefetchBatchSize() {
        assertEquals(
            "窗口对齐批量大小常量，不写死数字",
            HongguoPlay.PREFETCH_BATCH_SIZE,
            HongguoPlayerActivity.upcomingPrefetchIds(tenEpisodes, 1).size
        )
    }

    @Test
    fun firstEpisodePrefetchesNextFive() {
        // episodeIndex 为 1-based：第 1 集起播预取第 2..6 集
        assertEquals(listOf("2", "3", "4", "5", "6"), HongguoPlayerActivity.upcomingPrefetchIds(tenEpisodes, 1))
    }

    @Test
    fun windowClampsToRemainingEpisodes() {
        // 倒数第 2 集（index=9）只剩第 10 集：窗口缩到剩余集数
        assertEquals(listOf("10"), HongguoPlayerActivity.upcomingPrefetchIds(tenEpisodes, 9))
    }

    @Test
    fun lastEpisodePrefetchesNothing() {
        assertTrue(HongguoPlayerActivity.upcomingPrefetchIds(tenEpisodes, 10).isEmpty())
    }

    @Test
    fun midEpisodeWindowStartsAfterCurrent() {
        // 第 5 集（index=5）起播预取第 6..10 集
        assertEquals(listOf("6", "7", "8", "9", "10"), HongguoPlayerActivity.upcomingPrefetchIds(tenEpisodes, 5))
    }
}
