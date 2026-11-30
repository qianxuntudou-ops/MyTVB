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
 * - **分组**：保留上游 group-title（央视/卫视/地方台/付费/其他），显示名加
 *   [prefix]（如「网络源」），tag 加 "cloud_" 前缀避免与本地分组冲突。
 */
object CloudChannelSource {
    private const val TAG = "CloudChannelSource"
    private const val CACHE_NAME = "cloud_channels.m3u8"

    /** 上游产物地址（raw 直链）。 */
    private const val RAW_URL =
        "https://raw.githubusercontent.com/qianxuntudou-ops/MyTVB-live-sources/main/output/channels.m3u8"

    /** jsDelivr 镜像（GitHub 内容 CDN，国内一般可达）。 */
    private const val JSDELIVR_URL =
        "https://cdn.jsdelivr.net/gh/qianxuntudou-ops/MyTVB-live-sources@main/output/channels.m3u8"

    /** 公益镜像前缀（拼接在整个 GitHub URL 之前），顺序按实测速度。 */
    private val MIRRORS = listOf(
        "https://gh-proxy.com/",
        "https://ghfast.top/",
        "https://gh.monlor.com/",
        "https://gh-proxy.cc/",
        "https://ghproxy.net/",
    )

    private fun cacheFile(context: Context) = File(context.filesDir, CACHE_NAME)

    /** 候选下载地址：镜像前缀 → jsDelivr → 直连。 */
    private fun candidates(): List<String> {
        val list = ArrayList<String>(MIRRORS.size + 2)
        MIRRORS.forEach { list += it + RAW_URL }
        list += JSDELIVR_URL
        list += RAW_URL
        return list
    }

    /** 读取磁盘缓存（有则返回分组，无/损坏返回空）。[prefix] 为分组显示名前缀。 */
    fun loadCached(context: Context, prefix: String = ""): List<Live> {
        val f = cacheFile(context)
        if (!f.isFile || f.length() == 0L) return emptyList()
        return runCatching { parse(f.readText(), prefix) }
            .onFailure { AppLog.w(TAG, "缓存解析失败: ${it.message}") }
            .getOrDefault(emptyList())
    }

    /**
     * 拉取云端源（带镜像轮换），成功则更新缓存并返回分组；全部失败返回空。
     * 必须在 IO 线程调用。
     */
    fun fetchAndCache(context: Context, prefix: String): List<Live> {
        for (url in candidates()) {
            val body = runCatching { httpGet(url) }.getOrNull()
            if (body == null || !body.trimStart().startsWith("#EXTM3U")) {
                AppLog.w(TAG, "拉取失败，尝试下一个镜像: ${url.take(60)}")
                continue
            }
            val lives = parse(body, prefix)
            if (lives.isEmpty()) continue
            runCatching { cacheFile(context).writeText(body) }
                .onFailure { AppLog.w(TAG, "缓存写入失败: ${it.message}") }
            AppLog.i(TAG, "云端源拉取成功: ${lives.size} 组/" +
                "${lives.sumOf { it.vods.size }} 频道（来源 ${url.take(50)}）")
            return lives
        }
        AppLog.e(TAG, "全部镜像均失败，沿用本地缓存/内置频道表")
        return emptyList()
    }

    private fun httpGet(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 8_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("User-Agent", "MyTVB")
            conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 解析 channels.m3u8 → Live 分组。
     * 格式：`#EXTINF:-1 tvg-name="CCTV1[1080][H264]" group-title="央视",CCTV1`
     */
    fun parse(text: String, prefix: String = ""): List<Live> {
        val groups = LinkedHashMap<String, MutableList<Vod>>()
        var pending: Triple<String, String, String>? = null // (name, groupTitle, codec)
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
                // 去掉 [1080][H264] 等标注，保留纯频道名
                val clean = name.replace(Regex("\\[[^\\]]*\\]"), "").trim()
                pending = Triple(clean, grp.ifEmpty { "其他" }, codec)
            } else if (s.isNotEmpty() && !s.startsWith("#") && pending != null) {
                val (name, grp, codec) = pending!!
                groups.getOrPut(grp) { ArrayList() }
                    .add(Vod(name = name, url = s).also { it.codec = codec })
                pending = null
            }
        }
        return groups.map { (grp, vods) ->
            Live(
                tag = "cloud_" + grp,
                name = if (prefix.isNotEmpty()) "$prefix·$grp" else grp,
                vods = vods
            )
        }
    }
}
