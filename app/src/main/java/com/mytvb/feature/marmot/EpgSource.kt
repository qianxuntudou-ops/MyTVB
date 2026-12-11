package com.mytvb.feature.marmot

import android.content.Context
import android.util.Xml
import com.mytvb.core.common.log.AppLog
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.Reader
import java.io.StringReader
import java.util.concurrent.TimeUnit

/** 单条节目（epoch 秒区间）。 */
data class Programme(val title: String, val startEpoch: Long, val endEpoch: Long)

/** 当前 + 下一期节目；[NowNext.current] 为 null 表示当前落在节目间隙（只给下一期）。 */
data class NowNext(val current: Programme?, val next: Programme?)

/**
 * EPG 节目单（fanmingming/live 源，XMLTV 格式，2026-12-11 起）。
 *
 * 数据源：`e.xml`（约 6.4MB，123 频道 / 9 天滚动窗口），候选依次尝试：
 * ① live.fanmingming.cn（CF Pages）② live.fanmingming.com（GitHub Pages）
 * ③ raw.githubusercontent.com 直连 + 公益镜像链（与 [CloudChannelSource] 同款）。
 *
 * 设计要点：
 * - **磁盘缓存**：拉成功写 `filesDir/cloud_epg.xml` + 时间戳 `cloud_epg.fetch`，
 *   24h 内直接用缓存；全部候选失败静默回落旧缓存/旧内存表（播放主干无关，不打扰用户）。
 * - **流式解析**：[XmlPullParser] 两遍扫（第一遍收 `channel id → display-name` 匹配目标，
 *   第二遍只收匹配频道的 `programme`），不建整树；全表 123 频道，App 只留能匹配上的几十个。
 * - **名字匹配**：频道名与 EPG `channel id`/`display-name` 按 [normEpgKey] 归一化匹配，
 *   不依赖 tvg-id（两边命名风格不一，id 也可能缺）。
 * - 查询 [getNowNext]：内存表同步查（二分定位当前区间），解析在 IO 线程。
 */
object EpgSource {
    private const val TAG = "EpgSource"
    private const val CACHE_NAME = "cloud_epg.xml"

    /** 拉取成功时间戳（epoch 毫秒文本），判断缓存新鲜度用。 */
    private const val FETCH_STAMP_NAME = "cloud_epg.fetch"

    /** 缓存新鲜窗口：24h 内不重新拉取、不重复解析。 */
    private const val FRESH_WINDOW_MS = 24 * 60 * 60 * 1000L

    /** 每个候选 URL 的连接/读取超时。 */
    private const val HTTP_TIMEOUT_MS = 15_000L

    /** raw 兜底直链（前两个直链域不可达时走 raw + 镜像链）。 */
    private const val RAW_URL = "https://raw.githubusercontent.com/fanmingming/live/main/e.xml"

    /** 公益镜像前缀（拼在 raw URL 之前），与 CloudChannelSource 同列表。 */
    private val MIRRORS = listOf(
        "https://gh-proxy.com/",
        "https://ghfast.top/",
        "https://gh.monlor.com/",
        "https://gh-proxy.cc/",
        "https://ghproxy.net/",
    )

    /** 候选下载地址（依次尝试）：cn 直链 → com 直链 → raw 直连 → raw + 镜像链。 */
    internal fun candidates(): List<String> = buildList {
        add("https://live.fanmingming.cn/e.xml")
        add("https://live.fanmingming.com/e.xml")
        add(RAW_URL)
        MIRRORS.forEach { add(it + RAW_URL) }
    }

    /** OkHttp 简单 client（6.4MB 大文件流式落盘，HttpURLConnection 的 readBytes 不合适）。 */
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(HTTP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(HTTP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    /** XmlPullParser 工厂：生产走 android.util.Xml；单测 JVM 无实现类，注入假 parser。 */
    internal var newParser: () -> XmlPullParser = { Xml.newPullParser() }

    // ==================== 频道名归一化 ====================

    /**
     * 结尾修饰后缀剥离表。按 endsWith 循环剥离（顺序不敏感）；注意
     * `CCTV-5+体育赛事` 剥「体育赛事」得 `CCTV5+`（加号保留），`CCTV5` 不含任何后缀不受影响。
     */
    private val STRIP_SUFFIXES = listOf(
        "综合", "财经", "综艺", "中文国际", "体育赛事", "体育", "电影", "国防军事",
        "电视剧", "新闻", "少儿", "农业农村", "音乐", "奥林匹克",
        "HD", "高清", "50FPS", "HEVC", "4K",
    )

    /**
     * 频道名归一键：大写 → 去空格/横线 → 循环剥结尾修饰后缀。
     * `CCTV-1综合`→`CCTV1`、`CCTV-5+体育赛事`→`CCTV5+`、`CCTV 1`→`CCTV1`、
     * `CCTV13新闻`→`CCTV13`、`湖南卫视 50 FPS`→`湖南卫视`、`东方卫视`→`东方卫视`。
     */
    fun normEpgKey(channelName: String): String {
        var s = channelName.uppercase().replace(Regex("[\\s\u3000\\-\u2013\u2014]+"), "")
        if (s.isEmpty()) return ""
        var changed = true
        while (changed) {
            changed = false
            for (suffix in STRIP_SUFFIXES) {
                // 长度守卫防整个名字被剥空（如恰叫"高清"的频道保持原样）
                if (s.length > suffix.length && s.endsWith(suffix)) {
                    s = s.removeSuffix(suffix)
                    changed = true
                }
            }
        }
        return s
    }

    // ==================== 内存表与查询 ====================

    /** 内存表：normKey → 按 startEpoch 升序的节目列表。internal 仅供单测注入。 */
    @Volatile
    internal var loadedTable: Map<String, List<Programme>> = emptyMap()

    /**
     * 查频道当前/下一期节目（内存同步查，任意线程）。
     * @param nowEpochSec 固定 epoch 注入（单测不依赖真实时钟），缺省取当前时间
     * @return 频道无匹配/无节目数据返回 null；跨午夜与节目间隙由区间判定自然处理
     */
    fun getNowNext(channelName: String, nowEpochSec: Long = System.currentTimeMillis() / 1000): NowNext? {
        val list = loadedTable[normEpgKey(channelName)] ?: return null
        if (list.isEmpty()) return null
        // 二分找最后一个 start <= now 的节目
        var lo = 0
        var hi = list.lastIndex
        var idx = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (list[mid].startEpoch <= nowEpochSec) {
                idx = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        val current = list.getOrNull(idx)?.takeIf { it.endEpoch > nowEpochSec }
        // next = 紧邻下一条：idx=-1（now 在首个节目之前）取 list[0]，其余取 list[idx+1]，
        // 两种情况其 start 均恒 > now（二分定义保证），无需再判
        val next = list.getOrNull(idx + 1)
        if (current == null && next == null) return null
        return NowNext(current, next)
    }

    // ==================== 拉取 + 缓存 ====================

    /**
     * 确保 EPG 已拉取并解析（IO 线程调用，静默失败不抛）。
     * @param channelNames App 侧频道名集合（按 normEpgKey 过滤目标频道）
     * @return 内存表是否含可用 EPG 数据
     */
    fun ensureLoaded(context: Context, channelNames: Collection<String>): Boolean {
        val stamp = File(context.filesDir, FETCH_STAMP_NAME)
        val cache = File(context.filesDir, CACHE_NAME)
        val fresh = isStampFresh(stamp)
        // 24h 内且本进程已解析过：直接复用内存表（再次进页不重复下载/解析）
        if (fresh && loadedTable.isNotEmpty()) return true
        if (!fresh) {
            // 全部候选失败：旧缓存/旧内存表仍可用则沿用（静默，下一步解析旧缓存兜底）
            if (!downloadToCache(cache, stamp) && loadedTable.isNotEmpty()) return true
        }
        if (!cache.isFile || cache.length() == 0L) return false
        val parsed = runCatching { parseReaders({ cache.bufferedReader(Charsets.UTF_8) }, channelNames) }
            .onFailure { AppLog.w(TAG, "EPG 解析失败: ${it.message}") }
            .getOrDefault(emptyMap())
        if (parsed.isNotEmpty()) {
            loadedTable = parsed
            AppLog.i(TAG, "EPG 就绪: ${parsed.size} 个频道 / " +
                "${parsed.values.sumOf { it.size }} 条节目（${cache.length() / 1024}KB）")
            return true
        }
        return loadedTable.isNotEmpty()
    }

    /** 拉取时间戳是否在 24h 新鲜窗口内。 */
    private fun isStampFresh(stamp: File): Boolean = runCatching {
        stamp.isFile && System.currentTimeMillis() - stamp.readText().trim().toLong() < FRESH_WINDOW_MS
    }.getOrDefault(false)

    /**
     * 候选 URL 依次下载到临时文件，成功且内容像 XML 才替换缓存并记录时间戳。
     * @return 是否有新缓存落盘
     */
    private fun downloadToCache(cache: File, stamp: File): Boolean {
        val tmp = File(cache.parentFile, "$CACHE_NAME.tmp")
        for (url in candidates()) {
            if (!downloadOne(url, tmp)) continue
            // 完整性粗校验：开头须是 XML（防镜像返回错误页/半截文件占坑）
            val head = runCatching {
                tmp.inputStream().use { ins -> ByteArray(64).also { ins.read(it) }.decodeToString() }
            }.getOrDefault("")
            if (!head.trimStart('\uFEFF', ' ', '\n', '\r').startsWith("<")) {
                AppLog.w(TAG, "EPG 内容非 XML，跳过: ${url.take(60)}")
                tmp.delete()
                continue
            }
            cache.delete()
            if (!tmp.renameTo(cache)) {
                AppLog.w(TAG, "EPG 缓存替换失败: ${url.take(60)}")
                tmp.delete()
                continue
            }
            runCatching { stamp.writeText(System.currentTimeMillis().toString()) }
                .onFailure { AppLog.w(TAG, "EPG 时间戳写入失败: ${it.message}") }
            AppLog.i(TAG, "EPG 拉取成功: ${cache.length() / 1024}KB ← ${url.take(50)}")
            return true
        }
        tmp.delete()
        AppLog.w(TAG, "EPG 全部候选拉取失败，沿用旧缓存（若有）")
        return false
    }

    /** 单个候选下载：OkHttp 流式读 body 直落临时文件，异常/非 2xx 一律 false。 */
    private fun downloadOne(url: String, tmp: File): Boolean {
        return try {
            val req = Request.Builder().url(url).header("User-Agent", "MyTVB").build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    AppLog.w(TAG, "EPG HTTP ${resp.code}: ${url.take(60)}")
                    return false
                }
                val body = resp.body ?: return false
                body.byteStream().use { input ->
                    tmp.outputStream().use { output -> input.copyTo(output) }
                }
                tmp.length() > 0L
            }
        } catch (e: Exception) {
            AppLog.w(TAG, "EPG 下载异常 ${e.javaClass.simpleName}: ${url.take(60)}")
            tmp.delete()
            false
        }
    }

    // ==================== XMLTV 流式解析 ====================

    /** 单测入口：对 XML 文本跑两遍流式扫描，返回按频道分组的节目表。 */
    internal fun parse(xml: String, targetNames: Collection<String>): Map<String, List<Programme>> =
        parseReaders({ StringReader(xml) }, targetNames)

    /** 两遍流式扫：第一遍定 channelId→normKey 匹配集，第二遍只收匹配频道的 programme。 */
    private fun parseReaders(readerProvider: () -> Reader, targetNames: Collection<String>): Map<String, List<Programme>> {
        val targetKeys = targetNames.mapTo(HashSet()) { normEpgKey(it) }
        val wanted = HashMap<String, String>() // channelId → normKey
        readerProvider().use { scanChannelDefs(it, targetKeys, wanted) }
        if (wanted.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, MutableList<Programme>>()
        readerProvider().use { scanProgrammes(it, wanted, result) }
        result.values.forEach { it.sortBy(Programme::startEpoch) }
        return result
    }

    /**
     * 第一遍：扫 `<channel id=...>` 块，任一 `<display-name>` 归一化命中目标即收该 id。
     * XMLTV 允许一个 channel 带多个 display-name（如「CCTV-1」+「CCTV1综合」），逐个核对。
     */
    private fun scanChannelDefs(reader: Reader, targetKeys: Set<String>, out: MutableMap<String, String>) {
        val parser = newParser()
        parser.setInput(reader)
        var chanId: String? = null
        var displayNames: MutableList<String>? = null
        var inDisplayName = false
        val textBuf = StringBuilder()
        while (true) {
            when (parser.next()) {
                XmlPullParser.START_DOCUMENT -> Unit // 首次 next 可能返回文档起始，跳过
                XmlPullParser.END_DOCUMENT -> return
                XmlPullParser.START_TAG -> when (parser.name) {
                    "channel" -> {
                        chanId = parser.getAttributeValue(null, "id")
                        displayNames = if (chanId != null) ArrayList() else null
                    }
                    "display-name" -> if (displayNames != null) {
                        inDisplayName = true
                        textBuf.setLength(0)
                    }
                }
                XmlPullParser.TEXT -> if (inDisplayName) textBuf.append(parser.text)
                XmlPullParser.END_TAG -> when (parser.name) {
                    "display-name" -> {
                        if (inDisplayName) {
                            displayNames?.add(textBuf.toString().trim())
                            inDisplayName = false
                        }
                    }
                    "channel" -> {
                        val id = chanId
                        val names = displayNames
                        if (id != null && names != null && !out.containsKey(id)) {
                            val hit = names.firstOrNull { normEpgKey(it) in targetKeys }
                            if (hit != null) out[id] = normEpgKey(hit)
                        }
                        chanId = null
                        displayNames = null
                    }
                }
            }
        }
    }

    /**
     * 第二遍：扫 `<programme channel=... start=... stop=...>`，只收 wanted 频道的 title。
     * sub-title/desc 直接跳过（不收文本，省内存）。
     */
    private fun scanProgrammes(reader: Reader, wanted: Map<String, String>, out: MutableMap<String, MutableList<Programme>>) {
        val parser = newParser()
        parser.setInput(reader)
        var chan: String? = null
        var start = Long.MIN_VALUE
        var stop = Long.MIN_VALUE
        var inTitle = false
        val titleBuf = StringBuilder()
        while (true) {
            when (parser.next()) {
                XmlPullParser.START_DOCUMENT -> Unit
                XmlPullParser.END_DOCUMENT -> return
                XmlPullParser.START_TAG -> when (parser.name) {
                    "programme" -> {
                        chan = parser.getAttributeValue(null, "channel")
                        start = parseXmltvTime(parser.getAttributeValue(null, "start"))
                        stop = parseXmltvTime(parser.getAttributeValue(null, "stop"))
                    }
                    "title" -> if (chan != null && wanted.containsKey(chan)) {
                        inTitle = true
                        titleBuf.setLength(0)
                    }
                }
                XmlPullParser.TEXT -> if (inTitle) titleBuf.append(parser.text)
                XmlPullParser.END_TAG -> when (parser.name) {
                    "title" -> inTitle = false
                    "programme" -> {
                        val id = chan
                        val key = id?.let { wanted[it] }
                        if (key != null && start != Long.MIN_VALUE) {
                            out.getOrPut(key) { ArrayList() }.add(
                                Programme(
                                    title = titleBuf.toString().trim(),
                                    startEpoch = start,
                                    endEpoch = if (stop != Long.MIN_VALUE) stop else start,
                                )
                            )
                        }
                        chan = null
                        start = Long.MIN_VALUE
                        stop = Long.MIN_VALUE
                        inTitle = false
                    }
                }
            }
        }
    }

    /**
     * XMLTV 时间 `yyyyMMddHHmmss +0800`（日期与偏移间有空格）→ epoch 秒。
     * 偏移按 `±HHMM` 换算；畸形输入返回 [Long.MIN_VALUE] 调用方跳过该条。
     */
    internal fun parseXmltvTime(raw: String?): Long {
        if (raw.isNullOrBlank()) return Long.MIN_VALUE
        val s = raw.trim()
        if (s.length < 14 || s.take(14).any { it !in '0'..'9' }) return Long.MIN_VALUE
        val year = s.substring(0, 4).toInt()
        val month = s.substring(4, 6).toInt()
        val day = s.substring(6, 8).toInt()
        val hour = s.substring(8, 10).toInt()
        val minute = s.substring(10, 12).toInt()
        val second = s.substring(12, 14).toInt()
        if (month !in 1..12 || day !in 1..31 || hour > 23 || minute > 59 || second > 59) return Long.MIN_VALUE
        val offsetSec = Regex("([+-])(\\d{2})(\\d{2})").find(s.drop(14))?.let { m ->
            val sign = if (m.groupValues[1] == "-") -1L else 1L
            sign * (m.groupValues[2].toLong() * 3600 + m.groupValues[3].toLong() * 60)
        } ?: 0L
        return daysFromCivil(year, month, day) * 86400L + hour * 3600L + minute * 60L + second - offsetSec
    }

    /** 公历日期 → 距 1970-01-01 的天数（Howard Hinnant civil 算法，纯整数运算，免历法对象）。 */
    private fun daysFromCivil(y: Int, m: Int, d: Int): Long {
        val yy = if (m <= 2) y - 1 else y
        val era = (if (yy >= 0) yy else yy - 399) / 400
        val yoe = yy - era * 400                                  // [0, 399]
        val doy = (153 * (if (m > 2) m - 3 else m + 9) + 2) / 5 + d - 1  // [0, 365]
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy           // [0, 146096]
        return era * 146097L + doe - 719468L
    }
}
