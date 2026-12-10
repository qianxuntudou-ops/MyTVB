package com.mytvb.feature.player.sponsor

import android.content.Context
import com.mytvb.R
import com.mytvb.core.common.json.GsonHolder
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.mytvb.core.common.log.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

object SponsorBlockRepository {

    private const val BASE_URL = "https://bsb.prts.cc/api"
    /**
     * 镜像节点（社区复活版，github.com/BilibiliSponsorBlock/plugin，2026-12 起）。
     * 旧官方服务 bsbsb.top / 154.222.28.109 已于 2026-12-04 关停（恒 404），不再保留。
     * 主站不可达或返回 404（服务关停）时回退到这里；无标注视频在新服务返回 200 空数组，不会误触回退。
     */
    private const val FALLBACK_BASE_URL = "https://bsb.mugendaimewtype.com/api"
    private const val PREFS = "sponsor_server"
    private const val KEY_CUSTOM_BASE_URL = "custom_base_url"
    private const val TAG = "SponsorBlock"
    private const val CACHE_TTL_MS = 30 * 60 * 1000L
    // 无 context 时的中文回退（兼容未传 context 的旧调用方）
    private const val CONNECTION_ERROR_FALLBACK = "空降助手连接失败，请检查网络"

    private val gson = GsonHolder.DEFAULT

    /**
     * 自定义服务器地址（issue#193 建议落地：主备内置地址全挂时有处可去）。
     * 空串=未自定义，走内置 主→镜像 链；非空=唯一生效，失败明确报错不静默回退
     * （用户指定的往往是自建/新社区实例，静默回退内置旧服务会拿到不一致数据）。
     */
    fun customBaseUrl(): String = try {
        com.mytvb.MyBLBLApplication.instance.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_CUSTOM_BASE_URL, null)?.trim().orEmpty()
    } catch (e: Exception) {
        // 单测 JVM / 进程早期 instance 未初始化：视为未自定义
        ""
    }

    /** 写入自定义地址（空=清除恢复内置）。写后清片段缓存防旧服务数据串味。 */
    fun setCustomBaseUrl(raw: String) {
        val app = com.mytvb.MyBLBLApplication.instance.applicationContext
        val normalized = normalizeBaseUrl(raw)
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (normalized.isEmpty()) prefs.edit().remove(KEY_CUSTOM_BASE_URL).apply()
        else prefs.edit().putString(KEY_CUSTOM_BASE_URL, normalized).apply()
        cache.clear()
    }

    /** 地址规范化：trim、去尾斜杠；不以 /api 结尾的补上（请求按 $base/status 等拼接）。 */
    internal fun normalizeBaseUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        return when {
            trimmed.isEmpty() -> ""
            trimmed.endsWith("/api") -> trimmed
            else -> "$trimmed/api"
        }
    }

    /** 生效 base 列表：自定义非空=唯一；否则内置 主→镜像。 */
    internal fun effectiveBaseUrls(): List<String> {
        val custom = normalizeBaseUrl(customBaseUrl())
        return if (custom.isEmpty()) listOf(BASE_URL, FALLBACK_BASE_URL) else listOf(custom)
    }

    private fun connectionError(context: Context?): String =
        context?.getString(R.string.player_sponsor_error_connection) ?: CONNECTION_ERROR_FALLBACK

    private data class CacheEntry(
        val segments: List<SponsorSegment>,
        val timestamp: Long = System.currentTimeMillis()
    )

    private val cache = ConcurrentHashMap<String, CacheEntry>()

    data class HashVideoResponse(
        val videoID: String = "",
        val segments: List<SponsorSegment> = emptyList()
    )

    /**
     * 探测单域名 /status：null=成功，-1=网络不可达（可回退），-2=其它异常，其余为 HTTP 状态码。
     */
    private fun probeStatusOnce(baseUrl: String): Int? = try {
        val request = Request.Builder()
            .url("$baseUrl/status")
            .header("User-Agent", "MyBLBL/1.0")
            .header("origin", "com.mytvb")
            .header("x-ext-version", "0.13.0")
            .get()
            .build()

        client.newCall(request).execute().use { response ->
            if (response.code == 200) null else response.code
        }
    } catch (e: IOException) {
        AppLog.e(TAG, "连通性测试失败: ${e.message} base=$baseUrl")
        -1
    } catch (e: Exception) {
        AppLog.e(TAG, "连通性测试异常: ${e.message}", e)
        -2
    }

    suspend fun testConnection(context: Context? = null): String? = withContext(Dispatchers.IO) {
        val baseUrls = effectiveBaseUrls()
        val primary = probeStatusOnce(baseUrls[0])
        // -1=网络不可达；404=服务端关停/路由不存在（bsbsb.top 关停事故的形态），也视为可回退
        val probe = if ((primary == -1 || primary == 404) && baseUrls.size > 1) {
            AppLog.w(TAG, "连通性测试主站不可用($primary)，回退镜像 ${baseUrls[1]}")
            probeStatusOnce(baseUrls[1])
        } else {
            primary
        }
        when (probe) {
            null -> null
            -1 -> connectionError(context)
            -2 -> context?.getString(R.string.player_sponsor_test_failed) ?: "空降助手测试失败"
            else -> context?.getString(R.string.player_sponsor_service_error_format, probe)
                ?: "空降助手服务异常 (${probe})"
        }
    }

    /** 单域名拉取探测；返回 (展示文案, 是否网络不可达可回退)。 */
    private fun probeFetchOnce(baseUrl: String, context: Context?): Pair<String, Boolean> {
        return try {
            val url = "$baseUrl/skipSegments/a1b2?category=sponsor"
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "MyBLBL/1.0")
                .header("origin", "com.mytvb")
                .header("x-ext-version", "0.13.0")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                if (response.code != 200) {
                    // 404=服务关停/路由不存在，与网络不可达同视为可回退镜像重试
                    return (
                        context?.getString(R.string.player_sponsor_test_api_error_format, response.code)
                            ?: "测试失败：API 返回 ${response.code}"
                        ) to (response.code == 404)
                }

                val body = response.body?.string()
                if (body == null) {
                    return (
                        context?.getString(R.string.player_sponsor_test_empty_response)
                            ?: "测试失败：响应为空"
                        ) to false
                }
                val type = object : TypeToken<List<HashVideoResponse>>() {}.type
                val videos = gson.fromJson<List<HashVideoResponse>>(body, type)
                val totalSegments = videos.sumOf { it.segments.size }
                val message = if (totalSegments > 0) {
                    context?.getString(R.string.player_sponsor_test_pass_segments_format, totalSegments)
                        ?: "测试通过：解析正常，获取到 $totalSegments 个片段"
                } else {
                    context?.getString(R.string.player_sponsor_test_pass_no_data)
                        ?: "测试通过：连接和解析正常（当前无测试数据）"
                }
                message to false
            }
        } catch (e: IOException) {
            AppLog.w(TAG, "片段拉取测试网络失败: ${e.message} base=$baseUrl")
            val message = context?.getString(R.string.player_sponsor_test_error_message_format, e.message ?: "")
                ?: "测试失败：${e.message}"
            message to true
        } catch (e: Exception) {
            AppLog.e(TAG, "片段拉取测试失败: ${e.message}", e)
            val message = context?.getString(R.string.player_sponsor_test_error_message_format, e.message ?: "")
                ?: "测试失败：${e.message}"
            message to false
        }
    }

    suspend fun testFetch(context: Context? = null): String = withContext(Dispatchers.IO) {
        val baseUrls = effectiveBaseUrls()
        val (primaryMessage, networkFailure) = probeFetchOnce(baseUrls[0], context)
        if (networkFailure && baseUrls.size > 1) {
            AppLog.w(TAG, "片段拉取测试主站不可用，回退镜像 ${baseUrls[1]}")
            return@withContext probeFetchOnce(baseUrls[1], context).first
        }
        primaryMessage
    }

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    data class SegmentResult(
        val segments: List<SponsorSegment> = emptyList(),
        val error: String? = null
    )

    /** 单次请求结果。[networkFailure]/[notFound] 为真表示可回退镜像重试；[cacheable] 为真才写缓存。 */
    private data class FetchAttempt(
        val result: SegmentResult,
        val networkFailure: Boolean = false,
        val notFound: Boolean = false,
        val cacheable: Boolean = false
    )

    suspend fun getSegments(
        bvid: String,
        cid: Long = 0L,
        categories: List<String> = SponsorSegment.ALL_CATEGORIES
    ): SegmentResult = withContext(Dispatchers.IO) {
        val cacheKey = "$bvid:$cid"
        cache[cacheKey]?.let { entry ->
            if (System.currentTimeMillis() - entry.timestamp < CACHE_TTL_MS) {
                return@withContext SegmentResult(entry.segments)
            }
            cache.remove(cacheKey)
        }

        val baseUrls = effectiveBaseUrls()
        val primary = requestSegmentsOnce(baseUrls[0], bvid, cid, categories)
        // 404=服务关停/异常（与"无标注"区分：新服务无标注返回 200 空数组），与网络不可达一样回退镜像
        val attempt = if ((primary.networkFailure || primary.notFound) && baseUrls.size > 1) {
            AppLog.w(TAG, "$bvid: 主站不可用(${if (primary.notFound) "404" else "网络"})，回退镜像 ${baseUrls[1]}")
            requestSegmentsOnce(baseUrls[1], bvid, cid, categories)
        } else {
            primary
        }
        if (attempt.cacheable) {
            cache[cacheKey] = CacheEntry(attempt.result.segments)
        }
        attempt.result
    }

    private fun requestSegmentsOnce(
        baseUrl: String,
        bvid: String,
        cid: Long,
        categories: List<String>
    ): FetchAttempt {
        return try {
            val hashPrefix = sha256Prefix(bvid)
            val params = buildList {
                categories.forEach { add("category=$it") }
            }
            val url = "$baseUrl/skipSegments/$hashPrefix?${params.joinToString("&")}"

            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "MyBLBL/1.0")
                .header("origin", "com.mytvb")
                .header("x-ext-version", "0.13.0")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                when (response.code) {
                    200 -> {
                        val body = response.body?.string() ?: return FetchAttempt(SegmentResult())
                        val type = object : TypeToken<List<HashVideoResponse>>() {}.type
                        val videos = gson.fromJson<List<HashVideoResponse>>(body, type)
                        val allSegments = selectSegments(videos, bvid, cid)
                        val segments = normalizeSegments(allSegments)
                        FetchAttempt(SegmentResult(segments), cacheable = true)
                    }
                    404 -> FetchAttempt(SegmentResult(), notFound = true)
                    else -> {
                        AppLog.w(TAG, "$bvid: API error ${response.code} base=$baseUrl")
                        FetchAttempt(SegmentResult(error = "空降助手服务异常 (${response.code})"))
                    }
                }
            }
        } catch (e: IOException) {
            AppLog.w(TAG, "$bvid: ${e.message} base=$baseUrl")
            FetchAttempt(SegmentResult(error = CONNECTION_ERROR_FALLBACK), networkFailure = true)
        } catch (e: Exception) {
            AppLog.w(TAG, "$bvid: ${e.message}", e)
            FetchAttempt(SegmentResult(error = "空降助手加载失败"))
        }
    }

    private fun sha256Prefix(input: String, prefixLength: Int = 4): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val hash = digest.digest(input.toByteArray(Charsets.UTF_8))
        return hash.joinToString("") { "%02x".format(it) }.take(prefixLength)
    }

    internal fun selectSegments(
        videos: List<HashVideoResponse>,
        bvid: String,
        cid: Long
    ): List<SponsorSegment> {
        return videos
            .find { it.videoID == bvid }
            ?.segments
            ?.filter { segment -> cid <= 0L || segment.cid == cid.toString() }
            ?: emptyList()
    }

    internal fun normalizeSegments(
        segments: List<SponsorSegment>
    ): List<SponsorSegment> {
        return segments
            .filter { (it.isSkipType || it.isMuteType) && it.endTimeMs > it.startTimeMs }
            .groupBy { it.UUID.ifBlank { "${it.category}:${it.startTimeMs}:${it.endTimeMs}" } }
            .mapNotNull { (_, duplicates) ->
                // 同组重叠片段按 锁定 > 票数 > 起点更早 > 片段更短 取一条代表
                duplicates.maxWithOrNull(
                    compareBy<SponsorSegment> { it.locked }
                        .thenBy { it.votes }
                        .thenBy { -it.startTimeMs }
                        .thenBy { -(it.endTimeMs - it.startTimeMs) }
                )
            }
            .sortedBy { it.startTimeMs }
    }
}
