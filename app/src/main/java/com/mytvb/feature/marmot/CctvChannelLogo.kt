package com.mytvb.feature.marmot

import java.net.URLEncoder

/**
 * CCTV 直播台标（channel logo）映射器。
 *
 * 台标图全量托管在**我们自己的 GitHub 仓库**（本仓库 `logos/` 目录，929 张 / 5.5MB，
 * 128 色 png）。来源：fanmingming/live 仓库 tv/ 目录（MIT）全量备份，2026-11-19 搬入——
 * 原图床 live.fanmingming.com 在国内多处被 DNS 污染（解析到 Facebook 段假 IP，连接超时），
 * 备份到自家仓库后不再受上游生死影响。
 *
 * 运行时走 git 镜像代理加载（国内可达）：
 * `https://gh-proxy.com/https://raw.githubusercontent.com/qianxuntudou-ops/MyTVB/main/logos/{id}.png`
 * 首选代理 ghfast.top 于 2026-12-27 实测失效（域名无法解析，台标全部加载失败），
 * 切换为 gh-proxy.com——与云端清单自带台标同一代理域。
 * 备选 CDN：`https://cdn.jsdelivr.net/gh/qianxuntudou-ops/MyTVB@main/logos/{id}.png`
 * （加载失败一律隐藏台标，不影响播放；ImageLoader LruCache + 磁盘缓存兜住重复加载）
 *
 * 补充/更新台标：往 logos/ 加文件（文件名 = [logoIdFor] 返回值 + ".png"），push 即生效。
 * 原始图处理流程：180px 宽缩放 + 128 色量化（全量 26MB → 5.5MB，纯色图形视觉无损）。
 *
 * 映射规则按 2026-11-19 对 tv2.json 全部 772 个频道名实测校准：
 * - CCTV 系 41/42 命中、省卫视系 44/46 命中，其余地方台/专题频道查全量库（多数有图）
 */
object CctvChannelLogo {

    /** 主源：gh-proxy 镜像代理 + 本仓库 raw（ghfast.top 2026-12-27 实测域名失效弃用）。 */
    private const val BASE_URL =
        "https://gh-proxy.com/https://raw.githubusercontent.com/qianxuntudou-ops/MyTVB/main/logos/"

    /** 已知命名差异别名（频道名去空白后 → 标准台名）。按 tv2.json 实测死链逐条补齐。 */
    private val ALIASES = mapOf(
        "上海东方卫视" to "东方卫视",
        "福建东南卫视" to "东南卫视",
        "四川康巴卫视" to "康巴卫视",
        "新建兵团卫视" to "兵团卫视",
        "齐鲁卫视" to "山东卫视", // 齐鲁卫视为山东广播电视台旗下，无独立图
        // 专题频道名带 CCTV 前缀，库内文件名无前缀（风云剧场.png/第一剧场.png/怀旧剧场.png）
        "CCTV风云剧场" to "风云剧场",
        "CCTV第一剧场" to "第一剧场",
        "CCTV怀旧剧场" to "怀旧剧场",
    )

    /** CGTN 语种频道别名（剥「频道」后缀后的全称 → logos/ 简称文件名，issue#203⑥）。 */
    private val CGTN_ALIASES = mapOf(
        "CGTN西班牙语" to "CGTN西语",
        "CGTN阿拉伯语" to "CGTN阿语",
        "CGTN外语纪录" to "CGTN纪录", // 央视频条目「CGTN外语纪录频道」，库内文件为 CGTN纪录.png
    )

    /**
     * 频道名 → 台标 URL；无法映射返回 null（调用方隐藏台标）。
     * 文件名走 URL 编码：`CCTV5+` 的 `+` 必须编成 `%2B`（裸 + 在 URL query 语义是空格），
     * 中文按 UTF-8 percent-encode（raw/github 均接受）。
     */
    fun logoUrlFor(channelName: String): String? {
        val id = logoIdFor(channelName) ?: return null
        val enc = URLEncoder.encode(id, "UTF-8").replace("+", "%2B")
        return BASE_URL + enc + ".png"
    }

    /** 频道名 → 标准台名（logos/ 文件名主体，不含 .png）。测试用。 */
    internal fun logoIdFor(channelName: String): String? {
        val n = channelName.trim()
        if (n.isEmpty()) return null
        // CCTV 系：「CCTV-1 综合」「CCTV1」「CCTV-5+ 体育赛事」→ CCTV1 / CCTV5+。
        // 数字后紧跟 K 的不进编号正则：CCTV8K 误匹配成 CCTV8 是张冠李戴，落空后走
        // 底部全量库直查返回自身——logos/ 有 CCTV4K.png/CCTV8K.png 真图，台标正常显示
        Regex("""^CCTV\s*-?\s*(\d+)(?![Kk])\s*(\+)?""", RegexOption.IGNORE_CASE).find(n)?.let { m ->
            return "CCTV${m.groupValues[1]}" + (m.groupValues[2].ifEmpty { "" })
        }
        // CGTN 系：主频道/纪录/语种频道均有图（logos/ CGTN*.png，issue#203⑥ 放开语种映射）。
        // 央视频条目名带「频道」后缀（CGTN法语频道）而文件名不带（CGTN法语.png），剥离后映射；
        // 西班牙语/阿拉伯语全称对应简称文件名，查别名表。无对应文件的语种照旧返回原名，
        // 由调用方加载失败隐藏台标兜住
        val compact = n.replace(Regex("[\\s　]+"), "")
        if (compact.equals("CGTN", ignoreCase = true)) return "CGTN"
        if (compact.startsWith("CGTN", ignoreCase = true)) {
            val stem = compact.removeSuffix("频道") // CGTN纪录频道 → CGTN纪录
            return CGTN_ALIASES[stem] ?: stem
        }
        // 卫视系：标准台名直接用，带省份前缀的查别名表
        if (compact.endsWith("卫视")) {
            return ALIASES[compact] ?: compact
        }
        // 地方台/专题频道：按全量库文件名直查（tv2.json 频道名多数与库内标准台名一致），
        // 命名差异的先查别名表（风云剧场等专题频道），无别名再返回原名
        return ALIASES[compact] ?: compact
    }
}
