package com.mytvb.feature.marmot

import com.mytvb.feature.marmot.domain.MarmotModels.Vod

/**
 * 直播线路选择（2026-12-11 三线路整合第二步，纯函数不依赖 Android 运行时）。
 *
 * 频道线路档位（[Vod.line]，数据层由 CloudChannelSource.parse/CloudChannelMerger 挂载）：
 * - **hd**：云端 1080 直链（[Vod.url] 即 hd 档 URL，默认档）；
 * - **net**：云端公网域名源（[Vod.netUrl]/[Vod.netCodec]/[Vod.netUa]/[Vod.netFlv]）；
 * - **official**：App 本地官方链路（[Vod.officialUrl]，tv.cctv.com/yangshipin，仅央视组有），
 *   走页面链路分支（vdn/CMG 原生或 WebView），不走直链。
 *
 * 降级链序固定 **hd → official → net**：有高清走高清、没有走官方、最后走网络。
 * 直链起播失败（error/超时无首帧）时由 MarmotLiveActivity.fallbackToNextLine
 * 沿链降档重播；无 official 档的频道（卫视/凤凰组）实际链序即 hd → net，行为不变。
 */
object LineSelector {

    const val LINE_HD = "hd"
    const val LINE_NET = "net"
    const val LINE_OFFICIAL = "official"

    /** 一次起播的播放目标：URL/UA/容器标记 + 实际播放的线路档（调用方应回写 [Vod.line]）。 */
    data class PlayTarget(
        val url: String,
        val ua: String,
        val flv: Boolean,
        val line: String
    )

    /** hd 档可播：有 URL 且（设备有 HEVC 硬解 或 编码标注非 HEVC；空标注视为可播）。 */
    fun hdPlayable(vod: Vod, hasHevcHw: Boolean): Boolean =
        vod.url.isNotEmpty() && (hasHevcHw || vod.codec != "HEVC")

    /** net 档可播：有 netUrl 且同款 HEVC 判定（[Vod.netCodec]）。 */
    fun netPlayable(vod: Vod, hasHevcHw: Boolean): Boolean =
        !vod.netUrl.isNullOrEmpty() && (hasHevcHw || vod.netCodec != "HEVC")

    /** official 档可播：有官方链接（本地链路无 HEVC 问题，codec 不参与判定）。 */
    fun officialPlayable(vod: Vod): Boolean = !vod.officialUrl.isNullOrEmpty()

    /**
     * 该频道实际拥有且当前设备可播的线路，按降级链序 hd → official → net 排列。
     * 线路切换菜单行序与自动降级顺序同源，缺哪档不显示哪档。
     * 纯官方单线频道（url 与 officialUrl 同链，CloudChannelMerger 产物）只出 official
     * 一档，不把同一条链路重复列成「高清 + 央视官方」两行。
     */
    fun playableLines(vod: Vod, hasHevcHw: Boolean): List<String> = buildList {
        if (hdPlayable(vod, hasHevcHw) && vod.url != vod.officialUrl) add(LINE_HD)
        if (officialPlayable(vod)) add(LINE_OFFICIAL)
        if (netPlayable(vod, hasHevcHw)) add(LINE_NET)
    }

    /**
     * 逐频道手选线路记忆回填校验（issue#206 方案A）：记忆线路仍在该频道当前可播链
     * （[playableLines]）上则返回该线（调用方置 [Vod.line] 从记忆线路起播）；已失效
     * （源下线/设备不支持，如无 HEVC 硬解滤掉 hd）返回 null——不回填走默认链序，
     * 且调用方不得删除失效记忆（源可能恢复，删了「源恢复后仍回记忆线路」就没了）。
     * 记忆优先于 [filterHevc] 的无硬解兜底落点：记忆线路可播即回填，不可播则兜底
     * 逻辑照常生效。纯函数无状态，null 输入（从未手选）恒返回 null。
     */
    fun applyRememberedLine(vod: Vod, hasHevcHw: Boolean, remembered: String?): String? =
        remembered?.takeIf { it in playableLines(vod, hasHevcHw) }

    /**
     * 按 [Vod.line] 取本次起播目标：
     * - official → officialUrl（页面链路分支，无 UA/FLV 概念）；
     * - net → net 档字段；netUrl 为空回退 hd；
     * - hd / 其它值 → hd 档（url/ua/flv）。
     * 返回的 [PlayTarget.line] 是实际播放档（net 回退时为 hd），调用方回写 [Vod.line]，
     * 保证降级链从实际失败档起算。
     */
    fun playTargetFor(vod: Vod): PlayTarget {
        if (vod.line == LINE_OFFICIAL && officialPlayable(vod)) {
            return PlayTarget(url = vod.officialUrl.orEmpty(), ua = "", flv = false, line = LINE_OFFICIAL)
        }
        if (vod.line == LINE_NET && !vod.netUrl.isNullOrEmpty()) {
            return PlayTarget(url = vod.netUrl.orEmpty(), ua = vod.netUa, flv = vod.netFlv, line = LINE_NET)
        }
        return PlayTarget(url = vod.url, ua = vod.ua, flv = vod.flv, line = LINE_HD)
    }

    /**
     * 从失败档沿链找下一可播档：hd 失败 → official（有）→ net（有且可播）→ null（链尾）。
     * 失败档不在链上（如链已整体不可播的异常态）返回 null，绝不回绕到链首形成循环。
     */
    fun nextLineAfter(vod: Vod, hasHevcHw: Boolean, failedLine: String): String? {
        val chain = playableLines(vod, hasHevcHw)
        val idx = chain.indexOf(failedLine)
        if (idx < 0) return null
        return chain.getOrNull(idx + 1)
    }

    /**
     * 链尾回落判定：降级链走到尾（[nextLineAfter] 为 null，链尾恒为 net）时，若失败档
     * 不是 hd、本切台周期还没回落过（[alreadyFellBack]，防 net→hd→net→hd 死循环）、
     * 且 hd 目标当前设备可播（[hdPlayable]），允许自动切回 hd 重播一次——
     * 起播失败常是源瞬时故障，hd 直链此刻大概率已恢复。
     */
    fun shouldFallBackToHd(
        vod: Vod,
        hasHevcHw: Boolean,
        failedLine: String,
        alreadyFellBack: Boolean
    ): Boolean = nextLineAfter(vod, hasHevcHw, failedLine) == null &&
        failedLine != LINE_HD &&
        !alreadyFellBack &&
        hdPlayable(vod, hasHevcHw)

    /**
     * 无 HEVC 硬解设备的频道过滤（就地修正 [Vod.line]，返回 null=整频道隐藏）：
     * - hd 非 HEVC（或标注未知）：保留，line 不动（默认 hd）；
     * - hd 为 HEVC 但 official 档可播：保留，默认线路落 official（官方链路本地播放无 HEVC 问题）；
     * - official 无但 net 档可播：保留，默认线路落 net（无 official 档频道的兜底，卫视/凤凰组）；
     * - 三线全不可播（hd HEVC 且 official/net 均无或均 HEVC）：隐藏——留着只会让用户点到必然失败的台。
     * official 单线频道 codec 恒空不受影响。hasHevcHw=true 恒返回频道本身。
     */
    fun filterHevc(vod: Vod, hasHevcHw: Boolean): Vod? {
        if (hasHevcHw) return vod
        if (vod.codec != "HEVC") return vod
        if (officialPlayable(vod)) {
            vod.line = LINE_OFFICIAL
            return vod
        }
        if (netPlayable(vod, hasHevcHw)) {
            vod.line = LINE_NET
            return vod
        }
        return null
    }
}
