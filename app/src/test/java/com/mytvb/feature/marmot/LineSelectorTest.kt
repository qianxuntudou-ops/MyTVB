package com.mytvb.feature.marmot

import com.mytvb.feature.marmot.domain.MarmotModels.Vod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [LineSelector] 线路选择纯函数（2026-12-11 三线路整合第二步；2026-12-14 链序改
 * hd→official→net，issue#199）。
 *
 * 覆盖：playTargetFor 三档取值与 net 空回退、playableLines 拥有即显示的链序
 * （hd→official→net，无 official 档频道实际链序 hd→net）、
 * HEVC 过滤新语义（official 可播默认落 official，official 无再落 net，全不可播才隐藏）、
 * 降级链 nextLineAfter（链尾 null、链外失败不回绕）、链尾回落 hd 判定、
 * 逐频道手选线路记忆回填校验 applyRememberedLine（issue#206 方案A：有效回填、
 * 失效不回填走默认、无硬解滤 HEVC hd、从未手选 null 输入恒 null）。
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
        // 新链序（issue#199）：有高清走高清，没有走官方，最后走网络
        assertEquals(listOf("hd", "official", "net"), LineSelector.playableLines(v, true))
    }

    @Test
    fun playableLines_missingLinesNotShown() {
        val v = vod(officialUrl = null, netUrl = null)
        assertEquals(listOf("hd"), LineSelector.playableLines(v, false))
        val v2 = vod(officialUrl = "https://tv.cctv.com/live/cctv1/")
        assertEquals(listOf("hd", "official"), LineSelector.playableLines(v2, false))
    }

    @Test
    fun playableLines_noOfficial_hdThenNet() {
        // 卫视/凤凰组无 official 档：实际链序仍是 hd→net，行为不变（issue#199）
        val v = vod(netUrl = "http://net/a.m3u8")
        assertEquals(listOf("hd", "net"), LineSelector.playableLines(v, true))
    }

    @Test
    fun playableLines_hevcHdExcludedWithoutHw() {
        val v = vod(codec = "HEVC", netUrl = "http://net/a.m3u8")
        assertEquals(listOf("net"), LineSelector.playableLines(v, false))
        assertEquals(listOf("hd", "net"), LineSelector.playableLines(v, true))
        val v2 = vod(codec = "HEVC", netUrl = "http://net/a.m3u8", officialUrl = "https://tv.cctv.com/live/cctv1/")
        // 无硬解且 hd=HEVC：hd 被滤，official 排在 net 前
        assertEquals(listOf("official", "net"), LineSelector.playableLines(v2, false))
    }

    @Test
    fun playableLines_officialSingleLine() {
        // 纯官方单线频道（CloudChannelMerger 产物）：url=officialUrl，仅 official 一档
        val v = vod(url = "https://tv.cctv.com/live/cctv5plus/", officialUrl = "https://tv.cctv.com/live/cctv5plus/")
        assertEquals(listOf("official"), LineSelector.playableLines(v, false))
    }

    // ==================== filterHevc ====================

    @Test
    fun filterHevc_hdHevcOfficialPlayable_defaultsOfficial() {
        // 新落点（issue#199）：hd=HEVC 且无硬解，official 可播 → 默认落 official
        val v = vod(codec = "HEVC", officialUrl = "https://tv.cctv.com/live/cctv1/")
        val kept = LineSelector.filterHevc(v, false)
        assertEquals(v, kept)
        assertEquals("official", v.line)
    }

    @Test
    fun filterHevc_hdHevc_officialPreferredOverNet() {
        // official 与 net 均可播时落 official（新链序 official 在 net 前）
        val v = vod(
            codec = "HEVC",
            netUrl = "http://net/a.m3u8",
            netCodec = "H264",
            officialUrl = "https://tv.cctv.com/live/cctv1/"
        )
        val kept = LineSelector.filterHevc(v, false)
        assertEquals(v, kept)
        assertEquals("official", v.line)
    }

    @Test
    fun filterHevc_hdHevcNoOfficialButNetPlayable_keepsAndDefaultsNet() {
        // 无 official 档（卫视/凤凰组）兜底不变：落 net
        val v = vod(codec = "HEVC", netUrl = "http://net/a.m3u8", netCodec = "H264")
        val kept = LineSelector.filterHevc(v, false)
        assertEquals(v, kept)
        assertEquals("net", v.line)
    }

    @Test
    fun filterHevc_hdHevcNetHevcNoOfficial_hides() {
        val v = vod(codec = "HEVC", netUrl = "http://net/a.m3u8", netCodec = "HEVC")
        assertNull(LineSelector.filterHevc(v, false))
        // net 也 HEVC 但 official 可播：仍保留并落 official（official 无 HEVC 问题）
        val v2 = vod(
            codec = "HEVC",
            netUrl = "http://net/a.m3u8",
            netCodec = "HEVC",
            officialUrl = "https://tv.cctv.com/live/cctv1/"
        )
        val kept = LineSelector.filterHevc(v2, false)
        assertEquals(v2, kept)
        assertEquals("official", v2.line)
    }

    @Test
    fun filterHevc_hdHevcNoNetNoOfficial_hides() {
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
        // 新链序（issue#199）：hd 失败先降 official，official 失败再降 net，net 为链尾
        assertEquals("official", LineSelector.nextLineAfter(v, true, "hd"))
        assertEquals("net", LineSelector.nextLineAfter(v, true, "official"))
        assertNull(LineSelector.nextLineAfter(v, true, "net"))
    }

    @Test
    fun nextLineAfter_chainTailNull() {
        // 卫视/凤凰组无 official：链序仍是 hd→net，net 失败即链尾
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
        // 链尾恒为 net（新链序 issue#199）：net 失败且 hd 可播、本周期未回落过 → 允许切回 hd
        val v = vod(netUrl = "http://net/a.m3u8", officialUrl = "https://tv.cctv.com/live/cctv1/")
        assertTrue(LineSelector.shouldFallBackToHd(v, true, "net", alreadyFellBack = false))
    }

    @Test
    fun shouldFallBackToHd_noOfficialChannelNetTail_true() {
        // 无 official 档频道（卫视/凤凰组）链尾同样是 net：回落语义不变
        val v = vod(netUrl = "http://net/a.m3u8")
        assertTrue(LineSelector.shouldFallBackToHd(v, true, "net", alreadyFellBack = false))
    }

    @Test
    fun shouldFallBackToHd_officialTailWithoutNet_true() {
        // official 失败且其后再无可播档（net 缺失，链=[hd,official]）→ 链尾允许回落
        val v = vod(officialUrl = "https://tv.cctv.com/live/cctv1/")
        assertTrue(LineSelector.shouldFallBackToHd(v, true, "official", alreadyFellBack = false))
    }

    @Test
    fun shouldFallBackToHd_officialBeforeTail_false() {
        // 新链序 official 不再是链尾：official 失败后还有 net，正常降级不走兜底
        val v = vod(netUrl = "http://net/a.m3u8", officialUrl = "https://tv.cctv.com/live/cctv1/")
        assertFalse(LineSelector.shouldFallBackToHd(v, true, "official", alreadyFellBack = false))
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
        // 链未走完（hd 失败还有 official/net）不走兜底，正常降级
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

    // ==================== applyRememberedLine（手选线路记忆回填，issue#206 方案A） ====================

    @Test
    fun applyRememberedLine_validLine_returnsIt() {
        // 全链频道记忆 official：official 仍在可播链上 → 回填
        val v = vod(netUrl = "http://net/a.m3u8", officialUrl = "https://tv.cctv.com/live/cctv1/")
        assertEquals("official", LineSelector.applyRememberedLine(v, true, "official"))
        assertEquals("hd", LineSelector.applyRememberedLine(v, true, "hd"))
        assertEquals("net", LineSelector.applyRememberedLine(v, true, "net"))
    }

    @Test
    fun applyRememberedLine_nullRemembered_returnsNull() {
        // 从未手选（null 记忆）恒返回 null，不回填走默认链序
        val v = vod(netUrl = "http://net/a.m3u8", officialUrl = "https://tv.cctv.com/live/cctv1/")
        assertNull(LineSelector.applyRememberedLine(v, true, null))
    }

    @Test
    fun applyRememberedLine_lineLost_returnsNull() {
        // 记忆的线路源已下线（无 official 档了）：不回填走默认链序，调用方不得删记忆
        val v = vod(netUrl = "http://net/a.m3u8", officialUrl = null)
        assertNull(LineSelector.applyRememberedLine(v, true, "official"))
        // 其余仍可播的档照常回填
        assertEquals("hd", LineSelector.applyRememberedLine(v, true, "hd"))
    }

    @Test
    fun applyRememberedLine_hevcHdWithoutHw_returnsNull() {
        // 无 HEVC 硬解设备上记忆 hd（hd=HEVC）不可播：不回填，filterHevc 兜底落点生效
        val v = vod(codec = "HEVC", netUrl = "http://net/a.m3u8", netCodec = "H264", line = "net")
        assertNull(LineSelector.applyRememberedLine(v, false, "hd"))
        // net 记忆仍可播：回填（记忆优先于 filterHevc 的默认落点）
        assertEquals("net", LineSelector.applyRememberedLine(v, false, "net"))
        // 同频道硬解可用：hd 记忆恢复回填
        assertEquals("hd", LineSelector.applyRememberedLine(v, true, "hd"))
    }

    @Test
    fun applyRememberedLine_unknownLine_returnsNull() {
        // 未知档位值（脏数据/旧版本遗留）不在可播链上：不回填
        val v = vod(netUrl = "http://net/a.m3u8", officialUrl = "https://tv.cctv.com/live/cctv1/")
        assertNull(LineSelector.applyRememberedLine(v, true, "legacy_vip"))
    }
}
