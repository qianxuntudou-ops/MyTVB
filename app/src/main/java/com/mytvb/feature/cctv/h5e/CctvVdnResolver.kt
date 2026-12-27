package com.mytvb.feature.cctv.h5e

import com.mytvb.core.common.log.AppLog
import com.mytvb.feature.cctv.CctvLiveQuality
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * CCTV 直播流地址解析器（issue#106 阶段二：vdn 接口直调，摆脱 WebView）。
 *
 * 官方 tv.cctv.com 播放器 internally 走 vdn.live.cntv.cn 拿加密 HLS（hls_cdrm）清单：
 * `GET /api/v3/vdn/live?channel=cctv1&vn=1&pdrm=1&uid=<md5随机>&hbss=<毫秒时间戳>`
 * Header `auth-key: <t>-<nonce>-<md5(channel + t + nonce + 盐)>`，盐为播放器内置常量。
 * 返回 `ack=yes` + `manifest.hls_cdrm`（备用 `backup.hls_cdrm`），清单与分片请求需带
 * `Referer: https://tv.cctv.com/`。
 * 两个端点（vdnx/vdnxbk）容错轮询。签名/端点/盐对齐 TvWasm/cjs 站点插件 main.js。
 */
object CctvVdnResolver {

    private const val TAG = "CctvVdnResolver"

    private val ENDPOINTS = arrayOf(
        "https://vdnx.live.cntv.cn/api/v3/vdn/live",
        "https://vdnxbk.live.cntv.cn/api/v3/vdn/live"
    )
    private const val SALT = "a4220a71b31746908fa3e7fdd7a6852a"
    const val REFERER = "https://tv.cctv.com/"

    /** 解析失败统一异常（消息面向日志）。 */
    class VdnResolveException(message: String) : Exception(message)

    data class CctvLiveStream(
        /**
         * 兜底 master 清单 URL（已按画质档 [CctvLiveQuality.bRange] 改写 b= 码率窗口；
         * 未选档时保留原窗口）。选定成功时播放走 [selectedMediaUrl]，本字段仅备用。
         */
        val hlsUrl: String,
        val referer: String,
        /**
         * master 清单中的最高变体码率（kbps，探测失败=0）。
         * 2026-11-30 画质校验用：≥3000 说明该频道有 1080p 变体（真假另由解码高度运行时判定），
         * =1800 说明最高只有 720p（如央3/6/8 服务端只配两档）。
         */
        val maxVariantKbps: Int = 0,
        /** 选定变体 media playlist 的绝对 URL；null 表示选定失败（回退 [hlsUrl] 兜底）。 */
        val selectedMediaUrl: String? = null,
        /** 选定变体的码率（kbps），锁档日志与「频道无 1080p 变体」判定用。 */
        val selectedBandwidthKbps: Int = 0,
        /** 选定变体声明分辨率（形如 "1920x1080"）；未声明 RESOLUTION 为 null。 */
        val selectedResolution: String? = null
    )

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    /** 解析结果短缓存（issue#106 换台提速：来回切台秒切）。nTv 同链路缓存 10 分钟，说明 URL 有效期充足，保守取 2 分钟。 */
    private const val RESOLVE_CACHE_MS = 120_000L

    /**
     * 按频道缓存的解析原始结果：vdn 请求 + 宽窗口 master 拉取在网络侧只做一次，
     * 换画质档（不同 bRange）时对同一份 [masterText] 原文在内存里重新选档，不发请求。
     */
    internal data class RawResolve(
        /** vdn 下发的 master URL 原样（未改写 b=）。 */
        val masterUrl: String,
        val referer: String,
        /** 宽窗口探测 URL（masterUrl 改写 b=200-9999），选定变体的绝对化基址。 */
        val wideUrl: String,
        /** 宽窗口 master 原文（全量变体）；拉取失败为 null。 */
        val masterText: String?,
        /** master 全量变体最高 BANDWIDTH（kbps；masterText 为 null 时为 0）。 */
        val maxVariantKbps: Int,
        val at: Long
    )

    private val resolveCache = HashMap<String, RawResolve>()

    private fun md5(s: String): String {
        val d = MessageDigest.getInstance("MD5").digest(s.toByteArray())
        return d.joinToString("") { "%02x".format(it) }
    }

    /**
     * 解析频道直播流。IO 线程执行；两个端点轮询，全部失败抛 [VdnResolveException]。
     *
     * 2026-12-27 起选档：vdn 请求 + 宽窗口 master 拉取按频道缓存（[RawResolve]），档位
     * 选定在内存里对缓存原文现算（换画质档不触发网络请求）。选定成功时播放走
     * [CctvLiveStream.selectedMediaUrl]（变体 media playlist 绝对 URL，CDN 不认 b= 参数
     * 如网宿也能锁档）；选定失败为 null，调用方回退 [CctvLiveStream.hlsUrl]（按档位改写
     * b= 的 master URL，与 CDN 收窗旧行为一致）。
     *
     * @param channelId 频道 id（tv.cctv.com/live/<id>，如 cctv1/cctvchild）
     * @param quality 目标画质档；null 表示不锁档（master 原样下发）
     */
    suspend fun resolveLive(channelId: String, quality: CctvLiveQuality?): CctvLiveStream =
        withContext(Dispatchers.IO) {
            synchronized(resolveCache) {
                resolveCache[channelId]?.let { entry ->
                    if (System.currentTimeMillis() - entry.at < RESOLVE_CACHE_MS) {
                        AppLog.i(TAG, "vdn 解析缓存命中 channel=$channelId quality=${quality?.label ?: "-"} age=${System.currentTimeMillis() - entry.at}ms")
                        val cached = assembleStream(entry, quality)
                        logSelection(channelId, entry, cached, quality)
                        return@withContext cached
                    }
                    resolveCache.remove(channelId)
                }
            }
            val uid = md5(System.currentTimeMillis().toString() + Math.random())
            var lastError = ""
            for (endpoint in ENDPOINTS) {
                val resolved = try {
                    resolveEndpoint(endpoint, channelId, uid)
                } catch (e: Exception) {
                    lastError = "${e.javaClass.simpleName}: ${e.message}"
                    null
                }
                if (resolved != null) {
                    AppLog.i(TAG, "vdn 解析成功 channel=$channelId endpoint=${endpoint.substringAfter("//").take(20)} quality=${quality?.label ?: "-"}")
                    synchronized(resolveCache) {
                        resolveCache[channelId] = resolved
                        if (resolveCache.size > 8) {
                            resolveCache.keys.take(resolveCache.size - 8).forEach(resolveCache::remove)
                        }
                    }
                    val stream = assembleStream(resolved, quality)
                    logSelection(channelId, resolved, stream, quality)
                    return@withContext stream
                } else if (lastError.isBlank()) {
                    lastError = "endpoint $endpoint no hls_cdrm"
                }
            }
            throw VdnResolveException("vdn 直播解析失败 channel=$channelId last=$lastError")
        }

    /**
     * 选档组装（纯内存，不打日志）：对宽窗口 master 原文按 [quality] 选定唯一变体。
     * quality 为 null（不锁档）或 master 原文缺失时无选定；选定失败时 selectedMediaUrl=
     * null，hlsUrl 仍按档位改写 b= 兜底（与 CDN 收窗旧行为一致）。
     */
    internal fun assembleStream(raw: RawResolve, quality: CctvLiveQuality?): CctvLiveStream {
        val fallbackUrl = quality?.let { replaceBRange(raw.masterUrl, it.bRange) } ?: raw.masterUrl
        val picked = if (quality != null && raw.masterText != null) {
            CctvHlsVariantSelector.pick(raw.masterText, raw.wideUrl, quality, raw.maxVariantKbps)
        } else {
            null
        }
        return CctvLiveStream(
            hlsUrl = fallbackUrl,
            referer = raw.referer,
            maxVariantKbps = raw.maxVariantKbps,
            selectedMediaUrl = picked?.absoluteUrl,
            selectedBandwidthKbps = picked?.bandwidthKbps ?: 0,
            selectedResolution = picked?.width?.takeIf { it > 0 && picked.height > 0 }
                ?.let { "${it}x${picked.height}" }
        )
    }

    /** 选档结果日志：成功打锁档摘要；失败打 w 附窗口与最高码率（含 master 拉取失败）。 */
    private fun logSelection(channelId: String, raw: RawResolve, stream: CctvLiveStream, quality: CctvLiveQuality?) {
        if (quality == null) return
        val window = quality.selectWindowKbps(raw.maxVariantKbps)
        if (stream.selectedMediaUrl != null) {
            AppLog.i(TAG, "锁档 bw=${stream.selectedBandwidthKbps}k res=${stream.selectedResolution ?: "?"} window=${window.first}-${window.last} channel=$channelId")
        } else {
            AppLog.w(TAG, "变体选定失败 window=${window.first}-${window.last} maxKbps=${raw.maxVariantKbps} channel=$channelId")
        }
    }

    /** 单端点解析：失败/无 hls_cdrm 返回 null（不抛，由调用方轮询下一端点）。 */
    private fun resolveEndpoint(endpoint: String, channelId: String, uid: String): RawResolve? {
        val t = System.currentTimeMillis()
        val nonce = (100..1000).random()
        val auth = "$t-$nonce-${md5(channelId + t + nonce + SALT)}"
        val url = "$endpoint?channel=$channelId&vn=1&pdrm=1&uid=$uid&hbss=$t"
        val request = Request.Builder()
            .url(url)
            .header("Referer", REFERER)
            .header("auth-key", auth)
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) return null
            val json = JSONObject(body)
            if (json.optString("ack") != "yes") return null
            val manifest = json.optJSONObject("manifest")
            val backup = json.optJSONObject("backup")
            var hls = manifest?.optString("hls_cdrm").orEmpty()
            if (hls.isBlank()) hls = backup?.optString("hls_cdrm").orEmpty()
            if (hls.isBlank()) return null
            // 宽窗口（b=200-9999）拉一次全量 master：原文供选档、最高 BANDWIDTH 供画质档
            // 可用性判断。失败不影响主流程（masterText=null 时走 CDN 收窗兜底，同旧探测）。
            val wideUrl = replaceBRange(hls, "200-9999")
            val (masterText, maxKbps) = fetchWideMaster(wideUrl, REFERER)
            return RawResolve(
                masterUrl = hls,
                referer = REFERER,
                wideUrl = wideUrl,
                masterText = masterText,
                maxVariantKbps = maxKbps,
                at = System.currentTimeMillis()
            )
        }
    }

    /** 拉宽窗口 master 原文并取最高变体 BANDWIDTH（kbps）。失败返回 (null, 0)，不影响主流程。 */
    private fun fetchWideMaster(wideUrl: String, referer: String): Pair<String?, Int> {
        return try {
            val request = Request.Builder().url(wideUrl).header("Referer", referer).get().build()
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return null to 0
                val body = resp.body?.string().orEmpty()
                val maxKbps = CctvHlsVariantSelector.parseVariants(body, wideUrl)
                    .maxOfOrNull { it.bandwidthKbps } ?: 0
                body to maxKbps
            }
        } catch (e: Exception) {
            null to 0
        }
    }

    /** 替换 URL 的 `b=低-高` 码率窗口；URL 原本无 b= 参数则追加。 */
    private fun replaceBRange(url: String, bRange: String): String {
        return if (Regex("[?&]b=\\d+-\\d+").containsMatchIn(url)) {
            url.replace(Regex("([?&])b=\\d+-\\d+"), "$1b=$bRange")
        } else {
            url + (if (url.contains('?')) "&" else "?") + "b=$bRange"
        }
    }
}
