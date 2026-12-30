package com.mytvb.feature.marmot

import com.mytvb.feature.marmot.domain.MarmotModels.Vod

/**
 * 直播线路选择（2026-12-11 三线路整合第二步；2026-12-30 原「央视官方」档拆分为
 * 央视频/央视网两档，央视频道默认走央视频；同日对外三档化：hd/net 对外折叠为单一
 * 「网络」档，内部降级链仍四档。纯函数不依赖 Android 运行时）。
 *
 * 频道线路档位（[Vod.line]，数据层由 CloudChannelSource.parse/CloudChannelMerger 挂载）：
 * - **ysp**：央视频（yangshipin.cn pid 链接，首选官方档，实测 fhd 1080p）；
 * - **cctv**：央视网（tv.cctv.com/live/ 链接，官方备用档，实测最高 720p）；
 * - **hd**：第三方直链（[Vod.url] 即 hd 档 URL）；
 * - **net**：第三方域名源（[Vod.netUrl]/[Vod.netCodec]/[Vod.netUa]/[Vod.netFlv]）。
 *   hd 与 net 对外统称「网络」：菜单/信息卡等展示走 [displayLines]（hd 折叠进 net），
 *   内部降级链仍按 hd → net 逐档降级。
 *
 * 降级链序固定 **ysp → cctv → hd → net**：央视频道默认走央视频，央视频链路不可播落
 * 央视网，再落云端直链、公网网络源；卫视/凤凰组无官方档，实际链序 hd → net，行为不变。
 * 直链起播失败（error/超时无首帧）时由 MarmotLiveActivity.fallbackToNextLine 沿链降档
 * 重播，链尾失败允许自动切回首选线（[shouldRetryFirstLine]，起播失败常是源瞬时故障）。
 *
 * [LINE_OFFICIAL]（"official"）仅作旧版本遗留值：不再作为任何线路输出，读到时按
 * [normalizeLegacyLine] 映射——官方链接是央视频则映射 ysp，否则 cctv（[Vod.officialUrl]
 * 首选恒为央视频链接、央视网在 [Vod.officialBackupUrl] 备用，见 CloudChannelMerger）。
 * 手选记忆值统一为 "net"（菜单「网络」行）；旧记忆 "hd" 与 "net" 同规则解析
 * （[applyRememberedLine]）。
 */
object LineSelector {

    /** 第三方直链档（[Vod.url]）；与 [LINE_NET] 对外统称「网络」，仅内部降级链区分。 */
    const val LINE_HD = "hd"
    /** 第三方域名源档（[Vod.netUrl] 等字段）；对外即「网络」档的规范值。 */
    const val LINE_NET = "net"
    const val LINE_YSP = "ysp"
    const val LINE_CCTV = "cctv"

    /** 旧版本遗留值：仅作 [normalizeLegacyLine] 的映射输入，不再作为任何线路输出。 */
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

    /** ysp 档可播：[Vod.officialUrl] 是央视频 pid 链接（官方链路本地播放，无 HEVC 问题）。 */
    fun yspPlayable(vod: Vod): Boolean = yspUrl(vod) != null

    /** cctv 档可播：有央视网链接（备用优先，备用空且首选即央视网链接时用首选）。 */
    fun cctvPlayable(vod: Vod): Boolean = cctvUrl(vod) != null

    /** 央视频链接判定：yangshipin.cn 域 + pid 参数（与 CloudChannelMerger 的 pid 规则同形态）。 */
    fun yspUrl(vod: Vod): String? = vod.officialUrl?.takeIf {
        it.contains("yangshipin.cn", ignoreCase = true) && it.contains("pid=", ignoreCase = true)
    }

    /** 央视网链接：[Vod.officialBackupUrl] 优先；备用空且 [Vod.officialUrl] 即央视网直播页时用它。 */
    fun cctvUrl(vod: Vod): String? = vod.officialBackupUrl ?: vod.officialUrl?.takeIf {
        it.contains("tv.cctv.com/live/", ignoreCase = true)
    }

    /**
     * 该频道实际拥有且当前设备可播的线路，按降级链序 ysp → cctv → hd → net 排列。
     * 内部降级链与自动降级顺序同源，缺哪档不占位。
     * 纯官方单线频道（url 与官方链接同链，CloudChannelMerger 产物）不把同一条链路
     * 重复列成「高清 + 官方」两行：hd 档要求 url 既不等于 [yspUrl] 也不等于 [cctvUrl]。
     * 对外展示（菜单/信息卡等）走 [displayLines]。
     */
    fun playableLines(vod: Vod, hasHevcHw: Boolean): List<String> = buildList {
        if (yspPlayable(vod)) add(LINE_YSP)
        if (cctvPlayable(vod)) add(LINE_CCTV)
        if (hdPlayable(vod, hasHevcHw) && vod.url != yspUrl(vod) && vod.url != cctvUrl(vod)) add(LINE_HD)
        if (netPlayable(vod, hasHevcHw)) add(LINE_NET)
    }

    /**
     * 对外展示线路（2026-12-30 三档化）：[playableLines] 中 hd 与 net 同属「网络」档，
     * 折叠为一个 net（保序去重）——[ysp,cctv,hd,net] → [ysp,cctv,net]、[hd,net] → [net]。
     * 线路菜单/频道信息卡等一切「列出线路」的界面用本函数，界面上不出现「高清」档名。
     */
    fun displayLines(vod: Vod, hasHevcHw: Boolean): List<String> =
        playableLines(vod, hasHevcHw).map { if (it == LINE_HD) LINE_NET else it }.distinct()

    /**
     * 两内部档位对外是否同名（2026-12-30 三档化）：hd 与 net 对外都是「网络」，其余
     * 档位各自独立。用于跨线路切换时判断显示名是否变化（hd→net 降级显示名不变，
     * 不弹「已切换到…线路」toast）。
     */
    fun sameDisplayLine(a: String, b: String): Boolean =
        (if (a == LINE_HD) LINE_NET else a) == (if (b == LINE_HD) LINE_NET else b)

    /** 首选线路：可播链的第一档（央视频道即央视频，卫视/凤凰组即 hd）。 */
    fun firstLine(vod: Vod, hasHevcHw: Boolean): String? = playableLines(vod, hasHevcHw).firstOrNull()

    /** 默认线路：无任何可播档的异常频道兜底 hd（与旧默认值一致）。 */
    fun defaultLine(vod: Vod, hasHevcHw: Boolean): String = firstLine(vod, hasHevcHw) ?: LINE_HD

    /**
     * 旧版本遗留线路值归一："official" → ysp 可播映射 ysp，否则 cctv 可播映射 cctv，
     * 均不可播（官方链接全空）原值返回（由调用方兜底）；"hd"（三档化前的独立档，对外
     * 已并入「网络」）→ hd 档数据在（[Vod.url] 非空）落 hd，否则 net 档数据在落 net，
     * 都无数据原值返回——此处只按数据形态归一，设备 HEVC 能力维度（无硬解滤 hd）由
     * [applyRememberedLine]/可播链判定补齐；其它值原样返回。
     */
    fun normalizeLegacyLine(vod: Vod, line: String): String = when (line) {
        LINE_OFFICIAL -> when {
            yspPlayable(vod) -> LINE_YSP
            cctvPlayable(vod) -> LINE_CCTV
            else -> line
        }
        LINE_HD -> when {
            hdPlayable(vod, true) -> LINE_HD
            netPlayable(vod, true) -> LINE_NET
            else -> line
        }
        else -> line
    }

    /**
     * 逐频道手选线路记忆回填校验（issue#206 方案A）：记忆线路先 [normalizeLegacyLine]
     * （旧版本存过 "official"/"hd"），「网络」档记忆（三档化后统一写 "net"，旧记忆
     * "hd" 同规则）落点 = hd 可播则 hd，否则 net，都不可播 null（走 defaultLine）；
     * 其余档记忆仍在该频道当前可播链（[playableLines]）上则返回该线（调用方置
     * [Vod.line] 从记忆线路起播）；已失效（源下线/设备不支持，如无 HEVC 硬解滤掉 hd）
     * 返回 null——不回填走默认链序，且调用方不得删除失效记忆（源可能恢复，删了
     * 「源恢复后仍回记忆线路」就没了）。记忆优先于 [filterHevc] 的无硬解兜底落点：记忆
     * 线路可播即回填，不可播则兜底逻辑照常生效。纯函数无状态，null 输入（从未手选）恒 null。
     */
    fun applyRememberedLine(vod: Vod, hasHevcHw: Boolean, remembered: String?): String? {
        val normalized = remembered?.let { normalizeLegacyLine(vod, it) } ?: return null
        return when (normalized) {
            LINE_HD, LINE_NET ->
                playableLines(vod, hasHevcHw).firstOrNull { it == LINE_HD || it == LINE_NET }
            else -> normalized.takeIf { it in playableLines(vod, hasHevcHw) }
        }
    }

    /**
     * 按 [Vod.line] 取本次起播目标（line 先过 [normalizeLegacyLine] 兼容旧值）：
     * - ysp → [yspUrl]（页面链路分支，无 UA/FLV 概念）；
     * - cctv → [cctvUrl]，同页面链路分支；
     * - net → net 档字段；netUrl 为空回退 hd（原语义）；
     * - hd（归一后可能落 hd 或 net）/ 其它值 → hd 档（url/ua/flv）。
     * 目标档 url 为空（记忆线路对应链接已失效等）回退 [defaultLine] 对应档，保证返回的
     * [PlayTarget.url] 非空。[PlayTarget.line] 是实际播放档（回退时非请求档），调用方
     * 回写 [Vod.line]，保证降级链从实际失败档起算。
     */
    fun playTargetFor(vod: Vod): PlayTarget {
        val line = normalizeLegacyLine(vod, vod.line)
        val target = when (line) {
            LINE_YSP -> yspUrl(vod)?.let { PlayTarget(url = it, ua = "", flv = false, line = line) }
            LINE_CCTV -> cctvUrl(vod)?.let { PlayTarget(url = it, ua = "", flv = false, line = line) }
            LINE_NET ->
                if (!vod.netUrl.isNullOrEmpty()) {
                    PlayTarget(url = vod.netUrl.orEmpty(), ua = vod.netUa, flv = vod.netFlv, line = line)
                } else hdTarget(vod)
            else -> hdTarget(vod)
        }
        if (target != null && target.url.isNotEmpty()) return target
        return fallbackTarget(vod)
    }

    private fun hdTarget(vod: Vod): PlayTarget =
        PlayTarget(url = vod.url, ua = vod.ua, flv = vod.flv, line = LINE_HD)

    /**
     * 目标档 url 为空时的兜底落点：[defaultLine] 对应档。hasHevcHw 取 true——
     * 起播目标兜底不掌握设备硬解上下文，不因 HEVC 标注额外滤 hd（设备能力由选台阶段
     * [filterHevc] 与降级链处理），只保证落点 url 非空；可播链全空的极端频道落 hd。
     */
    private fun fallbackTarget(vod: Vod): PlayTarget = when (val fb = defaultLine(vod, true)) {
        LINE_YSP -> PlayTarget(url = yspUrl(vod).orEmpty(), ua = "", flv = false, line = fb)
        LINE_CCTV -> PlayTarget(url = cctvUrl(vod).orEmpty(), ua = "", flv = false, line = fb)
        LINE_NET -> PlayTarget(url = vod.netUrl.orEmpty(), ua = vod.netUa, flv = vod.netFlv, line = fb)
        else -> hdTarget(vod)
    }

    /**
     * 从失败档沿链找下一可播档（失败档先过 [normalizeLegacyLine] 兼容旧值）：
     * ysp 失败 → cctv（有）→ hd（有）→ net（有且可播）→ null（链尾）。
     * 失败档不在链上（如链已整体不可播的异常态）返回 null，绝不回绕到链首形成循环。
     */
    fun nextLineAfter(vod: Vod, hasHevcHw: Boolean, failedLine: String): String? {
        val chain = playableLines(vod, hasHevcHw)
        val idx = chain.indexOf(normalizeLegacyLine(vod, failedLine))
        if (idx < 0) return null
        return chain.getOrNull(idx + 1)
    }

    /**
     * 链尾回首选判定：降级链走到尾（[nextLineAfter] 为 null）时，若失败档不是首选线
     * （normalize 后）、本切台周期还没重试过（[alreadyRetried]，防首选→链尾→首选死循环）、
     * 且首选线可播（[firstLine] 在可播链上即天然可播），允许自动切回首选线重播一次——
     * 起播失败常是源瞬时故障，首选线路（央视频道即央视频）此刻大概率已恢复。
     */
    fun shouldRetryFirstLine(
        vod: Vod,
        hasHevcHw: Boolean,
        failedLine: String,
        alreadyRetried: Boolean
    ): Boolean {
        val first = firstLine(vod, hasHevcHw) ?: return false
        return nextLineAfter(vod, hasHevcHw, failedLine) == null &&
            normalizeLegacyLine(vod, failedLine) != first &&
            !alreadyRetried
    }

    /**
     * 无 HEVC 硬解设备的频道过滤（就地修正 [Vod.line]，返回 null=整频道隐藏）：
     * - hd 非 HEVC（或标注未知）：保留，line 不动（默认 hd）；
     * - hd 为 HEVC：默认线路落可播链去掉 hd 后的第一档（官方类 ysp/cctv 优先于 net，
     *   官方链路本地播放无 HEVC 问题）；
     * - 去掉 hd 后一档都没有（net 均无或均 HEVC）：隐藏——留着只会让用户点到必然失败的台。
     * 官方单线频道 codec 恒空不受影响。hasHevcHw=true 恒返回频道本身。
     */
    fun filterHevc(vod: Vod, hasHevcHw: Boolean): Vod? {
        if (hasHevcHw || vod.codec != "HEVC") return vod
        val fallback = playableLines(vod, hasHevcHw).filterNot { it == LINE_HD }.firstOrNull()
            ?: return null
        vod.line = fallback
        return vod
    }
}
