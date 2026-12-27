package com.mytvb.feature.radio.data

import android.content.Context
import com.mytvb.core.common.log.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.koin.mp.KoinPlatform
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 云端收音机线路音质排名（GitHub 每日实测产物 `output/radio_ranks.json`）。
 *
 * 拉取策略与 [com.mytvb.feature.marmot.CloudChannelSource] 一致：
 * raw 直连（短超时 3s）→ 公益镜像前缀 → jsDelivr，按 `generated_at` 拒绝旧版覆盖缓存。
 */
class RadioRankSource(
    private val context: Context,
    private val client: OkHttpClient = defaultClient(),
) {
    companion object {
        private const val TAG = "RadioRankSource"
        private const val CACHE_NAME = "radio_ranks.json"
        private const val USER_AGENT = "MyTVB"

        private const val RAW_CONNECT_TIMEOUT_MS = 3_000L
        private const val MIRROR_CONNECT_TIMEOUT_MS = 8_000L
        private const val READ_TIMEOUT_MS = 15_000L

        private const val RAW_URL =
            "https://raw.githubusercontent.com/qianxuntudou-ops/MyTVB-live-sources/main/output/radio_ranks.json"

        // jsDelivr 兜底。2026-12-27 实测 cdn 节点对 main 分支返回旧内容，换 fastly 节点
        private const val JSDELIVR_URL =
            "https://fastly.jsdelivr.net/gh/qianxuntudou-ops/MyTVB-live-sources@main/output/radio_ranks.json"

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

        val instance: RadioRankSource by lazy {
            val appContext = KoinPlatform.getKoin().get<Context>()
            RadioRankSource(appContext.applicationContext)
        }

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(MIRROR_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()

        /**
         * 纯函数解析 `radio_ranks.json`：返回 `(generated_at, stationId -> slot 优先序列表)`。
         * 只保留 `ok == true` 的线路并维持原顺序；JSON 异常、缺字段或类型不符均返回 `null to emptyMap()`。
         */
        fun parse(text: String): Pair<String?, Map<String, List<String>>> {
            if (text.isBlank()) return null to emptyMap()
            return try {
                val root = JSONObject(text)
                val stations = root.optJSONObject("stations") ?: return null to emptyMap()
                val generatedAt = if (root.isNull("generated_at")) {
                    null
                } else {
                    root.optString("generated_at").trim().ifEmpty { null }
                }

                val ranks = LinkedHashMap<String, List<String>>()
                val keys = stations.keys()
                while (keys.hasNext()) {
                    val stationId = keys.next()
                    val stationObj = stations.optJSONObject(stationId) ?: continue
                    val lines = stationObj.optJSONArray("lines") ?: continue
                    val slots = ArrayList<String>(lines.length())
                    for (i in 0 until lines.length()) {
                        val line = lines.optJSONObject(i) ?: continue
                        if (line.opt("ok") != true) continue
                        val slot = if (line.isNull("slot")) "" else line.optString("slot").trim()
                        if (slot.isNotEmpty() && !slots.contains(slot)) {
                            slots.add(slot)
                        }
                    }
                    if (slots.isNotEmpty()) {
                        ranks[stationId] = slots
                    }
                }
                generatedAt to ranks
            } catch (_: Exception) {
                null to emptyMap()
            }
        }
    }

    private fun cacheFile(): File = File(context.filesDir, CACHE_NAME)

    private fun candidates(): List<String> {
        val list = ArrayList<String>(MIRRORS.size + 2)
        list += RAW_URL
        MIRRORS.forEach { list += it + RAW_URL }
        list += JSDELIVR_URL
        return list
    }

    /** 同步读取磁盘缓存；无缓存或损坏返回空 map。 */
    fun loadCached(): Map<String, List<String>> {
        val file = cacheFile()
        if (!file.isFile || file.length() == 0L) return emptyMap()
        return try {
            parse(file.readText(Charsets.UTF_8)).second
        } catch (e: Exception) {
            AppLog.w(TAG, "读取线路排名缓存失败", e)
            emptyMap()
        }
    }

    /**
     * 拉取云端线路排名（带镜像轮换），比缓存更新则写盘并返回新表；全部失败返回空 map。
     */
    suspend fun fetchAndCache(): Map<String, List<String>> = withContext(Dispatchers.IO) {
        val cachedGen = readCachedGeneratedAt()
        for (url in candidates()) {
            val connectTimeoutMs = if (url == RAW_URL) RAW_CONNECT_TIMEOUT_MS else MIRROR_CONNECT_TIMEOUT_MS
            val body = try {
                httpGet(url, connectTimeoutMs)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "拉取失败，尝试下一个候选: ${url.take(60)} (${e.message})")
                continue
            }
            if (body.isNullOrBlank()) {
                AppLog.w(TAG, "响应为空，尝试下一个候选: ${url.take(60)}")
                continue
            }

            val (gen, ranks) = parse(body)
            if (ranks.isEmpty()) {
                AppLog.w(TAG, "排名表解析为空，尝试下一个候选: ${url.take(60)}")
                continue
            }
            if (cachedGen != null && (gen == null || gen <= cachedGen)) {
                AppLog.w(TAG, "候选版本不比缓存新($gen <= $cachedGen)，跳过: ${url.take(50)}")
                continue
            }

            writeCache(body)
            AppLog.i(TAG, "线路排名拉取成功: ${ranks.size} 台, generated_at=$gen (${url.take(50)})")
            return@withContext ranks
        }
        AppLog.w(TAG, "全部候选均未取得更新的线路排名，沿用现有缓存")
        emptyMap()
    }

    private fun readCachedGeneratedAt(): String? {
        val file = cacheFile()
        if (!file.isFile || file.length() == 0L) return null
        return try {
            parse(file.readText(Charsets.UTF_8)).first
        } catch (_: Exception) {
            null
        }
    }

    private fun httpGet(url: String, connectTimeoutMs: Long): String? {
        val callClient = client.newBuilder()
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        callClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                AppLog.w(TAG, "HTTP ${response.code}: ${url.take(60)}")
                return null
            }
            return response.body?.string()
        }
    }

    private fun writeCache(body: String) {
        var tmp: File? = null
        try {
            val target = cacheFile()
            val dir = target.parentFile
            if (dir != null && !dir.exists()) {
                dir.mkdirs()
            }
            val tmpFile = File(dir, "$CACHE_NAME.tmp.${System.nanoTime()}").also { tmp = it }
            tmpFile.writeText(body, Charsets.UTF_8)
            if (!tmpFile.renameTo(target)) {
                if (target.exists()) {
                    target.delete()
                }
                if (!tmpFile.renameTo(target)) {
                    tmpFile.delete()
                    AppLog.w(TAG, "覆盖写入线路排名缓存失败")
                }
            }
        } catch (e: Exception) {
            tmp?.delete()
            AppLog.w(TAG, "写入线路排名缓存失败", e)
        }
    }
}
