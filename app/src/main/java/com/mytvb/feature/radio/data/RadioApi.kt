package com.mytvb.feature.radio.data

import com.mytvb.core.common.log.AppLog
import com.mytvb.feature.radio.model.CnrChannel
import com.mytvb.feature.radio.model.RadioCategory
import com.mytvb.feature.radio.model.RadioGenre
import com.mytvb.feature.radio.model.RadioProvince
import com.mytvb.feature.radio.model.RadioSource
import com.mytvb.feature.radio.model.RadioStation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** code = HTTP 状态码；网络/解析错误 code = 0。 */
class RadioApiException(
    val code: Int,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

interface RadioApiSource {
    suspend fun fetchProvinces(): List<RadioProvince>
    suspend fun fetchYunting(province: RadioProvince, category: RadioCategory): List<RadioStation>
    suspend fun fetchCnr(): List<CnrChannel>
    suspend fun fetchQingting(): List<RadioStation>
    suspend fun fetchQingtingGenres(): List<RadioGenre>
    suspend fun fetchQingtingGenre(genreId: String): List<RadioStation>
}

/** 纯函数解析器，单测直接喂 JSON 字符串。 */
object RadioParsers {

    private const val YUNTING_PROGRAM_PREFIX = "正在直播："

    fun provinces(body: JSONObject): List<RadioProvince> {
        checkYuntingCode(body, "云听地区")
        val array = body.optJSONArray("data")
            ?: throw RadioApiException(0, "云听地区 响应解析失败: 缺少 data 数组")
        val result = ArrayList<RadioProvince>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val code = item.cleanString("provinceCode")
            val name = item.cleanString("provinceName")
            if (code.isEmpty() || name.isEmpty()) continue
            result.add(RadioProvince(code = code, name = name))
        }
        return result
    }

    fun yuntingList(
        body: JSONObject,
        category: RadioCategory,
        province: RadioProvince,
    ): List<RadioStation> {
        checkYuntingCode(body, "云听电台")
        val array = body.optJSONArray("data")
            ?: throw RadioApiException(0, "云听电台 响应解析失败: 缺少 data 数组")
        val result = ArrayList<RadioStation>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val contentId = item.cleanString("contentId")
            val title = item.cleanString("title")
            if (contentId.isEmpty() || title.isEmpty()) continue

            val sources = ArrayList<RadioSource>(4)
            val seenUrls = HashSet<String>(4)
            addYuntingSource(sources, seenUrls, item.cleanString("mp3PlayUrlHigh"), "高", "mp3PlayUrlHigh")
            addYuntingSource(sources, seenUrls, item.cleanString("playUrlMulti"), "", "playUrlMulti")
            addYuntingSource(sources, seenUrls, item.cleanString("mp3PlayUrlLow"), "低", "mp3PlayUrlLow")
            addYuntingSource(sources, seenUrls, item.cleanString("playUrlLow"), "低", "playUrlLow")
            if (sources.isEmpty()) continue

            val program = item.cleanString("subtitle")
                .removePrefix(YUNTING_PROGRAM_PREFIX)
                .trim()

            result.add(
                RadioStation(
                    id = "yt_$contentId",
                    name = title,
                    category = category,
                    logo = fixUrl(item.cleanString("image")),
                    program = program,
                    provinceCode = province.code,
                    provinceName = province.name,
                    sources = sources,
                )
            )
        }
        return result
    }

    fun cnrList(body: JSONObject): List<CnrChannel> {
        val data = body.optJSONObject("data")
            ?: throw RadioApiException(0, "央广网 响应解析失败: 缺少 data 对象")
        val categories = data.optJSONArray("categories")
            ?: throw RadioApiException(0, "央广网 响应解析失败: 缺少 categories 数组")
        val seenNames = LinkedHashSet<String>()
        val result = ArrayList<CnrChannel>()
        for (i in 0 until categories.length()) {
            val cat = categories.optJSONObject(i) ?: continue
            val details = cat.optJSONArray("detail") ?: continue
            for (j in 0 until details.length()) {
                val item = details.optJSONObject(j) ?: continue
                val name = item.cleanString("name")
                if (name.isEmpty() || seenNames.contains(name)) continue
                val streams = item.optJSONArray("other_info11") ?: continue
                var bestUrl = ""
                var bestSlot = ""
                var fallbackUrl = ""
                var fallbackSlot = ""
                for (k in 0 until streams.length()) {
                    val stream = streams.optJSONObject(k) ?: continue
                    val url = fixUrl(stream.cleanString("url"))
                    if (url.isEmpty()) continue
                    val resolution = stream.cleanString("resolution").uppercase()
                    val slot = if (resolution.isNotEmpty()) "cnr_$resolution" else ""
                    if (fallbackUrl.isEmpty()) {
                        fallbackUrl = url
                        fallbackSlot = slot
                    }
                    if (resolution == "H") {
                        bestUrl = url
                        bestSlot = slot
                        break
                    }
                }
                val finalUrl = bestUrl.ifEmpty { fallbackUrl }
                val finalSlot = if (bestUrl.isNotEmpty()) bestSlot else fallbackSlot
                if (finalUrl.isEmpty()) continue
                seenNames.add(name)
                result.add(CnrChannel(name = name, url = finalUrl, slot = finalSlot))
            }
        }
        return result
    }

    fun qingtingGenres(json: JSONObject): List<RadioGenre> {
        val success = json.cleanString("Success")
        if (success != "ok") {
            throw RadioApiException(0, "蜻蜓分类 响应解析失败: Success=$success")
        }
        val data = json.optJSONObject("Data")
            ?: throw RadioApiException(0, "蜻蜓分类 响应解析失败: 缺少 Data 对象")
        val array = data.optJSONArray("channel_categories")
            ?: throw RadioApiException(0, "蜻蜓分类 响应解析失败: 缺少 channel_categories 数组")
        val result = ArrayList<RadioGenre>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val id = item.cleanString("id")
            val name = item.cleanString("title")
            if (id.isEmpty() || name.isEmpty()) continue
            result.add(RadioGenre(id = id, name = name))
        }
        return result
    }

    fun qingtingList(body: JSONObject, genreId: String = ""): List<RadioStation> {
        val array = body.optJSONArray("Data")
            ?: throw RadioApiException(0, "蜻蜓 响应解析失败: 缺少 Data 数组")
        val category = if (genreId.isNotEmpty()) RadioCategory.GENRE else RadioCategory.ONLINE
        val result = ArrayList<RadioStation>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val channelId = item.cleanString("content_id")
            val title = item.cleanString("title")
            if (channelId.isEmpty() || title.isEmpty()) continue
            val logo = fixUrl(item.cleanString("cover"))
            val program = item.optJSONObject("nowplaying")?.cleanString("title").orEmpty()
            val sources = listOf(
                RadioSource(
                    url = fixUrl("https://ls.qingting.fm/live/$channelId.m3u8"),
                    format = "HLS",
                    provider = "蜻蜓",
                    label = "",
                    signed = false,
                    slot = "qt_hls",
                ),
                RadioSource(
                    url = fixUrl("https://lhttp.qingting.fm/live/$channelId/64k.mp3"),
                    format = "MP3",
                    provider = "蜻蜓",
                    label = "",
                    signed = false,
                    slot = "qt_mp3_64k",
                ),
            )
            result.add(
                RadioStation(
                    id = "qt_$channelId",
                    name = title,
                    category = category,
                    logo = logo,
                    program = program,
                    sources = sources,
                    genreId = genreId,
                )
            )
        }
        return result
    }

    /** 由 URL 推断格式："HLS"（路径含 .m3u8）/ "MP3"（路径以 .mp3 结尾）/ "AAC"（路径以 .aac 结尾）/ "STREAM"（其它） */
    fun formatOf(url: String): String {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return when {
            path.contains(".m3u8") -> "HLS"
            path.endsWith(".mp3") -> "MP3"
            path.endsWith(".aac") -> "AAC"
            else -> "STREAM"
        }
    }

    /** URL 查询串含 key= 或 time= 参数 → true */
    fun isSigned(url: String): Boolean {
        val queryStart = url.indexOf('?')
        if (queryStart < 0) return false
        val query = url.substring(queryStart + 1).substringBefore('#')
        if (query.isEmpty()) return false
        return query.split('&').any { param ->
            param.startsWith("key=") || param.startsWith("time=")
        }
    }

    private fun fixUrl(raw: String): String = raw.replace("&amp;", "&")

    private fun checkYuntingCode(body: JSONObject, sourceLabel: String) {
        if (body.has("code") && !body.isNull("code")) {
            val code = body.optInt("code", 0)
            if (code != 0) {
                val msg = body.cleanString("message")
                throw RadioApiException(0, "$sourceLabel 响应解析失败: code=$code message=$msg")
            }
        }
    }

    private fun addYuntingSource(
        target: MutableList<RadioSource>,
        seenUrls: MutableSet<String>,
        rawUrl: String,
        label: String,
        slot: String,
    ) {
        val url = fixUrl(rawUrl)
        if (url.isEmpty() || !seenUrls.add(url)) return
        target.add(
            RadioSource(
                url = url,
                format = formatOf(url),
                provider = "云听",
                label = label,
                signed = isSigned(url),
                slot = slot,
            )
        )
    }

    private fun JSONObject.cleanString(key: String): String {
        if (!has(key) || isNull(key)) return ""
        val raw = opt(key)?.toString()?.trim().orEmpty()
        return if (raw.equals("null", ignoreCase = true)) "" else raw
    }
}

class RadioApi(private val client: OkHttpClient = defaultClient()) : RadioApiSource {

    companion object {
        private const val TAG = "RadioApi"
        private const val BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
        private const val YUNTING_PRIMARY_HOST = "https://ytmsout.radio.cn"
        private const val YUNTING_BACKUP_HOST = "https://ytmsotherout.radio.cn"
        private const val YUNTING_PROVINCES_PATH = "/web/appProvince/list/all"
        private const val YUNTING_BROADCAST_PATH = "/web/appBroadcast/list"
        private const val CNR_NATIONAL_URL = "https://apppc.cnr.cn/national"
        private const val QINGTING_CATEGORIES_URL = "https://rapi.qtfm.cn/categories"
        private const val QINGTING_ONLINE_URL = "https://rapi.qtfm.cn/categories/407/channels"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /** 央广网免签名裸地址（实测 HTTPS 200 可达），台名 → URL */
        val CNR_FREE_URLS: Map<String, String> = mapOf(
            "中国之声" to "https://ngcdn001.cnr.cn/live/zgzs/index.m3u8",
            "经济之声" to "https://ngcdn002.cnr.cn/live/jjzs/index.m3u8",
        )

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val req = chain.request()
                val next = if (req.header("User-Agent") == null) {
                    req.newBuilder().header("User-Agent", BROWSER_UA).build()
                } else {
                    req
                }
                chain.proceed(next)
            }
            .build()
    }

    /** 云听地区列表 */
    override suspend fun fetchProvinces(): List<RadioProvince> = withContext(Dispatchers.IO) {
        val json = executeYuntingGet(
            path = YUNTING_PROVINCES_PATH,
            query = emptyMap(),
            sourceLabel = "云听地区",
        )
        val result = parseOrThrow("云听地区") { RadioParsers.provinces(json) }
        AppLog.i(TAG, "fetchProvinces: count=${result.size}")
        result
    }

    /** 云听某地区电台列表；category 由调用方定（国家级 code → NATIONAL，否则 LOCAL） */
    override suspend fun fetchYunting(
        province: RadioProvince,
        category: RadioCategory,
    ): List<RadioStation> = withContext(Dispatchers.IO) {
        val query = mapOf(
            "categoryId" to "0",
            "provinceCode" to province.code,
        )
        val json = executeYuntingGet(
            path = YUNTING_BROADCAST_PATH,
            query = query,
            sourceLabel = "云听电台",
        )
        val result = parseOrThrow("云听电台") { RadioParsers.yuntingList(json, category, province) }
        AppLog.i(TAG, "fetchYunting: province=${province.code}(${province.name}) count=${result.size}")
        result
    }

    /** 央广网频率列表 */
    override suspend fun fetchCnr(): List<CnrChannel> = withContext(Dispatchers.IO) {
        AppLog.i(TAG, "fetchCnr: POST $CNR_NATIONAL_URL")
        val request = Request.Builder()
            .url(CNR_NATIONAL_URL)
            .post("{}".toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val json = executeJsonRequest(request, "央广网")
        val result = parseOrThrow("央广网") { RadioParsers.cnrList(json) }
        AppLog.i(TAG, "fetchCnr: count=${result.size}")
        result
    }

    /** 蜻蜓网络台 */
    override suspend fun fetchQingting(): List<RadioStation> = withContext(Dispatchers.IO) {
        AppLog.i(TAG, "fetchQingting: GET $QINGTING_ONLINE_URL")
        val request = Request.Builder()
            .url(QINGTING_ONLINE_URL)
            .get()
            .build()
        val json = executeJsonRequest(request, "蜻蜓")
        val result = parseOrThrow("蜻蜓") { RadioParsers.qingtingList(json) }
        AppLog.i(TAG, "fetchQingting: count=${result.size}")
        result
    }

    /** 蜻蜓内容分类列表 */
    override suspend fun fetchQingtingGenres(): List<RadioGenre> = withContext(Dispatchers.IO) {
        AppLog.i(TAG, "fetchQingtingGenres: GET $QINGTING_CATEGORIES_URL")
        val request = Request.Builder()
            .url(QINGTING_CATEGORIES_URL)
            .get()
            .build()
        val json = executeJsonRequest(request, "蜻蜓分类")
        val result = parseOrThrow("蜻蜓分类") { RadioParsers.qingtingGenres(json) }
        AppLog.i(TAG, "fetchQingtingGenres: count=${result.size}")
        result
    }

    /** 蜻蜓某内容分类电台列表 */
    override suspend fun fetchQingtingGenre(genreId: String): List<RadioStation> = withContext(Dispatchers.IO) {
        val url = QINGTING_CATEGORIES_URL.toHttpUrl().newBuilder()
            .addPathSegment(genreId)
            .addPathSegment("channels")
            .build()
        AppLog.i(TAG, "fetchQingtingGenre: GET $url")
        val request = Request.Builder()
            .url(url)
            .get()
            .build()
        val json = executeJsonRequest(request, "蜻蜓")
        val result = parseOrThrow("蜻蜓") { RadioParsers.qingtingList(json, genreId = genreId) }
        AppLog.i(TAG, "fetchQingtingGenre: genreId=$genreId count=${result.size}")
        result
    }

    private fun executeYuntingGet(
        path: String,
        query: Map<String, String>,
        sourceLabel: String,
    ): JSONObject {
        val hosts = listOf(YUNTING_PRIMARY_HOST, YUNTING_BACKUP_HOST)
        var lastError: RadioApiException? = null
        for ((index, host) in hosts.withIndex()) {
            val url = buildUrl(host, path, query)
            val timestamp = YuntingSign.now()
            val sign = YuntingSign.sign(query, timestamp)
            AppLog.i(TAG, "$sourceLabel: GET $url")
            val request = Request.Builder()
                .url(url)
                .header("platformCode", "WEB")
                .header("equipmentId", "0000")
                .header("timestamp", timestamp.toString())
                .header("sign", sign)
                .header("User-Agent", BROWSER_UA)
                .get()
                .build()
            try {
                return executeJsonRequest(request, sourceLabel)
            } catch (e: RadioApiException) {
                lastError = e
                val isLastHost = index == hosts.lastIndex
                val shouldRetry = !isLastHost && (e.code == 503 || isNetworkFailure(e))
                if (shouldRetry) {
                    AppLog.w(TAG, "$sourceLabel 主域名失败(${e.message})，切换备用域名重试", e)
                    continue
                }
                throw e
            }
        }
        throw lastError ?: RadioApiException(0, "$sourceLabel 请求失败")
    }

    private fun buildUrl(host: String, path: String, query: Map<String, String>): String {
        val builder = (host + path).toHttpUrl().newBuilder()
        for (key in query.keys.sorted()) {
            builder.addQueryParameter(key, query.getValue(key))
        }
        return builder.build().toString()
    }

    private fun executeJsonRequest(request: Request, sourceLabel: String): JSONObject {
        val bodyText = try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val ex = RadioApiException(response.code, "$sourceLabel HTTP ${response.code}")
                    AppLog.w(TAG, "$sourceLabel 请求失败: url=${request.url} code=${response.code}", ex)
                    throw ex
                }
                val text = response.body?.string()
                if (text.isNullOrBlank()) {
                    val ex = RadioApiException(0, "$sourceLabel 响应解析失败: 响应体为空")
                    AppLog.w(TAG, "$sourceLabel 响应体为空: url=${request.url}", ex)
                    throw ex
                }
                text
            }
        } catch (e: RadioApiException) {
            throw e
        } catch (e: IOException) {
            val ex = RadioApiException(0, "$sourceLabel 网络请求失败: ${e.message}", e)
            AppLog.w(TAG, "$sourceLabel 网络异常: url=${request.url}", ex)
            throw ex
        }

        return try {
            JSONObject(bodyText)
        } catch (e: JSONException) {
            val ex = RadioApiException(0, "$sourceLabel 响应解析失败: ${e.message}", e)
            AppLog.w(TAG, "$sourceLabel JSON解析失败: url=${request.url}", ex)
            throw ex
        }
    }

    private inline fun <T> parseOrThrow(sourceLabel: String, block: () -> T): T {
        return try {
            block()
        } catch (e: RadioApiException) {
            AppLog.w(TAG, "$sourceLabel 数据解析失败: ${e.message}", e)
            throw e
        } catch (e: Exception) {
            val ex = RadioApiException(0, "$sourceLabel 响应解析失败: ${e.message}", e)
            AppLog.w(TAG, "$sourceLabel 数据解析异常", ex)
            throw ex
        }
    }

    private fun isNetworkFailure(e: RadioApiException): Boolean {
        return e.code == 0 && e.cause is IOException
    }
}
