package com.mytvb.feature.player.tcl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TCL 灵控桌面播放历史的数据组装/解析纯函数测试。
 * 只覆盖无 Android 依赖的逻辑；广播与桌面跳转在 TCL 真机上端到端验证。
 */
class TclWatchHistoryTest {

    private fun source(
        title: String = "测试视频",
        coverUrl: String = "http://i0.hdslb.com/bfs/archive/a.jpg",
        episodeTitle: String = "P1",
        bvid: String = "BV1GJ411x7h7",
        aid: Long = 123L,
        cid: Long = 456L,
        seasonId: Long = 0L,
        epId: Long = 0L,
        episodeCount: Int = 1,
        positionMs: Long = 1500L,
        durationMs: Long = 60_000L,
    ) = TclWatchHistory.Source(
        title = title,
        coverUrl = coverUrl,
        episodeTitle = episodeTitle,
        bvid = bvid,
        aid = aid,
        cid = cid,
        seasonId = seasonId,
        epId = epId,
        episodeCount = episodeCount,
        positionMs = positionMs,
        durationMs = durationMs,
    )

    @Test
    fun ugcEntryUsesBvidAndCid() {
        val entry = TclWatchHistory.buildEntry(source())!!
        assertEquals("BV1GJ411x7h7", entry.videoId)
        assertEquals("测试视频", entry.videoName)
        assertEquals("https://i0.hdslb.com/bfs/archive/a.jpg", entry.videoImgUrl)
        assertEquals("456", entry.episodeId)
        assertEquals("P1", entry.episodeName)
        assertEquals(-1, entry.episodeCount)
        assertEquals(1500L, entry.positionMs)
        assertEquals(60_000L, entry.durationMs)
        assertEquals(TclWatchHistory.CMD_INFO_UGC, entry.cmdInfo)
        assertEquals(TclWatchHistory.SRC_APP, TclWatchHistory.SRC_APP)
    }

    @Test
    fun ugcEntryFallsBackToAidWhenBvidMissingOrInvalid() {
        val entry = TclWatchHistory.buildEntry(source(bvid = "", aid = 999L, cid = 888L))!!
        assertEquals("aid:999", entry.videoId)
        assertEquals("888", entry.episodeId)

        val invalidBvid = TclWatchHistory.buildEntry(source(bvid = "not-a-bvid"))!!
        assertEquals("aid:123", invalidBvid.videoId)
    }

    @Test
    fun pgcEntryEncodesSeasonAndEpisode() {
        val entry = TclWatchHistory.buildEntry(
            source(
                bvid = "",
                aid = 0L,
                cid = 300L,
                seasonId = 100L,
                epId = 200L,
                episodeCount = 12,
            )
        )!!
        assertEquals("pgc:100:200", entry.videoId)
        assertEquals("300", entry.episodeId)
        assertEquals(12, entry.episodeCount)
        assertEquals(TclWatchHistory.CMD_INFO_PGC, entry.cmdInfo)
    }

    @Test
    fun pgcEntryWithoutEpisodeCountIsMinusOne() {
        val entry = TclWatchHistory.buildEntry(
            source(bvid = "", aid = 0L, seasonId = 100L, epId = 200L, episodeCount = 0)
        )!!
        assertEquals(-1, entry.episodeCount)
    }

    @Test
    fun entryRejectsMissingIdentityOrZeroProgress() {
        assertNull(TclWatchHistory.buildEntry(source(title = "  ")))
        assertNull(TclWatchHistory.buildEntry(source(bvid = "", aid = 0L)))
        assertNull(TclWatchHistory.buildEntry(source(cid = 0L)))
        assertNull(TclWatchHistory.buildEntry(source(positionMs = 0L, durationMs = 0L)))
    }

    @Test
    fun resolveTargetRoundTrips() {
        assertEquals(
            TclWatchHistory.Target.Ugc(bvid = "BV1GJ411x7h7", aid = 0L, cid = 456L),
            TclWatchHistory.resolveTarget("BV1GJ411x7h7", "456"),
        )
        assertEquals(
            TclWatchHistory.Target.Ugc(bvid = "", aid = 999L, cid = 0L),
            TclWatchHistory.resolveTarget("aid:999", ""),
        )
        assertEquals(
            TclWatchHistory.Target.Pgc(seasonId = 100L, epId = 200L, cid = 300L),
            TclWatchHistory.resolveTarget(TclWatchHistory.pgcVideoId(100L, 200L)!!, "300"),
        )
    }

    @Test
    fun resolveTargetRejectsMalformedInput() {
        assertNull(TclWatchHistory.resolveTarget("", ""))
        assertNull(TclWatchHistory.resolveTarget("not-a-video", "1"))
        assertNull(TclWatchHistory.resolveTarget("BV123", "1"))
        assertNull(TclWatchHistory.resolveTarget("aid:0", "1"))
        assertNull(TclWatchHistory.resolveTarget("pgc:0:2", "1"))
        assertNull(TclWatchHistory.resolveTarget("pgc:1", "1"))
        assertNull(TclWatchHistory.pgcVideoId(0L, 2L))
        assertTrue(TclWatchHistory.resolveTarget("pgc:1:2", "x") is TclWatchHistory.Target.Pgc)
    }

    @Test
    fun coverUrlNormalization() {
        assertEquals(
            "https://i0.hdslb.com/a.jpg",
            TclWatchHistory.normalizeCoverUrl("//i0.hdslb.com/a.jpg"),
        )
        assertEquals(
            "https://i0.hdslb.com/a.jpg",
            TclWatchHistory.normalizeCoverUrl("http://i0.hdslb.com/a.jpg"),
        )
        assertEquals(
            "https://i0.hdslb.com/a.jpg",
            TclWatchHistory.normalizeCoverUrl(" https://i0.hdslb.com/a.jpg "),
        )
        assertEquals("", TclWatchHistory.normalizeCoverUrl(""))
    }

    @Test
    fun tclDeviceIdentityMatchesManufacturerOrBrandCaseInsensitively() {
        assertTrue(TclWatchHistory.isTclDeviceIdentity("TCL", null))
        assertTrue(TclWatchHistory.isTclDeviceIdentity("tcl electronics", "unknown"))
        assertTrue(TclWatchHistory.isTclDeviceIdentity("Unknown", "Tcl"))
        assertTrue(TclWatchHistory.isTclDeviceIdentity(null, "TCL"))
        assertFalse(TclWatchHistory.isTclDeviceIdentity("Xiaomi", "xiaomi"))
        assertFalse(TclWatchHistory.isTclDeviceIdentity("", ""))
        assertFalse(TclWatchHistory.isTclDeviceIdentity(null, null))
    }
}
