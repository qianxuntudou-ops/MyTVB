package com.mytvb.feature.marmot

import android.content.Context
import com.mytvb.core.common.log.AppLog
import com.mytvb.feature.marmot.domain.MarmotModels.Live
import com.mytvb.feature.marmot.domain.MarmotModels.Vod
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 云端精选直播源（GitHub 每日自动筛选产物，2026-11-30 起）。
 *
 * 数据来源：qianxuntudou-ops/MyTVB-live-sources 的 Actions 每日跑
 * `verify_and_pick.py`（多上游聚合 → 低于 720 不探测 → ffprobe 实测真实分辨率 →
 * 每频道只留一条可播的最高画质源），产出 `output/channels.m3u8`。
 *
 * 设计要点：
 * - **镜像加速**：raw.githubusercontent.com 国内经常不通，按 [MIRRORS] 依次尝试
 *   （与 ApkUpdater 同款公益镜像：gh-proxy.com 等），GitHub 直连与 jsDelivr 垫底。
 * - **磁盘缓存**：拉成功即写 filesDir，下次启动先读缓存秒出列表，后台再刷新——
 *   与 MarmotCloudUpdate 的「下次生效」模式一致，不阻塞首播。
 * - **分组**：按上游 group-title 分组（2026-12-01 起只有 央视/卫视/凤凰，
 *   筛选脚本已去掉地方台与其他），tag 加 "cloud_" 前缀避免与本地分组冲突。
 *   2026-12-11 起显示名不再带「网络源·」前缀（央视合并后列表只有这 3 组，无歧义）。
 * - **多线路**（2026-12-11）：上游可对同频道给两条 EXTINF，`x-line="hd"`（云端 1080
 *   直链，默认）/`x-line="net"`（云端公网域名源），按归一名（[ChannelSorter.normKey]）
 *   合并为一个 Vod：url=hd 条、netUrl=net 条（[Vod.line] 标当前线路）。无 x-line 或
 *   旧格式缓存（每频道一条）照旧单线路，不炸。
 */
object CloudChannelSource {
    private const val TAG = "CloudChannelSource"
    private const val CACHE_NAME = "cloud_channels.m3u8"

    /** 上游产物地址（raw 直链）。 */
    private const val RAW_URL =
        "https://raw.githubusercontent.com/qianxuntudou-ops/MyTVB-live-sources/main/output/channels.m3u8"

    /** jsDelivr 镜像（GitHub 内容 CDN，国内一般可达）。2026-12-27 实测 cdn 节点对 main
     *  分支返回旧内容，换 fastly 节点（返回内容与直连一致）。 */
    private const val JSDELIVR_URL =
        "https://fastly.jsdelivr.net/gh/qianxuntudou-ops/MyTVB-live-sources@main/output/channels.m3u8"

    /** 公益镜像前缀（拼接在整个 GitHub URL 之前），顺序按实测速度。 */
    private val MIRRORS = listOf(
        "https://gh-proxy.com/",
        "https://gh.monlor.com/",
        "https://hk.gh-proxy.org/",
        "https://gh.404cafe.fun/",
        "https://ghproxy.mirror.skybyte.me/",
        "https://gh.qninq.cn/",
        "https://gh-proxy.gdpicp.top/",
        "https://ghproxy.vip/",
        "https://gh-proxy.cc/",
        "https://ghproxy.net/",
    )

    private fun cacheFile(context: Context) = File(context.filesDir, CACHE_NAME)

    /** 候选下载地址：直连优先（永远最新）→ 镜像 → jsDelivr。 */
    private fun candidates(): List<String> {
        val list = ArrayList<String>(MIRRORS.size + 2)
        list += RAW_URL
        MIRRORS.forEach { list += it + RAW_URL }
        list += JSDELIVR_URL
        return list
    }

    /** 解析清单生成时间（"# 生成: 2026-11-30 12:49 UTC"），用于拒绝镜像旧版覆盖缓存。 */
    private fun generatedAt(text: String): String? =
        Regex("生成: (\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2})").find(text)?.groupValues?.get(1)

    /** 读取磁盘缓存（有则返回分组，无/损坏返回空；文件不存在/长度 0/解析失败三种空态日志可区分）。 */
    fun loadCached(context: Context): List<Live> {
        val f = cacheFile(context)
        if (!f.isFile) {
            AppLog.i(TAG, "云端源缓存不存在（首次安装或尚未拉取过），走本地兜底")
            return emptyList()
        }
        if (f.length() == 0L) {
            AppLog.w(TAG, "云端源缓存为空文件（长度 0），按缺失处理")
            return emptyList()
        }
        return runCatching { parse(f.readText()) }
            .onFailure { AppLog.w(TAG, "缓存解析失败: ${it.message}") }
            .getOrDefault(emptyList())
    }

    /**
     * 拉取云端源（带镜像轮换），成功则更新缓存并返回分组；全部失败返回空。
     * 必须在 IO 线程调用。
     */
    fun fetchAndCache(context: Context): List<Live> {
        // 现有缓存的生成时间：镜像/CDN 常缓存旧版，旧版不覆盖新缓存（宁可用旧缓存等下次）
        val cachedGen = runCatching {
            if (cacheFile(context).isFile) generatedAt(cacheFile(context).readText()) else null
        }.getOrNull()
        for (url in candidates()) {
            // 直连给短超时（国内常不通，快速落到镜像）；镜像给宽一点
            val body = runCatching { httpGet(url, if (url == RAW_URL) 3_000 else 8_000) }.getOrNull()
            if (body == null || !body.trimStart().startsWith("#EXTM3U")) {
                AppLog.w(TAG, "拉取失败，尝试下一个镜像: ${url.take(60)}")
                continue
            }
            val gen = generatedAt(body)
            if (cachedGen != null && gen != null && gen <= cachedGen) {
                AppLog.w(TAG, "镜像返回旧版($gen <= $cachedGen)，跳过: ${url.take(50)}")
                continue
            }
            val lives = parse(body)
            if (lives.isEmpty()) continue
            // 原子写（与 EpgSource.downloadToCache 同款）：先写同目录临时文件再 rename，
            // 写一半崩溃/被杀不会留下半截缓存占坑（旧版直接 writeText 覆盖，半截文件
            // 会被 loadCached 当解析失败丢掉，白白多一轮本地兜底）
            val cache = cacheFile(context)
            val tmp = File(cache.parentFile, "$CACHE_NAME.tmp")
            runCatching {
                tmp.writeText(body)
                cache.delete()
                if (!tmp.renameTo(cache)) {
                    AppLog.w(TAG, "缓存写入失败: rename 未成功 ${cache.name}")
                    tmp.delete()
                }
            }.onFailure {
                AppLog.w(TAG, "缓存写入失败: ${it.message}")
                tmp.delete()
            }
            AppLog.i(TAG, "云端源拉取成功: ${lives.size} 组/" +
                "${lives.sumOf { it.vods.size }} 频道（来源 ${url.take(50)}）")
            return lives
        }
        AppLog.e(TAG, "全部镜像均失败，沿用本地缓存/内置频道表")
        return emptyList()
    }

    private fun httpGet(url: String, connectTimeoutMs: Int = 8_000): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = 15_000
            conn.setRequestProperty("User-Agent", "MyTVB")
            conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 解析 channels.m3u8 → Live 分组。
     * 格式：`#EXTINF:-1 tvg-name="CCTV1[1080][H264]" x-line="hd" group-title="央视",CCTV1`
     */
    fun parse(text: String): List<Live> {
        val groups = LinkedHashMap<String, MutableList<Vod>>()
        var pending: Pair<String, Vod>? = null // (groupTitle, vod 半成品)
        for (line in text.lineSequence()) {
            val s = line.trim()
            if (s.startsWith("#EXTINF")) {
                val attrs = s.substringAfter("#EXTINF", "")
                val name = Regex("tvg-name=\"([^\"]+)\"").find(attrs)?.groupValues?.get(1)
                    ?: s.substringAfter(',', "").trim()
                val grp = Regex("group-title=\"([^\"]*)\"").find(attrs)?.groupValues?.get(1).orEmpty()
                // 编码标注（H264/HEVC）：无 HEVC 硬解的设备据此选 H264 回退源
                val codec = Regex("\\[(H264|HEVC|H265)\\]", RegexOption.IGNORE_CASE)
                    .find(name)?.groupValues?.get(1)?.uppercase().orEmpty()
                // 分辨率标注（[1080]/[720]/[4K]/[8K] 等，仅数字高度或 K 档，与 [H264]/[FLV]
                // 天然互斥）：频道列表清晰度角标用，空=上游未标注（issue#203⑤）
                val res = Regex("\\[(\\d{3,4}[pPiI]?|[1-9][kK])\\]").find(name)
                    ?.groupValues?.get(1)?.uppercase().orEmpty()
                // FLV 容器（ProgressiveMediaSource 播放，端口/扩展名不可靠所以按标记）
                val flv = name.contains("[FLV]", ignoreCase = true)
                // 上游声明的 UA（凤凰官方 FLV 需 iPhone）
                val ua = Regex("http-user-agent=\"([^\"]*)\"").find(attrs)?.groupValues?.get(1).orEmpty()
                // 台标 URL（tvg-logo，如 fanmingming 图床；空/空白=无，回落本地映射）
                val logo = Regex("tvg-logo=\"([^\"]*)\"").find(attrs)?.groupValues?.get(1)?.trim().takeIf { !it.isNullOrEmpty() }
                // 线路档位（hd=云端 1080 直链默认 / net=云端公网域名源；缺省照旧单线路 hd）
                val xLine = Regex("x-line=\"([^\"]*)\"").find(attrs)?.groupValues?.get(1)?.lowercase().orEmpty()
                // 去掉 [1080][H264] 等标注，保留纯频道名
                val clean = name.replace(Regex("\\[[^\\]]*\\]"), "").trim()
                pending = Pair(
                    grp.ifEmpty { "其他" },
                    Vod(name = clean, url = "").also {
                        it.codec = codec
                        it.ua = ua
                        it.flv = flv
                        it.logo = logo
                        it.quality = res
                        if (xLine == "net") it.line = "net"
                    }
                )
            } else if (s.isNotEmpty() && !s.startsWith("#") && pending != null) {
                val (grp, vod) = pending!!
                if (vod.line == "net") vod.netUrl = s else vod.url = s
                groups.getOrPut(grp) { ArrayList() }.add(vod)
                pending = null
            }
        }
        return groups.map { (grp, vods) ->
            // 同频道 hd+net 两条合并为一个 Vod（按归一名）；旧格式单条原样保留
            val merged = mergeLines(vods)
            // 排序规则统一走 ChannelSorter（卫视按行政区划，央视等按自然序），
            // 与本地分组保持一致
            ChannelSorter.sort(merged, grp)
            Live(
                tag = "cloud_" + grp,
                name = grp,
                vods = merged
            )
        }
    }

    /**
     * 同频道多线路合并：组内按归一名（[ChannelSorter.normKey]）归并 hd/net 两条为一个 Vod
     * ——主条取 hd（url=hd 直链），net 条的 URL/元数据挂到 netUrl/netCodec/netUa/netFlv。
     * 纯 net 条（无 hd 主条，异常清单）net 源提为主链；重复 hd 条取首条。单条/无
     * x-line 的旧格式缓存自然不受影响。Vod 为 parse 每次新建对象，就地修正无外部副作用。
     */
    internal fun mergeLines(vods: List<Vod>): MutableList<Vod> {
        val byNorm = LinkedHashMap<String, MutableList<Vod>>()
        for (v in vods) byNorm.getOrPut(ChannelSorter.normKey(v.name)) { ArrayList() }.add(v)
        val out = ArrayList<Vod>(vods.size)
        for ((_, same) in byNorm) {
            val hd = same.firstOrNull { it.line != "net" && it.url.isNotEmpty() } ?: same[0]
            if (hd.line == "net") {
                // 组内全是 net 条的异常清单：net 源提为主链，避免 url 空频道
                hd.url = hd.netUrl.orEmpty()
                hd.netUrl = null
                hd.line = "hd"
            }
            if (same.size == 1) {
                out += hd
                continue
            }
            val net = same.firstOrNull { it.line == "net" && !it.netUrl.isNullOrEmpty() }
            if (net != null) {
                hd.netUrl = net.netUrl
                hd.netCodec = net.codec
                hd.netUa = net.ua
                hd.netFlv = net.flv
            }
            out += hd
        }
        return out
    }
}
