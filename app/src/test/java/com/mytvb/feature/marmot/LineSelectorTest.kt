package com.mytvb.feature.marmot

import com.mytvb.feature.marmot.domain.MarmotModels.Vod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [LineSelector] 线路选择纯函数（2026-12-11 三线路整合第二步）。
 *
 * 覆盖：playTargetFor 三档取值与 net 空回退、playableLines 拥有即显示的链序、
 * HEVC 过滤新语义（net 可播则频道不隐藏且默认落 net，全 HEVC 才隐藏）、
 * 降级链 nextLineAfter（链尾 null、链外失败不回绕）。
 */
class LineSelectorTest {

    private fun vod(
        url: String = "http://hd/ch.m3u8",
        codec: String = "H264",
        netUrl: String? = null,
        netCodec: String = "",
        officialUrl: String? = null,
        line: String = "hd"
    ) = Vod(name = "CH", url = url).also {
        it.codec = codec
        it.netUrl = netUrl
        it.netCodec = netCodec
        it.officialUrl = officialUrl
        it.line = line
    }

    // ==================== playTargetFor ====================

    @Test
    fun playTargetFor_hd_usesHdFields() {
        val v = vod(url = "http://hd/a.m3u8", codec = "HEVC", netUrl = "http://net/a.m3u8")
            .also { it.ua = "iPhone"; it.flv = true }
        val t = LineSelector.playTargetFor(v)
        assertEquals("http://hd/a.m3u8", t.url)
        assertEquals("iPhone", t.ua)
        assertEquals(true, t.flv)
        assertEquals("hd", t.line)
    }

    @Test
    fun playTargetFor_net_usesNetFields() {
        val v = vod(netUrl = "http://net/a.m3u8", netCodec = "H264", line = "net")
            .also { it.netUa = "iPhone"; it.netFlv = true }
        val t = LineSelector.playTargetFor(v)
        assertEquals("http://net/a.m3u8", t.url)
        assertEquals("iPhone", t.ua)
        assertEquals(true, t.flv)
        assertEquals("net", t.line)
    }

    @Test
    fun playTargetFor_netMissing_fallsBackToHd() {
        val v = vod(url = "http://hd/a.m3u8", line = "net", netUrl = null)
        val t = LineSelector.playTargetFor(v)
        assertEquals("http://hd/a.m3u8", t.url)
        assertEquals("hd", t.line)
    }

    @Test
    fun playTargetFor_official_usesOfficialUrl() {
        val v = vod(officialUrl = "https://tv.cctv.com/live/cctv1/", line = "official")
        val t = LineSelector.playTargetFor(v)
        assertEquals("https://tv.cctv.com/live/cctv1/", t.url)
        assertEquals("", t.ua)
        assertEquals(false, t.flv)
        assertEquals("official", t.line)
    }

    // ==================== playableLines ====================

    @Test
    fun playableLines_fullChainOrder() {
        val v = vod(netUrl = "http://net/a.m3u8", officialUrl = "https://tv.cctv.com/live/cctv1/")
        assertEquals(listOf("hd", "net", "official"), LineSelector.playableLines(v, true))
    }

    @Test
    fun playableLines_missingLinesNotShown() {
        val v = vod(officialUrl = null, netUrl = null)
        assertEquals(listOf("hd"), LineSelector.playableLines(v, false))
        val v2 = vod(officialUrl = "https://tv.cctv.com/live/cctv1/")
        assertEquals(listOf("hd", "official"), LineSelector.playableLines(v2, false))
    }

    @Test
    fun playableLines_hevcHdExcludedWithoutHw() {
        val v = vod(codec = "HEVC", netUrl = "http://net/a.m3u8")
        assertEquals(listOf("net"), LineSelector.playableLines(v, false))
        assertEquals(listOf("hd", "net"), LineSelector.playableLines(v, true))
    }

    @Test
    fun playableLines_officialSingleLine() {
        // 纯官方单线频道（CloudChannelMerger 产物）：url=officialUrl，仅 official 一档
        val v = vod(url = "https://tv.cctv.com/live/cctv5plus/", officialUrl = "https://tv.cctv.com/live/cctv5plus/")
        assertEquals(listOf("official"), LineSelector.playableLines(v, false))
    }

    // ==================== filterHevc ====================

    @Test
    fun filterHevc_hdHevcButNetPlayable_keepsAndDefaultsNet() {
        val v = vod(codec = "HEVC", netUrl = "http://net/a.m3u8", netCodec = "H264")
        val kept = LineSelector.filterHevc(v, false)
        assertEquals(v, kept)
        assertEquals("net", v.line)
    }

    @Test
    fun filterHevc_hdHevcNetHevc_hides() {
        val v = vod(codec = "HEVC", netUrl = "http://net/a.m3u8", netCodec = "HEVC")
        assertNull(LineSelector.filterHevc(v, false))
    }

    @Test
    fun filterHevc_hdHevcNoNet_hides() {
        val v = vod(codec = "HEVC")
        assertNull(LineSelector.filterHevc(v, false))
    }

    @Test
    fun filterHevc_hdH264_keepsLineUnchanged() {
        val v = vod(codec = "H264", netUrl = "http://net/a.m3u8", line = "hd")
        assertEquals(v, LineSelector.filterHevc(v, false))
        assertEquals("hd", v.line)
    }

    @Test
    fun filterHevc_hasHw_keepsEverything() {
        val v = vod(codec = "HEVC")
        assertEquals(v, LineSelector.filterHevc(v, true))
    }

    @Test
    fun filterHevc_officialOnly_keeps() {
        // codec 空标注不受 HEVC 过滤影响（纯官方单线频道）
        val v = vod(url = "https://tv.cctv.com/live/cctv4k/", officialUrl = "https://tv.cctv.com/live/cctv4k/")
        assertEquals(v, LineSelector.filterHevc(v, false))
    }

    // ==================== nextLineAfter ====================

    @Test
    fun nextLineAfter_degradeOrder() {
        val v = vod(netUrl = "http://net/a.m3u8", officialUrl = "https://tv.cctv.com/live/cctv1/")
        assertEquals("net", LineSelector.nextLineAfter(v, true, "hd"))
        assertEquals("official", LineSelector.nextLineAfter(v, true, "net"))
        assertNull(LineSelector.nextLineAfter(v, true, "official"))
    }

    @Test
    fun nextLineAfter_chainTailNull() {
        // 卫视/凤凰组无 official：net 失败即链尾
        val v = vod(netUrl = "http://net/a.m3u8")
        assertEquals("net", LineSelector.nextLineAfter(v, true, "hd"))
        assertNull(LineSelector.nextLineAfter(v, true, "net"))
    }

    @Test
    fun nextLineAfter_failedLineOffChain_noWraparound() {
        // 失败档不在可播链上（异常态）返回 null，绝不回绕链首循环
        val v = vod(codec = "HEVC", netUrl = "http://net/a.m3u8")
        assertNull(LineSelector.nextLineAfter(v, false, "hd"))
    }

    // ==================== shouldFallBackToHd（链尾回落 hd 兜底） ====================

    @Test
    fun shouldFallBackToHd_chainTailHdPlayable_true() {
        // 链尾（net 失败，无 official）且 hd 可播、本周期未回落过 → 允许切回 hd
        val v = vod(netUrl = "http://net/a.m3u8")
        assertTrue(LineSelector.shouldFallBackToHd(v, true, "net", alreadyFellBack = false))
    }

    @Test
    fun shouldFallBackToHd_officialTail_true() {
        // official 失败到链尾同样允许回落（hd 目标存在且可播）
        val v = vod(netUrl = "http://net/a.m3u8", officialUrl = "https://tv.cctv.com/live/cctv1/")
        assertTrue(LineSelector.shouldFallBackToHd(v, true, "official", alreadyFellBack = false))
    }

    @Test
    fun shouldFallBackToHd_alreadyFellBack_false() {
        // 本切台周期已回落过一次：不再回落（防 net→hd→net→hd 死循环）
        val v = vod(netUrl = "http://net/a.m3u8")
        assertFalse(LineSelector.shouldFallBackToHd(v, true, "net", alreadyFellBack = true))
    }

    @Test
    fun shouldFallBackToHd_failedHdItself_false() {
        // hd 自己失败不算链尾回落资格（回落到刚失败的档毫无意义）
        val v = vod(netUrl = "http://net/a.m3u8")
        assertFalse(LineSelector.shouldFallBackToHd(v, true, "hd", alreadyFellBack = false))
    }

    @Test
    fun shouldFallBackToHd_chainNotExhausted_false() {
        // 链未走完（net 失败还有 official）不走兜底，正常降级
        val v = vod(netUrl = "http://net/a.m3u8", officialUrl = "https://tv.cctv.com/live/cctv1/")
        assertFalse(LineSelector.shouldFallBackToHd(v, true, "hd", alreadyFellBack = false))
    }

    @Test
    fun shouldFallBackToHd_hdNotPlayableOnDevice_false() {
        // 无 HEVC 硬解设备上 hd 为 HEVC 档不可播：回落只会再次失败，不允许
        val v = vod(codec = "HEVC", netUrl = "http://net/a.m3u8")
        assertFalse(LineSelector.shouldFallBackToHd(v, false, "net", alreadyFellBack = false))
        // 同频道硬解可用时回落放行
        assertTrue(LineSelector.shouldFallBackToHd(v, true, "net", alreadyFellBack = false))
    }
}
