package com.mytvb.feature.marmot

import com.mytvb.feature.marmot.domain.MarmotModels.Vod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [LineSelector] 线路选择纯函数（2026-12-11 三线路整合第二步；2026-12-14 链序改
 * hd→official→net；2026-12-30 official 档拆分为 ysp（央视频）/cctv（央视网）两档，
 * 链序改 ysp→cctv→hd→net；同日对外三档化：hd/net 对外折叠为单一「网络」档，
 * 内部降级链仍四档）。
 *
 * 覆盖：playTargetFor 各档取值与 net 空回退、旧值 official/hd 归一映射、目标档失效回退
 * defaultLine、playableLines 拥有即显示的链序（ysp→cctv→hd→net；卫视组实际链序
 * hd→net 与改造前一致）、纯官方单线不重复显示 hd、displayLines 对外折叠（hd→net
 * 保序去重）、HEVC 过滤新语义（官方类优先于网络，全不可播才隐藏）、降级链
 * nextLineAfter（链尾 null、链外失败不回绕、旧值归一）、链尾回首选判定
 * shouldRetryFirstLine、对外同名判定 sameDisplayLine（hd↔net 同名）、逐频道手选线路
 * 记忆回填校验 applyRememberedLine（有效回填、「网络」档记忆 hd 优先解析、official
 * 记忆归一、失效不回填走默认、null 输入恒 null）。
 */
class LineSelectorTest {

    private fun vod(
        url: String = "http://hd/ch.m3u8",
        codec: String = "H264",
        netUrl: String? = null,
        netCodec: String = "",
        officialUrl: String? = null,
        officialBackupUrl: String? = null,
        line: String = "hd"
    ) = Vod(name = "CH", url = url).also {
        it.codec = codec
        it.netUrl = netUrl
        it.netCodec = netCodec
        it.officialUrl = officialUrl
        it.officialBackupUrl = officialBackupUrl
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
    fun playTargetFor_ysp_usesYspUrl() {
        val v = vod(
            officialUrl = "https://www.yangshipin.cn/tv/home?pid=600001809",
            officialBackupUrl = "https://tv.cctv.com/live/cctvchild/",
            line = "ysp"
        )
        val t = LineSelector.playTargetFor(v)
        assertEquals("https://www.yangshipin.cn/tv/home?pid=600001809", t.url)
        assertEquals("", t.ua)
        assertEquals(false, t.flv)
        assertEquals("ysp", t.line)
    }

    @Test
    fun playTargetFor_cctv_prefersBackupUrl() {
        val v = vod(
            officialUrl = "https://www.yangshipin.cn/tv/home?pid=600001809",
            officialBackupUrl = "https://tv.cctv.com/live/cctvchild/",
            line = "cctv"
        )
        val t = LineSelector.playTargetFor(v)
        assertEquals("https://tv.cctv.com/live/cctvchild/", t.url)
        assertEquals("", t.ua)
        assertEquals(false, t.flv)
        assertEquals("cctv", t.line)
    }

    @Test
    fun playTargetFor_legacyOfficial_mapsToYsp() {
        // 旧对象 line="official"+央视频首选：按 normalizeLegacyLine 映射为 ysp 档取链接
        val v = vod(
            officialUrl = "https://www.yangshipin.cn/tv/home?pid=600001809",
            officialBackupUrl = "https://tv.cctv.com/live/cctvchild/",
            line = "official"
        )
        val t = LineSelector.playTargetFor(v)
        assertEquals("https://www.yangshipin.cn/tv/home?pid=600001809", t.url)
        assertEquals("ysp", t.line)
    }

    @Test
    fun playTargetFor_legacyOfficial_noYsp_mapsToCctv() {
        // 旧对象仅央视网链接（officialUrl 即央视网，无备用无央视频）：映射为 cctv 档
        val v = vod(officialUrl = "https://tv.cctv.com/live/cctv13/", line = "official")
        val t = LineSelector.playTargetFor(v)
        assertEquals("https://tv.cctv.com/live/cctv13/", t.url)
        assertEquals("cctv", t.line)
    }

    @Test
    fun playTargetFor_staleLine_fallsBackToDefaultLine() {
        // 记忆线路对应链接已失效（line=ysp 但首选已换成央视网、无 pid）：回退 defaultLine
        // 对应档（此处 defaultLine=[cctv,hd] 的首档 cctv），保证返回的 url 非空
        val v = vod(officialUrl = "https://tv.cctv.com/live/cctv13/", line = "ysp")
        val t = LineSelector.playTargetFor(v)
        assertEquals("https://tv.cctv.com/live/cctv13/", t.url)
        assertEquals("cctv", t.line)
    }

    // ==================== playableLines ====================

    @Test
    fun playableLines_mergedCctvFullChainOrder() {
        // 央视合并频道（央视频首选 + 央视网备用 + 云端直链 + 公网源）：链序 ysp→cctv→hd→net
        val v = vod(
            netUrl = "http://net/a.m3u8",
            officialUrl = "https://www.yangshipin.cn/tv/home?pid=600001809",
            officialBackupUrl = "https://tv.cctv.com/live/cctvchild/"
        )
        assertEquals(listOf("ysp", "cctv", "hd", "net"), LineSelector.playableLines(v, true))
    }

    @Test
    fun playableLines_cctvOnlyOfficial_cctvThenHd() {
        // 只有央视网链接（首选即央视网、无备用）：cctv 在前，云端直链随其后
        val v = vod(officialUrl = "https://tv.cctv.com/live/cctv13/")
        assertEquals(listOf("cctv", "hd"), LineSelector.playableLines(v, false))
    }

    @Test
    fun playableLines_missingLinesNotShown() {
        val v = vod(officialUrl = null, netUrl = null)
        assertEquals(listOf("hd"), LineSelector.playableLines(v, false))
        val v2 = vod(officialUrl = "https://www.yangshipin.cn/tv/home?pid=600001809")
        assertEquals(listOf("ysp", "hd"), LineSelector.playableLines(v2, false))
    }

    @Test
    fun playableLines_noOfficial_hdThenNet() {
        // 卫视/凤凰组无官方档：实际链序仍是 hd→net，行为不变
        val v = vod(netUrl = "http://net/a.m3u8")
        assertEquals(listOf("hd", "net"), LineSelector.playableLines(v, true))
    }

    @Test
    fun playableLines_hevcHdExcludedWithoutHw() {
        val v = vod(codec = "HEVC", netUrl = "http://net/a.m3u8")
        assertEquals(listOf("net"), LineSelector.playableLines(v, false))
        assertEquals(listOf("hd", "net"), LineSelector.playableLines(v, true))
        val v2 = vod(
            codec = "HEVC",
            netUrl = "http://net/a.m3u8",
            officialUrl = "https://tv.cctv.com/live/cctv13/"
        )
        // 无硬解且 hd=HEVC：hd 被滤，官方档排在 net 前（cctv→net）
        assertEquals(listOf("cctv", "net"), LineSelector.playableLines(v2, false))
    }

    @Test
    fun playableLines_yspSingleLine_noHd() {
        // 纯央视频单线频道（CloudChannelMerger 产物）：url=央视频链接，仅 ysp 一档，
        // 同一条链路不重复显示成「央视频 + 高清」两行
        val v = vod(
            url = "https://www.yangshipin.cn/tv/home?pid=600001809",
            officialUrl = "https://www.yangshipin.cn/tv/home?pid=600001809"
        )
        assertEquals(listOf("ysp"), LineSelector.playableLines(v, false))
    }

    @Test
    fun playableLines_cctvSingleLine_only() {
        // 纯央视网单线频道：url=央视网链接，仅 cctv 一档
        val v = vod(url = "https://tv.cctv.com/live/cctv4/", officialUrl = "https://tv.cctv.com/live/cctv4/")
        assertEquals(listOf("cctv"), LineSelector.playableLines(v, false))
    }

    @Test
    fun playableLines_yspPlusCctvBackup_bothShown() {
        // 央视频首选 + 央视网备用、无云端直链（url 与 ysp 链同链）：两档官方并列，无 hd
        val v = vod(
            url = "https://www.yangshipin.cn/tv/home?pid=600001809",
            officialUrl = "https://www.yangshipin.cn/tv/home?pid=600001809",
            officialBackupUrl = "https://tv.cctv.com/live/cctvchild/"
        )
        assertEquals(listOf("ysp", "cctv"), LineSelector.playableLines(v, false))
    }

    // ==================== displayLines（对外三档折叠：hd 折叠进 net） ====================

    @Test
    fun displayLines_mergedCctv_foldsHdIntoNet() {
        // 全链频道：对外三档 [ysp,cctv,net]，内部 hd 折叠进「网络」（保序去重）
        val v = vod(
            netUrl = "http://net/a.m3u8",
            officialUrl = "https://www.yangshipin.cn/tv/home?pid=600001809",
            officialBackupUrl = "https://tv.cctv.com/live/cctvchild/"
        )
        assertEquals(listOf("ysp", "cctv", "net"), LineSelector.displayLines(v, true))
    }

    @Test
    fun displayLines_hdOnly_showsAsNet() {
        // 仅直链档：对外只显示一个「网络」值（规范值 net），不再出现「高清」
        assertEquals(listOf("net"), LineSelector.displayLines(vod(), false))
    }

    @Test
    fun displayLines_netOnly_showsNet() {
        // 仅域名源档（hd=HEVC 无硬解被滤）：对外仍是「网络」
        val v = vod(codec = "HEVC", netUrl = "http://net/a.m3u8")
        assertEquals(listOf("net"), LineSelector.displayLines(v, false))
    }

    @Test
    fun displayLines_satellite_hdNet_foldsToNet() {
        // 卫视/凤凰组内部链 [hd,net]：对外折叠为单档 [net]
        val v = vod(netUrl = "http://net/a.m3u8")
        assertEquals(listOf("net"), LineSelector.displayLines(v, true))
    }

    // ==================== normalizeLegacyLine（hd 归一） ====================

    @Test
    fun normalizeLegacyLine_hdDataPresent_returnsHd() {
        // 旧 "hd" 值 + 直链数据在：归一保持 hd
        val v = vod(netUrl = "http://net/a.m3u8")
        assertEquals("hd", LineSelector.normalizeLegacyLine(v, "hd"))
    }

    @Test
    fun normalizeLegacyLine_hdMissingData_mapsToNet() {
        // 直链无数据、域名源有：旧 "hd" 值归一为 net
        val v = vod(url = "", netUrl = "http://net/a.m3u8")
        assertEquals("net", LineSelector.normalizeLegacyLine(v, "hd"))
    }

    @Test
    fun normalizeLegacyLine_hdNoDataAtAll_returnsOriginal() {
        // 直链与域名源都无数据：原值返回（由调用方判定失效）
        val v = vod(url = "")
        assertEquals("hd", LineSelector.normalizeLegacyLine(v, "hd"))
    }

    // ==================== sameDisplayLine（对外同名判定） ====================

    @Test
    fun sameDisplayLine_hdNet_areSame() {
        // hd/net 对外都是「网络」：任意组合同名
        assertTrue(LineSelector.sameDisplayLine("hd", "net"))
        assertTrue(LineSelector.sameDisplayLine("net", "hd"))
        assertTrue(LineSelector.sameDisplayLine("hd", "hd"))
        assertTrue(LineSelector.sameDisplayLine("net", "net"))
    }

    @Test
    fun sameDisplayLine_officialLines_distinct() {
        // 官方档各自独立，与「网络」档不同名
        assertTrue(LineSelector.sameDisplayLine("ysp", "ysp"))
        assertTrue(LineSelector.sameDisplayLine("cctv", "cctv"))
        assertFalse(LineSelector.sameDisplayLine("ysp", "cctv"))
        assertFalse(LineSelector.sameDisplayLine("hd", "cctv"))
        assertFalse(LineSelector.sameDisplayLine("net", "ysp"))
    }

    // ==================== firstLine / defaultLine ====================

    @Test
    fun firstLine_isPlayableChainHead() {
        // 央视合并频道首选央视频；仅央视网频道首选央视网；卫视组首选 hd；全空频道兜底 hd
        val merged = vod(
            officialUrl = "https://www.yangshipin.cn/tv/home?pid=600001809",
            officialBackupUrl = "https://tv.cctv.com/live/cctvchild/",
            netUrl = "http://net/a.m3u8"
        )
        assertEquals("ysp", LineSelector.firstLine(merged, true))
        assertEquals("ysp", LineSelector.defaultLine(merged, true))
        val cctvOnly = vod(officialUrl = "https://tv.cctv.com/live/cctv13/")
        assertEquals("cctv", LineSelector.firstLine(cctvOnly, false))
        val satellite = vod(netUrl = "http://net/a.m3u8")
        assertEquals("hd", LineSelector.firstLine(satellite, true))
        assertEquals("hd", LineSelector.defaultLine(vod(codec = "HEVC"), false))
    }

    // ==================== filterHevc ====================

    @Test
    fun filterHevc_hdHevcYspPlayable_defaultsYsp() {
        // hd=HEVC 且无硬解，央视频可播 → 默认落 ysp（官方类优先）
        val v = vod(codec = "HEVC", officialUrl = "https://www.yangshipin.cn/tv/home?pid=600001809")
        val kept = LineSelector.filterHevc(v, false)
        assertEquals(v, kept)
        assertEquals("ysp", v.line)
    }

    @Test
    fun filterHevc_hdHevcCctvOnly_defaultsCctv() {
        // 仅央视网官方档：默认落 cctv
        val v = vod(codec = "HEVC", officialUrl = "https://tv.cctv.com/live/cctv13/")
        val kept = LineSelector.filterHevc(v, false)
        assertEquals(v, kept)
        assertEquals("cctv", v.line)
    }

    @Test
    fun filterHevc_hdHevc_officialPreferredOverNet() {
        // 官方与 net 均可播时落官方首选（ysp 在链首）
        val v = vod(
            codec = "HEVC",
            netUrl = "http://net/a.m3u8",
            netCodec = "H264",
            officialUrl = "https://www.yangshipin.cn/tv/home?pid=600001809"
        )
        val kept = LineSelector.filterHevc(v, false)
        assertEquals(v, kept)
        assertEquals("ysp", v.line)
    }

    @Test
    fun filterHevc_hdHevcNoOfficialButNetPlayable_keepsAndDefaultsNet() {
        // 无官方档（卫视/凤凰组）兜底不变：落 net
        val v = vod(codec = "HEVC", netUrl = "http://net/a.m3u8", netCodec = "H264")
        val kept = LineSelector.filterHevc(v, false)
        assertEquals(v, kept)
        assertEquals("net", v.line)
    }

    @Test
    fun filterHevc_hdHevcNetHevcNoOfficial_hides() {
        val v = vod(codec = "HEVC", netUrl = "http://net/a.m3u8", netCodec = "HEVC")
        assertNull(LineSelector.filterHevc(v, false))
        // net 也 HEVC 但央视频可播：仍保留并落 ysp（官方链路无 HEVC 问题）
        val v2 = vod(
            codec = "HEVC",
            netUrl = "http://net/a.m3u8",
            netCodec = "HEVC",
            officialUrl = "https://www.yangshipin.cn/tv/home?pid=600001809"
        )
        val kept = LineSelector.filterHevc(v2, false)
        assertEquals(v2, kept)
        assertEquals("ysp", v2.line)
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
    fun filterHevc_officialSingleLine_keeps() {
        // codec 空标注不受 HEVC 过滤影响（纯官方单线频道），line 也不被改写
        val v = vod(
            url = "https://www.yangshipin.cn/tv/home?pid=600001809",
            officialUrl = "https://www.yangshipin.cn/tv/home?pid=600001809",
            line = "ysp"
        )
        assertEquals(v, LineSelector.filterHevc(v, false))
        assertEquals("ysp", v.line)
    }

    // ==================== nextLineAfter ====================

    @Test
    fun nextLineAfter_degradeOrder() {
        val v = vod(
            netUrl = "http://net/a.m3u8",
            officialUrl = "https://www.yangshipin.cn/tv/home?pid=600001809",
            officialBackupUrl = "https://tv.cctv.com/live/cctvchild/"
        )
        // 链序 ysp→cctv→hd→net：逐档降级，net 为链尾
        assertEquals("cctv", LineSelector.nextLineAfter(v, true, "ysp"))
        assertEquals("hd", LineSelector.nextLineAfter(v, true, "cctv"))
        assertEquals("net", LineSelector.nextLineAfter(v, true, "hd"))
        assertNull(LineSelector.nextLineAfter(v, true, "net"))
    }

    @Test
    fun nextLineAfter_legacyOfficial_normalizedBeforeLookup() {
        // 失败档先 normalizeLegacyLine：旧值 official 归一为 ysp 后按链取下一条（央视频 + 央视网 + 网络的频道）
        val v = vod(
            netUrl = "http://net/a.m3u8",
            officialUrl = "https://www.yangshipin.cn/tv/home?pid=600001809",
            officialBackupUrl = "https://tv.cctv.com/live/cctv14/"
        )
        assertEquals("cctv", LineSelector.nextLineAfter(v, true, "official"))
        // 只有央视频、没有央视网的频道：official 归一为 ysp，下一条 hd
        val vOnlyYsp = vod(
            netUrl = "http://net/a.m3u8",
            officialUrl = "https://www.yangshipin.cn/tv/home?pid=600001809"
        )
        assertEquals("hd", LineSelector.nextLineAfter(vOnlyYsp, true, "official"))
        // 仅央视网频道：official 归一为 cctv，下一条 hd
        val v2 = vod(officialUrl = "https://tv.cctv.com/live/cctv13/", netUrl = "http://net/a.m3u8")
        assertEquals("hd", LineSelector.nextLineAfter(v2, true, "official"))
    }

    @Test
    fun nextLineAfter_chainTailNull() {
        // 卫视/凤凰组无官方档：链序仍是 hd→net，net 失败即链尾
        val v = vod(netUrl = "http://net/a.m3u8")
        assertEquals("net", LineSelector.nextLineAfter(v, true, "hd"))
        assertNull(LineSelector.nextLineAfter(v, true, "net"))
    }

    @Test
    fun nextLineAfter_failedLineOffChain_noWraparound() {
        // 失败档不在可播链上（异常态）返回 null，绝不回绕链首循环
        val v = vod(codec = "HEVC", netUrl = "http://net/a.m3u8")
        assertNull(LineSelector.nextLineAfter(v, false, "hd"))
        // 旧值 official 在无官方档频道归一后仍不在链上：同样链外返回 null
        assertNull(LineSelector.nextLineAfter(v, false, "official"))
    }

    // ==================== shouldRetryFirstLine（链尾回首选兜底） ====================

    @Test
    fun shouldRetryFirstLine_hdTailFails_retriesFirstYsp() {
        // 链=[ysp,cctv,hd]（央视频合并频道无 net 或 net 不可播）：hd 失败即链尾，
        // 失败档不是首线、未重试过 → 允许自动切回首选 ysp 重播一次
        val v = vod(
            officialUrl = "https://www.yangshipin.cn/tv/home?pid=600001809",
            officialBackupUrl = "https://tv.cctv.com/live/cctvchild/"
        )
        assertTrue(LineSelector.shouldRetryFirstLine(v, true, "hd", alreadyRetried = false))
    }

    @Test
    fun shouldRetryFirstLine_satelliteNetTail_retriesHd() {
        // 卫视频道链=[hd,net]：net 失败即链尾、首线是 hd，回首选即回 hd，行为与改造前一致
        val v = vod(netUrl = "http://net/a.m3u8")
        assertTrue(LineSelector.shouldRetryFirstLine(v, true, "net", alreadyRetried = false))
    }

    @Test
    fun shouldRetryFirstLine_firstLineItself_false() {
        // 首线自己失败不算回首选资格（回落到刚失败的档毫无意义）：纯 ysp 单线 ysp 失败、
        // 单 hd 频道 hd 失败均不允许
        val yspOnly = vod(
            url = "https://www.yangshipin.cn/tv/home?pid=600001809",
            officialUrl = "https://www.yangshipin.cn/tv/home?pid=600001809"
        )
        assertFalse(LineSelector.shouldRetryFirstLine(yspOnly, true, "ysp", alreadyRetried = false))
        val hdOnly = vod()
        assertFalse(LineSelector.shouldRetryFirstLine(hdOnly, true, "hd", alreadyRetried = false))
    }

    @Test
    fun shouldRetryFirstLine_alreadyRetried_false() {
        // 本切台周期已重试过一次：不再重试（防首选→链尾→首选死循环）
        val v = vod(netUrl = "http://net/a.m3u8")
        assertFalse(LineSelector.shouldRetryFirstLine(v, true, "net", alreadyRetried = true))
    }

    @Test
    fun shouldRetryFirstLine_chainNotExhausted_false() {
        // 链未走完（hd 失败还有 net）不走兜底，正常降级
        val v = vod(netUrl = "http://net/a.m3u8")
        assertFalse(LineSelector.shouldRetryFirstLine(v, true, "hd", alreadyRetried = false))
    }

    @Test
    fun shouldRetryFirstLine_hdNotPlayableOnDevice_false() {
        // 无 HEVC 硬解设备上 hd 档被滤（链=[net]）：net 失败即首线失败，不重试；
        // 同频道硬解可用时链=[hd,net]，net 链尾失败回首选 hd 放行
        val v = vod(codec = "HEVC", netUrl = "http://net/a.m3u8")
        assertFalse(LineSelector.shouldRetryFirstLine(v, false, "net", alreadyRetried = false))
        assertTrue(LineSelector.shouldRetryFirstLine(v, true, "net", alreadyRetried = false))
    }

    @Test
    fun shouldRetryFirstLine_legacyOfficialNormalized() {
        // 失败档旧值 official 归一后再判链尾与首线：链=[cctv,hd] 上 hd 失败（链尾）
        // 回首选 cctv；cctv（即旧 official）失败还在 hd 前不触发
        val v = vod(officialUrl = "https://tv.cctv.com/live/cctv13/")
        assertTrue(LineSelector.shouldRetryFirstLine(v, true, "hd", alreadyRetried = false))
        assertFalse(LineSelector.shouldRetryFirstLine(v, true, "official", alreadyRetried = false))
    }

    // ==================== applyRememberedLine（手选线路记忆回填） ====================

    @Test
    fun applyRememberedLine_validLine_returnsIt() {
        // 全链频道记忆各档：官方档仍在可播链上 → 回填原值；「网络」档（"net"/旧 "hd"
        // 同规则）按 hd 优先解析 → 记忆 "net" 实际回填 hd（hd 在链上）
        val v = vod(
            netUrl = "http://net/a.m3u8",
            officialUrl = "https://www.yangshipin.cn/tv/home?pid=600001809",
            officialBackupUrl = "https://tv.cctv.com/live/cctvchild/"
        )
        assertEquals("ysp", LineSelector.applyRememberedLine(v, true, "ysp"))
        assertEquals("cctv", LineSelector.applyRememberedLine(v, true, "cctv"))
        assertEquals("hd", LineSelector.applyRememberedLine(v, true, "hd"))
        assertEquals("hd", LineSelector.applyRememberedLine(v, true, "net"))
    }

    @Test
    fun applyRememberedLine_legacyOfficial_mapsToYsp() {
        // 旧版本记忆 official + 央视频可播：归一回填为 ysp
        val v = vod(
            netUrl = "http://net/a.m3u8",
            officialUrl = "https://www.yangshipin.cn/tv/home?pid=600001809",
            officialBackupUrl = "https://tv.cctv.com/live/cctvchild/"
        )
        assertEquals("ysp", LineSelector.applyRememberedLine(v, true, "official"))
    }

    @Test
    fun applyRememberedLine_legacyOfficial_noYsp_mapsToCctv() {
        // 旧版本记忆 official + 无央视频（仅央视网链接）：归一回填为 cctv
        val v = vod(netUrl = "http://net/a.m3u8", officialUrl = "https://tv.cctv.com/live/cctv13/")
        assertEquals("cctv", LineSelector.applyRememberedLine(v, true, "official"))
    }

    @Test
    fun applyRememberedLine_nullRemembered_returnsNull() {
        // 从未手选（null 记忆）恒返回 null，不回填走默认链序
        val v = vod(
            netUrl = "http://net/a.m3u8",
            officialUrl = "https://www.yangshipin.cn/tv/home?pid=600001809"
        )
        assertNull(LineSelector.applyRememberedLine(v, true, null))
    }

    @Test
    fun applyRememberedLine_lineLost_returnsNull() {
        // 记忆的线路源已下线（官方链接全空，official 归一后仍不在链上）：
        // 不回填走默认链序，调用方不得删记忆
        val v = vod(netUrl = "http://net/a.m3u8", officialUrl = null)
        assertNull(LineSelector.applyRememberedLine(v, true, "official"))
        // 其余仍可播的档照常回填
        assertEquals("hd", LineSelector.applyRememberedLine(v, true, "hd"))
    }

    @Test
    fun applyRememberedLine_hevcHdWithoutHw_netPairFallsToNet() {
        // 无 HEVC 硬解设备上「网络」档记忆（"net"/旧 "hd" 同规则）落 net——hd 被滤但
        // net 仍可播，不再回 null；net 记忆同规则
        val v = vod(codec = "HEVC", netUrl = "http://net/a.m3u8", netCodec = "H264", line = "net")
        assertEquals("net", LineSelector.applyRememberedLine(v, false, "hd"))
        assertEquals("net", LineSelector.applyRememberedLine(v, false, "net"))
        // 同频道硬解可用：hd 记忆恢复回填 hd
        assertEquals("hd", LineSelector.applyRememberedLine(v, true, "hd"))
    }

    @Test
    fun applyRememberedLine_net_prefersHdWhenPlayable() {
        // 「网络」记忆（菜单统一写 "net"）：hd 可播则实际落 hd
        val v = vod(url = "http://hd/a.m3u8", netUrl = "http://net/a.m3u8")
        assertEquals("hd", LineSelector.applyRememberedLine(v, true, "net"))
    }

    @Test
    fun applyRememberedLine_net_bothUnplayable_returnsNull() {
        // hd/net 均不可播（无硬解 + net 同为 HEVC）：不回填走 defaultLine
        val v = vod(codec = "HEVC", netUrl = "http://net/a.m3u8", netCodec = "HEVC")
        assertNull(LineSelector.applyRememberedLine(v, false, "net"))
    }

    @Test
    fun applyRememberedLine_unknownLine_returnsNull() {
        // 未知档位值（脏数据/无法归一的旧值）不在可播链上：不回填
        val v = vod(
            netUrl = "http://net/a.m3u8",
            officialUrl = "https://www.yangshipin.cn/tv/home?pid=600001809"
        )
        assertNull(LineSelector.applyRememberedLine(v, true, "legacy_vip"))
    }

    // ==================== 卫视频道行为回归（链序 hd→net 与改造前一致） ====================

    @Test
    fun satelliteChannel_hdNet_behaviourUnchanged() {
        // 无官方档频道（卫视/凤凰组）：playableLines、playTargetFor、nextLineAfter、
        // 链尾回首选（回 hd）全链行为与改造前完全一致
        val v = vod(url = "http://hd/a.m3u8", netUrl = "http://net/a.m3u8")
        assertEquals(listOf("hd", "net"), LineSelector.playableLines(v, true))
        val hdT = LineSelector.playTargetFor(vod(url = "http://hd/a.m3u8", line = "hd"))
        assertEquals("http://hd/a.m3u8", hdT.url)
        assertEquals("hd", hdT.line)
        val netT = LineSelector.playTargetFor(vod(url = "http://hd/a.m3u8", netUrl = "http://net/a.m3u8", line = "net"))
        assertEquals("http://net/a.m3u8", netT.url)
        assertEquals("net", netT.line)
        val netMissing = LineSelector.playTargetFor(vod(url = "http://hd/a.m3u8", line = "net"))
        assertEquals("http://hd/a.m3u8", netMissing.url)
        assertEquals("hd", netMissing.line)
        assertEquals("net", LineSelector.nextLineAfter(v, true, "hd"))
        assertNull(LineSelector.nextLineAfter(v, true, "net"))
        assertTrue(LineSelector.shouldRetryFirstLine(v, true, "net", alreadyRetried = false))
        assertFalse(LineSelector.shouldRetryFirstLine(v, true, "hd", alreadyRetried = false))
    }
}
