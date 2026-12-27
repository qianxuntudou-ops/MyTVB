package com.mytvb.feature.cctv.h5e

import com.mytvb.feature.cctv.CctvLiveQuality
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [CctvHlsVariantSelector] 纯逻辑单测（不联网）。
 *
 * master 原文取自 2026-12-27 cctv_research 离线探测真实样本：网宿（wscdns，631 字节）
 * 对 b= 码率窗口不认、宽窗口恒回全量 5 变体；百度云窄窗口（b=1400-2100）恰回窗口内
 * 唯一变体。断言聚焦 BANDWIDTH/RESOLUTION 解析、变体 URI 绝对化三形态（绝对路径、
 * 相对路径带查询、完整 URL）与四档 pick 结果。
 */
class CctvHlsVariantSelectorTest {

    /** 真实网宿宽窗口 master 原文（631 字节，2026-12-27 cctv4 探测样本）。 */
    private val wscdnsMaster = """
        #EXTM3U
        #EXT-X-STREAM-INF:PROGRAM-ID=1,BANDWIDTH=3200000,RESOLUTION=1920x1080
        /ldocctvwbcd/cdrmldcctv4_1_1080P/playlist.m3u8?wsApp=HLS
        #EXT-X-STREAM-INF:PROGRAM-ID=1,BANDWIDTH=1800000,RESOLUTION=1280x720
        /ldocctvwbcd/cdrmldcctv4_1_720P/playlist.m3u8?wsApp=HLS
        #EXT-X-STREAM-INF:PROGRAM-ID=1,BANDWIDTH=1350000,RESOLUTION=1024x576
        /ldocctvwbcd/cdrmldcctv4_1_576P/playlist.m3u8?wsApp=HLS
        #EXT-X-STREAM-INF:PROGRAM-ID=1,BANDWIDTH=900000,RESOLUTION=854x480
        /ldocctvwbcd/cdrmldcctv4_1_480P/playlist.m3u8?wsApp=HLS
        #EXT-X-STREAM-INF:PROGRAM-ID=1,BANDWIDTH=600000,RESOLUTION=640x360
        /ldocctvwbcd/cdrmldcctv4_1_360P/playlist.m3u8?wsApp=HLS
    """.trimIndent()

    private val wscdnsUrl = "https://ldocctvwbcdcnc.v.wscdns.com/ldocctvwbcd/cdrmldcctv4_1/index.m3u8?b=200-9999"

    /** 真实百度云窄窗口 master 原文：CDN 已按 b= 窗口过滤，恰单变体。 */
    private val baiduNarrowMaster = """
        #EXTM3U
        #EXT-X-STREAM-INF:PROGRAM-ID=1,BANDWIDTH=1800000,RESOLUTION=1280x720
        /ldocctvwbcd/cdrmldcctv4_1/index.m3u8?BR=td
    """.trimIndent()

    private val baiduNarrowUrl = "https://ldocctvwbcdbd.a.bdydns.com/ldocctvwbcd/cdrmldcctv4_1/index.m3u8?b=1400-2100"

    // ==================== parseVariants：真实样本 ====================

    @Test
    fun wscdnsFullMaster_parses5Variants() {
        val variants = CctvHlsVariantSelector.parseVariants(wscdnsMaster, wscdnsUrl)
        assertEquals(5, variants.size)
        assertEquals(listOf(3200, 1800, 1350, 900, 600), variants.map { it.bandwidthKbps })
        assertEquals(
            listOf(1920 to 1080, 1280 to 720, 1024 to 576, 854 to 480, 640 to 360),
            variants.map { it.width to it.height }
        )
    }

    @Test
    fun wscdnsVariant_absoluteUrlKeepsQuery() {
        val variants = CctvHlsVariantSelector.parseVariants(wscdnsMaster, wscdnsUrl)
        assertEquals(
            "https://ldocctvwbcdcnc.v.wscdns.com/ldocctvwbcd/cdrmldcctv4_1_720P/playlist.m3u8?wsApp=HLS",
            variants[1].absoluteUrl
        )
    }

    @Test
    fun pick_onWscdnsMaster_locksPerQuality() {
        fun pick(q: CctvLiveQuality) = CctvHlsVariantSelector.pick(wscdnsMaster, wscdnsUrl, q, 3200)
        val p1080 = pick(CctvLiveQuality.P1080)
        assertEquals(3200, p1080?.bandwidthKbps)
        assertEquals(1920, p1080?.width)
        assertEquals(1080, p1080?.height)
        val p720 = pick(CctvLiveQuality.P720)
        assertEquals(1800, p720?.bandwidthKbps)
        assertEquals(1280, p720?.width)
        assertEquals(720, p720?.height)
        val p540 = pick(CctvLiveQuality.P540)
        assertEquals(1350, p540?.bandwidthKbps)
        assertEquals(1024, p540?.width)
        assertEquals(576, p540?.height)
        val p360 = pick(CctvLiveQuality.P360)
        assertEquals(600, p360?.bandwidthKbps)
        assertEquals(640, p360?.width)
        assertEquals(360, p360?.height)
    }

    @Test
    fun baiduNarrowWindow_parsesSingleVariant() {
        val variants = CctvHlsVariantSelector.parseVariants(baiduNarrowMaster, baiduNarrowUrl)
        assertEquals(1, variants.size)
        assertEquals(1800, variants[0].bandwidthKbps)
        assertEquals(1280, variants[0].width)
        assertEquals(720, variants[0].height)
        assertEquals(
            "https://ldocctvwbcdbd.a.bdydns.com/ldocctvwbcd/cdrmldcctv4_1/index.m3u8?BR=td",
            variants[0].absoluteUrl
        )
    }

    @Test
    fun fullUrlVariant_resolvesToItself() {
        val text = """
            #EXTM3U
            #EXT-X-STREAM-INF:PROGRAM-ID=1,BANDWIDTH=3200000,RESOLUTION=1920x1080
            https://ldncctvwbcdbd.a.bdydns.com/ldocctvwbcd/cdrmldcctv1_1/index.m3u8?BR=pd
        """.trimIndent()
        val variants = CctvHlsVariantSelector.parseVariants(text, baiduNarrowUrl)
        assertEquals(1, variants.size)
        assertEquals(
            "https://ldncctvwbcdbd.a.bdydns.com/ldocctvwbcd/cdrmldcctv1_1/index.m3u8?BR=pd",
            variants[0].absoluteUrl
        )
    }

    // ==================== selectHighestInWindow 边界 ====================

    @Test
    fun windowBounds_inclusive() {
        val lo = CctvHlsVariantSelector.Variant(1400, 0, 0, "u1400")
        val hi = CctvHlsVariantSelector.Variant(2100, 0, 0, "u2100")
        assertEquals("u1400", CctvHlsVariantSelector.selectHighestInWindow(listOf(lo), 1400, 2100)?.absoluteUrl)
        assertEquals("u2100", CctvHlsVariantSelector.selectHighestInWindow(listOf(hi), 1400, 2100)?.absoluteUrl)
    }

    @Test
    fun windowWithoutCandidate_returnsNull() {
        val v = CctvHlsVariantSelector.Variant(1800, 0, 0, "u1800")
        assertNull(CctvHlsVariantSelector.selectHighestInWindow(listOf(v), 2200, 3000))
        assertNull(CctvHlsVariantSelector.selectHighestInWindow(emptyList(), 0, 9999))
    }

    @Test
    fun sameBandwidth_keepsFirstOccurrence() {
        val first = CctvHlsVariantSelector.Variant(1800, 1280, 720, "first")
        val second = CctvHlsVariantSelector.Variant(1800, 960, 540, "second")
        val picked = CctvHlsVariantSelector.selectHighestInWindow(listOf(first, second), 1000, 2000)
        assertEquals("first", picked?.absoluteUrl)
    }

    @Test
    fun outOfOrderMaster_picksHighestInWindow() {
        val text = """
            #EXTM3U
            #EXT-X-STREAM-INF:PROGRAM-ID=1,BANDWIDTH=600000,RESOLUTION=640x360
            /360P/index.m3u8?BR=md
            #EXT-X-STREAM-INF:PROGRAM-ID=1,BANDWIDTH=1800000,RESOLUTION=1280x720
            /720P/index.m3u8?BR=td
            #EXT-X-STREAM-INF:PROGRAM-ID=1,BANDWIDTH=3200000,RESOLUTION=1920x1080
            /1080P/index.m3u8?BR=pd
        """.trimIndent()
        val picked = CctvHlsVariantSelector.pick(
            text, "https://cdn.example.com/ch/index.m3u8?b=1800-4000", CctvLiveQuality.P1080, 3200
        )
        assertEquals(3200, picked?.bandwidthKbps)
    }

    // ==================== 解析健壮性 ====================

    @Test
    fun averageBandwidth_notMistakenForBandwidth() {
        val text = """
            #EXTM3U
            #EXT-X-STREAM-INF:PROGRAM-ID=1,AVERAGE-BANDWIDTH=900000,BANDWIDTH=1800000,RESOLUTION=1280x720
            /720P/index.m3u8?BR=td
        """.trimIndent()
        val variants = CctvHlsVariantSelector.parseVariants(text, "https://cdn.example.com/index.m3u8")
        assertEquals(1, variants.size)
        assertEquals(1800, variants[0].bandwidthKbps)
    }

    @Test
    fun mediaPlaylistText_returnsEmpty() {
        val text = """
            #EXTM3U
            #EXT-X-TARGETDURATION:4
            #EXTINF:4.0,
            seg-1.ts
        """.trimIndent()
        assertTrue(CctvHlsVariantSelector.parseVariants(text, wscdnsUrl).isEmpty())
    }

    @Test
    fun missingResolution_yieldsZeroSize() {
        val text = """
            #EXTM3U
            #EXT-X-STREAM-INF:PROGRAM-ID=1,BANDWIDTH=900000
            /480P/index.m3u8
        """.trimIndent()
        val variants = CctvHlsVariantSelector.parseVariants(text, "https://cdn.example.com/index.m3u8")
        assertEquals(1, variants.size)
        assertEquals(0, variants[0].width)
        assertEquals(0, variants[0].height)
    }

    @Test
    fun invalidMasterUrl_returnsEmpty() {
        assertTrue(CctvHlsVariantSelector.parseVariants(wscdnsMaster, "not a url").isEmpty())
        assertTrue(CctvHlsVariantSelector.parseVariants(wscdnsMaster, "").isEmpty())
    }

    @Test
    fun brokenVariantUri_skipped_othersKept() {
        val text = """
            #EXTM3U
            #EXT-X-STREAM-INF:PROGRAM-ID=1,BANDWIDTH=600000,RESOLUTION=640x360
            broken uri with space.ts
            #EXT-X-STREAM-INF:PROGRAM-ID=1,BANDWIDTH=1800000,RESOLUTION=1280x720
            /720P/index.m3u8?BR=td
        """.trimIndent()
        val variants = CctvHlsVariantSelector.parseVariants(text, baiduNarrowUrl)
        assertEquals(1, variants.size)
        assertEquals(1800, variants[0].bandwidthKbps)
    }

    @Test
    fun crlfLineEndings_parse() {
        val crlf = wscdnsMaster.replace("\n", "\r\n")
        val variants = CctvHlsVariantSelector.parseVariants(crlf, wscdnsUrl)
        assertEquals(5, variants.size)
        assertEquals(3200, variants[0].bandwidthKbps)
        assertEquals(
            "https://ldocctvwbcdcnc.v.wscdns.com/ldocctvwbcd/cdrmldcctv4_1_1080P/playlist.m3u8?wsApp=HLS",
            variants[0].absoluteUrl
        )
    }

    // ==================== P1080 收窗（selectWindowKbps） ====================

    @Test
    fun p1080Window_narrowsOnlyWithTrue1080Variant() {
        assertEquals(3200..9999, CctvLiveQuality.P1080.selectWindowKbps(3200))
        assertEquals(1800..4000, CctvLiveQuality.P1080.selectWindowKbps(1800))
        assertEquals(1800..4000, CctvLiveQuality.P1080.selectWindowKbps(0))
    }
}
