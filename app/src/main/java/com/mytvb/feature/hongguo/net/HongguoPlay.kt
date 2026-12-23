package com.mytvb.feature.hongguo.net

import android.util.Base64
import com.mytvb.core.common.log.AppLog
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 红果播放地址解析。取源路由内置为 [HongguoNetProfiles.ROUTE_PLAYER]（2026-12-03 起，
 * 当日真网验证），四路形态的签名都是 [HongguoMedusa]（HGTV 精确移植，selector 调谐到 12）：
 * - `player`（**默认，2026-12-03 真网验证**）：`POST /novel/player/multi_video_model/
 *   player/v1`——13 键精简 query + 74332/vivo_8662_64/PGT-AN10 固定画像 +
   `device_level=1` body（[HongguoVersionProfiles.playback]）。同日 video_model 单集直取
 *   与 video_tab 全被服务端关停（200 空 body），本端点是当时唯一放行形态；
 * - `video_model`：`POST https://reading.snssdk.com/novel/player/video_model/v1/`，
 *   2026-11-25 放行的单集直取形态，**2026-12-03 起回空**（留作手动切换备选）；
 * - `preload`：`POST /novel/player/multi_video_model/preload/v1`（11-24 起回空）；
 * - `v5tab`：V5 签名 `GET /reading/bookapi/video_tab/multi_video_model/v1`（11-23 起回空，
 *   12-03 复测 aston 全量形态仍空）。
 *
 * 拿到 entry 后 → video_model 内联/fallback 二跳 → video_list 编码过滤 → spade_a 密钥派生 →
 * URL 解密 + CDN 域名白名单（[parseEntry]，对照 Node 版 app-source.js parseEntryPlayInfo）。
 */
class HongguoPlay {

    private val http: okhttp3.Call.Factory get() =
        // 共享出口单例：播放必须复用注册连接（连接会话模型，见 HongguoHttp）
        HongguoHttp.client()

    data class PlayUrl(
        val url: String,
        val contentKeyHex: String?,
        val codec: String,
        val quality: String,
        val width: Int,
        val height: Int,
        val durationSec: Long,
        val vid: String,
        /** 当前所选档位（竖屏取 min(width,height)，无尺寸信息时 0）。 */
        val pixels: Int = 0,
        /** 本集全部可用档位（兼容编码候选，pixels 降序去重）；空 = 片源未带尺寸信息。 */
        val availableQualities: List<Int> = emptyList(),
        /** 官方进度条雪碧图（player/v1 big_thumbs，HEIC 网格）；null = 本集未下发，不启用预览图。 */
        val bigThumbs: BigThumbs? = null,
        /** CENC 内容密钥 ID（hex 32 字符；来自 encrypt_info.kid，与 contentKeyHex 配对，
         *  ClearKey 流式解密用——MediaDrm 会话按 kid 匹配 mp4 pssh/tenc）。null=未下发。 */
        val kidHex: String? = null,
        /** 直链过期时刻（毫秒），0 = 未知。 */
        val expiresAtMs: Long = 0L
    )

    /**
     * 官方进度预览雪碧图（video_model.big_thumbs，2026-11-13 官方抓包实锤）：
     * HEIC 容器整图（实测 2400×1360 ≈ 278KB，签名 URL 约 6h 有效，图床模板转换 403 锁死），
     * 按 [intervalSec] 每秒一格铺 [xLen] 列网格，格子尺寸 [cellWidth]×[cellHeight]
     * （横屏剧 240×136 / 竖屏剧 136×240，按字段取勿假设方向）。
     */
    data class BigThumbs(
        val imageUrl: String,
        val cellWidth: Int,
        val cellHeight: Int,
        val xLen: Int,
        val intervalSec: Int,
        val frameCount: Int
    ) {
        /** 官方格位公式：idx = 秒/interval，钳到 img_num-1（img_num 缺失时钳 0）。
         *  除法结果在 Long 域钳界后再转 Int（防极端 positionMs 溢出回绕成负）。 */
        fun cellIndexFor(positionMs: Long): Int {
            val maxIdx = if (frameCount > 0) frameCount - 1 else 0
            val raw = positionMs.coerceAtLeast(0L) / 1000L / intervalSec
            return raw.coerceAtMost(maxIdx.toLong()).toInt()
        }
    }

    class PlayException(message: String, val code: String) : IllegalStateException(message)

    /**
     * @param identity 真注册设备身份（播放接口校验设备真实性，匿名随机 id 会被空响应拒绝）。
     * 可用 [HongguoDeviceRegister.registerFresh] 获取后持久化复用。
     * @param preferredPixels 目标画质档位（竖屏剧取 min(width,height)，如 1080/720/540/480）；
     * 0 = 默认取最高档。目标档缺失时就近取不超目标的最高档，全超目标取最低档。
     */
    fun playUrl(
        vid: String,
        identity: HongguoDeviceRegister.Identity,
        preferredPixels: Int = 0,
    ): PlayUrl {
        require(vid.matches(Regex("\\d{1,30}"))) { "分集编号无效" }
        val entry = fetchEntry(vid, identity)
        return parseEntry(vid, entry, preferredPixels)
    }

    /**
     * 取源：**只走一条主路由，失败即失败，不做端点回退**（2026-11-24 定案）。
     * 理由：11-23 实证 `preload`/`v5tab` 一起回空，回退一次没救回来；而非空失败时
     * 换端点重发，会让服务端在几十秒内看到同一设备用两种不同形态请求播放接口——
     * 比单一路由失败更像异常客户端。多形态并存只保留「配置可切换」，不保留「自动串联」。
     * 换通道改 `hg_net.play_routes` 首位（或直接改这一条），其余路由留作手动切换备选。
     */
    private fun fetchEntry(vid: String, identity: HongguoDeviceRegister.Identity): JSONObject {
        checkCooldown()
        val route = HongguoNetProfiles.activeRoute()
        val entry = when (route) {
            HongguoNetProfiles.ROUTE_PLAYER -> fetchModelEntry(PLAYER_PATH, DR_PLAYER, vid, identity)
            HongguoNetProfiles.ROUTE_PRELOAD -> fetchModelEntry(PRELOAD_PATH, DR_PRELOAD, vid, identity)
            HongguoNetProfiles.ROUTE_VIDEO_MODEL -> fetchVideoModelEntry(vid, identity)
            HongguoNetProfiles.ROUTE_V5TAB -> fetchTabEntry(vid, identity)
            // 路由名在 HongguoNetProfiles 解析时已过滤，此处仅防御
            else -> throw PlayException("未知取源路由 $route", "UNKNOWN_ROUTE")
        }
        noteSuccess(identity.deviceId)
        return entry
    }

    /** 收到空 body：记连续次数、按 [backoffMs] 进入冷却，并以 [EMPTY_BODY] / 达到换号
     *  阈值时 [IDENTITY_BLOCKED] 抛出。
     *  [countBackoff]=false 用于后台预取：预取失败不该把前台起播打进熔断
     *  （2026-11-25 实测：起播成功后预取连打 3 个空响应，直接把下一次起播拦了 3 分钟），
     *  也不计入身份拉黑计数（拉黑判定只看前台链路）、不触发换号（换号职责在前台链路）；
     *  但会把 [deviceId] 置为预取证死（[markPrefetchDead]，2026-12-23 MuMu 实机：身份已被
     *  服务端拉黑后预取每 2 分钟白撞一次给限流续期，冷却态查不到就无限重撞）。 */
    private fun onEmptyBody(
        path: String, countBackoff: Boolean = true, deviceId: String? = null
    ): Nothing {
        if (!countBackoff) {
            if (deviceId != null) markPrefetchDead(deviceId)
            AppLog.w(TAG, "play empty body (background) path=$path prefetchDead=${deviceId != null}")
            throw PlayException("empty body path=$path", EMPTY_BODY)
        }
        val backoff = noteEmptyBody()
        val black = noteIdentityBlack()
        AppLog.w(
            TAG, "play empty body path=$path blacklist=$black/${HongguoIdentitySwapPolicy.TRIGGER_STREAK}" +
                " cooldown=${backoff / 1000}s"
        )
        throw PlayException("empty body path=$path", emptyBodyExitCode(black))
    }

    /** 冷却期内的取址直接拒绝（不发请求），剩余分钟数写进 message 供界面提示。 */
    private fun checkCooldown() {
        val remaining = cooldownRemainingMs()
        if (remaining <= 0L) return
        throw PlayException("红果服务端限流，约 ${(remaining + 59_999) / 60_000} 分钟后再试", COOLDOWN)
    }

    /**
     * 服务端业务码分类（出处：MyDouyin `internal/hg/playback_fallback.go` 的
     * classifyPlaybackCode，真网抓包沉淀的码组）。返回 [RATE_LIMITED] / [AUTH_REQUIRED] /
     * [CONTENT_UNAVAILABLE] 之一；未收录的码（含 **101000**）返回 null，调用方按现状
     * `BIZ_$code` 透传——101000 是上层重注册恢复链的判据，绝不改道。纯函数，可单测。
     */
    internal fun classifyBizCode(code: Int): String? = when (code) {
        100, 101143, 101144 -> RATE_LIMITED
        4001, 101009, 101108, 101123 -> AUTH_REQUIRED
        101001, 101104, 101109, 101115, 101121, 101137, 101145 -> CONTENT_UNAVAILABLE
        else -> null
    }

    /**
     * 解析响应后业务码的统一出口（恒抛出）。先判 `BaseResp.StatusCode`：
     * 263175/263176 = 设备级拒收，抛 [DEVICE_REJECTED]；再按 [classifyBizCode] 分类——
     * - 限流码：[countBackoff]=true 与空 body 走同一个熔断（[noteEmptyBody]）并以
     *   [COOLDOWN] 抛出（message 与 [checkCooldown] 同款「剩余分钟」文案）；false
     *   （后台预取）抛 [RATE_LIMITED]，不打进前台熔断；
     * - 需登录 / 内容不可看：message 沿用现有格式，code 换分类常量；
     * - 其余（含 101000）：与现状完全一致，`BIZ_$code` 透传。
     */
    private fun throwForBizCode(payload: JSONObject, code: Int, countBackoff: Boolean): Nothing {
        val statusCode = payload.optJSONObject("BaseResp")?.optInt("StatusCode") ?: 0
        if (statusCode == 263175 || statusCode == 263176) {
            throw PlayException("播放接口 base status=$statusCode", DEVICE_REJECTED)
        }
        when (classifyBizCode(code)) {
            RATE_LIMITED -> if (countBackoff) {
                val backoff = noteEmptyBody()
                AppLog.w(TAG, "play rate limited code=$code cooldown=${backoff / 1000}s")
                throw PlayException("红果服务端限流，约 ${(backoff + 59_999) / 60_000} 分钟后再试", COOLDOWN)
            } else {
                throw PlayException("播放接口 code=$code rate limited", RATE_LIMITED)
            }
            AUTH_REQUIRED -> throw PlayException("播放接口 code=$code", AUTH_REQUIRED)
            CONTENT_UNAVAILABLE -> throw PlayException("播放接口 code=$code", CONTENT_UNAVAILABLE)
            // 未收录码（含 101000）：与现状一致透传
            else -> throw PlayException("播放接口 code=$code", "BIZ_$code")
        }
    }

    /**
     * 形态「V5 签名 GET video_tab」（对齐果映TV MobilePlayback.getVideoTab / aston
     * recoverVideoTab）：query=V5 模板公共参数 + 单集业务参数，签名走 [HongguoPlaybackV5.sign]
     * （_rticket 调谐分支 12，头只有 x-khronos/x-helios/x-medusa），无 body 无 SS-STUB。
     */
    private fun fetchTabEntry(vid: String, identity: HongguoDeviceRegister.Identity): JSONObject {
        val ver = HongguoVersionProfiles.default
        val pairs = listOf(
            "aid" to "8662", "app_name" to "novelread",
            "version_code" to ver.code, "version_name" to ver.versionName,
            "channel" to V5_CHANNEL, "device_platform" to "android",
            "device_type" to V5_DEVICE_TYPE, "os_version" to V5_OS_VERSION,
            "update_version_code" to ver.code,
            "iid" to identity.installId, "cdid" to identity.cdid, "device_id" to identity.deviceId,
            "video_id" to vid, "video_id_type" to "0", "device_level" to "1",
            "need_all_video_definition" to "1", "need_mp4_align" to "0",
            "use_os_player" to "0", "video_platform" to "1024",
            "source" to "0", "from_video_id" to ""
        )
        val signed = HongguoPlaybackV5.sign(pairs, System.currentTimeMillis(), null)
        val req = Request.Builder()
            .url("${HongguoNetProfiles.playHost()}$TAB_PATH?${signed.query}")
            .header("User-Agent", HongguoPlaybackV5.PLAYBACK_UA)
            .header("Accept", "application/json")
            .apply { signed.headers.forEach { (k, v) -> header(k, v) } }
            .build()
        AppLog.d(TAG, "play video_tab req vid=$vid device=${identity.deviceId}")
        return http.newCall(req).execute().use { resp ->
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            if (!resp.isSuccessful) {
                AppLog.w(TAG, "play video_tab failed http=${resp.code}")
                throw IllegalStateException("HTTP ${resp.code}")
            }
            if (bytes.isEmpty()) onEmptyBody(TAB_PATH)
            AppLog.i(TAG, "play video_tab ok http=${resp.code} len=${bytes.size}")
            tabEntryOf(vid, String(bytes, Charsets.UTF_8))
        }
    }

    /**
     * `video_model/v1` 单集直取（2026-11-25 接入，参照 tsukiyo-zero/hongguoTV 0.1.40 的
     * 线上验证形态）：host=`reading.snssdk.com` + 21 键精简 query（官方当前公共参数集 +
     * Redmi 25053RT47C / Android 16 / os_api 36 手机画像）+ 系统默认 UA + `video_id` +
     * `biz_param(device_level=2)` 的 gzip body + 无 Cookie。签名仍是 V5（medusa field21=312，
     * 与官方 7.4.5.32 客户端一致；377 才会被判无效）。
     * 背景：2026-11-24 21:32 服务端配置切换后，`fqnovel` 域的 player/preload 两路对旧形态
     * 一律回 200 空 body（同一时刻 feed/详情正常），本路由用于验证「官方当前客户端形态」。
     */
    private fun fetchVideoModelEntry(
        vid: String, identity: HongguoDeviceRegister.Identity, countBackoff: Boolean = true
    ): JSONObject {
        val ver = HongguoVersionProfiles.default
        val pairs = listOf(
            "aid" to "8662", "app_name" to "novelread",
            "version_code" to ver.code, "version_name" to ver.versionName,
            "update_version_code" to ver.code, "manifest_version_code" to ver.code,
            "os" to "android", "ssmix" to "a", "channel" to CURRENT_CHANNEL,
            "device_platform" to "android", "device_type" to CURRENT_DEVICE_TYPE,
            "device_brand" to CURRENT_DEVICE_BRAND, "os_version" to CURRENT_OS_VERSION,
            "os_api" to CURRENT_OS_API, "ac" to "wifi", "language" to "zh",
            "host_abi" to "arm64-v8a",
            "iid" to identity.installId, "cdid" to identity.cdid,
            "device_id" to identity.deviceId,
        )
        val body = gzipDeflate(videoModelBody(vid, 2))
        AppLog.d(
            TAG,
            "play video_model first=$vid level=2 device=${identity.deviceId} " +
                "host=$VIDEO_MODEL_HOST type=$CURRENT_DEVICE_TYPE ua=system"
        )
        val req = buildVideoModelRequest(VIDEO_MODEL_HOST + VIDEO_MODEL_PATH, pairs, body)
        return http.newCall(req).execute().use { resp ->
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            AppLog.i(TAG, "play video_model resp http=${resp.code} len=${bytes.size}")
            if (bytes.isEmpty()) {
                val hdrs = (0 until resp.headers.size).joinToString(" | ") { i ->
                    val name = resp.headers.name(i)
                    val value = if (name.equals("Set-Cookie", true)) "<omitted>" else resp.headers.value(i).take(160)
                    "$name=$value"
                }
                AppLog.w(TAG, "play empty body headers [$hdrs]")
                onEmptyBody(VIDEO_MODEL_PATH, countBackoff, identity.deviceId)
            }
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            val payload = JSONObject(String(bytes, Charsets.UTF_8))
            val code = payload.optInt("code", payload.optInt("Code", 0))
            if (code != 0) throwForBizCode(payload, code, countBackoff)
            val data = payload.optJSONObject("data")
                ?: throw PlayException("播放信息为空", "MISSING_MODEL")
            // 单集直取：data.video_model；兼容批量形态 data.video_model_data[vid]
            if (data.opt("video_model") != null) return data
            val rows = data.optJSONObject("video_model_data") ?: data
            return rows.optJSONObject(vid) ?: data
        }
    }

    /** `video_model/v1` 请求体（手写键序，gzip 后与 SS-STUB 同字节）。 */
    internal fun videoModelBody(vid: String, deviceLevel: Int): ByteArray =
        ("{\"video_id\":\"$vid\",\"biz_param\":{\"detail_page_version\":0,\"device_level\":$deviceLevel," +
            "\"disable_digg_stat\":false,\"disable_video_relate_book\":false," +
            "\"need_all_video_definition\":true,\"need_mp4_align\":false," +
            "\"use_os_player\":false,\"use_server_dns\":false,\"video_platform\":1024}}")
            .toByteArray(Charsets.UTF_8)

    /** `video_model/v1` 请求构造：V5 签名 + 系统 UA + Accept/Content-Encoding（无 Cookie）。 */
    private fun buildVideoModelRequest(
        baseUrl: String, pairs: List<Pair<String, String>>, body: ByteArray
    ): Request {
        val signed = HongguoPlaybackV5.sign(pairs, System.currentTimeMillis(), body)
        return Request.Builder()
            .url("$baseUrl?${signed.query}")
            // 官方当前客户端这一路的 UA 是系统默认（Dalvik/…Build/…），不是 App UA
            .header("User-Agent", System.getProperty("http.agent") ?: "okhttp/4.12.0")
            .header("Accept", "application/json")
            .header("Content-Encoding", "gzip")
            .apply { signed.headers.forEach { (k, v) -> header(k, v) } }
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
    }

    /**
     * video_tab 响应 → 本集 entry（含 `video_model` 键，交 [parseEntry] 二跳）。
     * 行在 `data.video_model_data[vid]`，少数形态直接 `data[vid]`。只接受目标剧集的
     * 行：2026-11-28 删「取首行兜底」——响应键与本集 vid 不符说明服务端回了别的集/
     * 剧的模型（果映TV 33e4aa94 同款串集教训），静默取首行会播错集，直接 MISSING_MODEL。
     * 纯函数，可单测。
     */
    internal fun tabEntryOf(vid: String, text: String): JSONObject {
        val payload = JSONObject(text)
        val code = payload.optInt("Code", payload.optInt("code", 0))
        // 业务码统一走 throwForBizCode 分类；101000 保持 BIZ_101000 透传（上层重注册
        // 恢复链的判据）。本函数拿不到 countBackoff，限流码按计熔断处理（v5tab 的空
        // 响应本就计入熔断，语义一致）
        if (code != 0) throwForBizCode(payload, code, countBackoff = true)
        val data = payload.optJSONObject("data") ?: JSONObject()
        val rows = data.optJSONObject("video_model_data") ?: data
        return rows.optJSONObject(vid)
            ?: data.optJSONObject(vid)
            ?: throw PlayException("播放接口未返回本集片源", "MISSING_MODEL")
    }

    /**
     * 后续剧集地址预取。2026-12-23 起**批量化**（参照 MyDouyin internal/hg/playback_batch.go）：
     * 邻居缓存先行，余量按每批 ≤[PREFETCH_BATCH_SIZE] 个相邻分集分组，每组 1 次 V5 签名
     * 批量请求走默认路由 `player/v1`（body 仍是 [modelBody] 的 `mixed_video_id_map.1004`
     * **数组形态**，vids 传多个——与单集请求同一键序/结构，签名层不动），预取请求量从
     * N 降到 ceil(N/5)+缺失重发，从源头降低触发限流的概率。
     * 失败静默且不打进前台熔断（countBackoff=false，2026-11-25 定案），切集时实时解析兜底，
     * 单集解析失败只跳过该集。
     */
    fun playUrlBatch(
        vids: List<String>,
        identity: HongguoDeviceRegister.Identity,
        preferredPixels: Int = 0,
    ): Map<String, PlayUrl> {
        require(vids.isNotEmpty()) { "预取集数为空" }
        require(vids.all { it.matches(Regex("\\d{1,30}")) }) { "分集编号无效" }
        // 冷却期内整批零请求（2026-12-23）：冷却期发真请求只会给服务端限流续期（越等越
        // 久，11-23/12-03 封禁成因同款），预取又没前台兜底压力——切集时实时解析兜底，
        // 整批直接放弃，不消耗冷却窗口
        val remaining = cooldownRemainingMs()
        if (remaining > 0L) {
            AppLog.d(TAG, "prefetch skip batch(${vids.size}): cooldown ${remaining / 1000}s remaining")
            return emptyMap()
        }
        return playUrlBatchInternal(
            vids, identity, preferredPixels,
            fetchBatch = { group ->
                fetchModelData(PLAYER_PATH, group, DR_PLAYER, identity, countBackoff = false)
            },
            fetchSingle = { vid ->
                fetchModelEntry(PLAYER_PATH, DR_PLAYER, vid, identity, countBackoff = false)
            },
        )
    }

    /**
     * 批量预取控制流（[fetchBatch]/[fetchSingle] 注入便于单测禁真网）：
     * 1) 邻居缓存先行——同身份 15 分钟内取过的分集直接复用，零请求；
     * 2) 余量按 ≤[PREFETCH_BATCH_SIZE] 分组、每组 1 次批量请求；
     * 3) 响应按 vid 严格取行分发（不取首键兜底：响应键与本集不符说明服务端回了别的集/
     *    剧，2026-11-28 串集教训）；行缺失 → 该集单集重发一次，仍缺失跳过该集，
     *    不拖累其他集（MyDouyin playback_fallback.go 邻居缺失降级同款语义）；
     * 4) 批量/重发撞 [COOLDOWN]/[RATE_LIMITED]/[DEVICE_REJECTED] → 放弃全部剩余
     *    （继续请求无益，现状语义；已命中/已解析项保留返回）。
     */
    internal fun playUrlBatchInternal(
        vids: List<String>,
        identity: HongguoDeviceRegister.Identity,
        preferredPixels: Int,
        fetchBatch: (List<String>) -> JSONObject,
        fetchSingle: (String) -> JSONObject,
    ): Map<String, PlayUrl> {
        val out = LinkedHashMap<String, PlayUrl>()
        val now = System.currentTimeMillis()
        var cacheHits = 0
        val pending = ArrayList<String>()
        for (vid in vids) {
            val cached = neighbourCacheTake(identity.deviceId, vid, preferredPixels, now)
            if (cached != null) {
                out[vid] = cached
                cacheHits++
            } else {
                pending.add(vid)
            }
        }
        if (cacheHits > 0) AppLog.d(TAG, "prefetch cache hits=$cacheHits/${vids.size}")
        if (pending.isEmpty()) return out
        // 预取证死身份：只挡新请求（缓存命中已在上面照常消费，全 miss 时 out 即空 Map），
        // 绝不拦前台（前台取址链路有完整换号自愈，不被预取状态拖累）
        if (isPrefetchDead(identity.deviceId)) {
            AppLog.d(TAG, "prefetch skip batch(${pending.size}): identity dead=${identity.deviceId}")
            return out
        }

        var groups = 0
        var i = 0
        batch@ while (i < pending.size) {
            val group = pending.subList(i, minOf(i + PREFETCH_BATCH_SIZE, pending.size)).toList()
            i += group.size
            groups++
            val data = try {
                AppLog.d(TAG, "prefetch batch req#$groups size=${group.size} first=${group.first()}")
                fetchBatch(group)
            } catch (e: Exception) {
                if (e is PlayException && e.code in PREFETCH_ABORT_CODES) {
                    // 冷却/限流/设备拒收：继续请求无益，放弃全部剩余
                    AppLog.d(TAG, "prefetch abort batch#$groups(${group.size}) code=${e.code}")
                    return out
                }
                AppLog.w(TAG, "prefetch batch#$groups failed(${group.size}): ${e.message}")
                continue@batch
            }
            val missing = ArrayList<String>()
            for (vid in group) {
                val entry = data.optJSONObject(vid)
                if (entry == null) {
                    missing.add(vid)
                    continue
                }
                resolveAndCache(vid, entry, identity, preferredPixels, out)
            }
            for (vid in missing) {
                val entry = try {
                    fetchSingle(vid)
                } catch (e: Exception) {
                    if (e is PlayException && e.code in PREFETCH_ABORT_CODES) {
                        AppLog.d(TAG, "prefetch abort refill vid=$vid code=${e.code}")
                        return out
                    }
                    AppLog.w(TAG, "prefetch refill failed vid=$vid: ${e.message}")
                    continue
                }
                resolveAndCache(vid, entry, identity, preferredPixels, out)
            }
        }
        AppLog.d(
            TAG, "prefetch batch done ok=${out.size}/${vids.size} groups=$groups " +
                "cacheHits=$cacheHits device=${identity.deviceId}"
        )
        return out
    }

    /** 解析单集 entry 并写入结果集与邻居缓存；解析失败只跳过该集（不进缓存）。 */
    private fun resolveAndCache(
        vid: String,
        entry: JSONObject,
        identity: HongguoDeviceRegister.Identity,
        preferredPixels: Int,
        out: MutableMap<String, PlayUrl>
    ) {
        val play = try {
            parseEntry(vid, entry, preferredPixels)
        } catch (e: Exception) {
            AppLog.w(TAG, "prefetch parse failed vid=$vid: ${e.message}")
            return
        }
        out[vid] = play
        neighbourCachePut(identity.deviceId, vid, preferredPixels, play)
    }

    /**
     * `player`/`preload` 两条同构路由：起播 `player/v1` + `dr_scene=player`，预取
     * `preload/v1` + `dr_scene=preload`。请求形态 **2026-12-03 真网验证**（aston
     * mobile-playback-v5.build 同款）：
     * - query 13 键精简 + 74332/vivo_8662_64/PGT-AN10 固定画像（[playQuery]）；
     * - body `biz_param` 键序固定、`device_level=1` 起、`use_server_dns=false`（[modelBody]）；
     * - gzip level 9、X-SS-STUB = MD5(gzip body)（[gzipDeflate]）；
     * - V5 极简 8 头（[buildPlayRequest]）。
     * 签名层（x-medusa）HGTV 精确移植不变，query 的 selector 由 [v5SignedPost] 调谐到 12。
     *
     * 本函数取 data 结构里本集的 entry（`data[vid]`，批量分组 `data.1004[vid]` 兼容）。
     */
    private fun fetchModelEntry(
        path: String,
        scene: String,
        vid: String,
        identity: HongguoDeviceRegister.Identity,
        countBackoff: Boolean = true
    ): JSONObject {
        val data = fetchModelData(path, listOf(vid), scene, identity, countBackoff)
        return data.optJSONObject(vid)
            ?: data.optJSONObject("video_model")
            ?: runCatching { data.optJSONObject(data.keys().next()) }.getOrNull()
            ?: throw PlayException("播放接口未返回本集片源", "MISSING_MODEL")
    }

    /**
     * 播放接口 query 形态入口：[shape] 默认 [QueryShape.OFFICIAL30]（2026-12-23 真网
     * A/B 探针放行 legacy13=len=24904 official30=len=24754 后切的生产默认，UA 走
     * [HongguoPlaybackV5.uaFor] 配套 Cronet 串）；[QueryShape.LEGACY13] 是完整保留的
     * 回退通道（显式传参切换）。
     */
    internal fun playQuery(
        identity: HongguoDeviceRegister.Identity,
        shape: QueryShape = QueryShape.OFFICIAL30,
    ): List<Pair<String, String>> = when (shape) {
        QueryShape.LEGACY13 -> legacyQuery13(identity)
        QueryShape.OFFICIAL30 -> officialQuery30(identity)
    }

    /**
     * 13 键精简形态：**2026-12-03 真网验证放行**（aston314/hongguo-tv
     * mobile-playback-v5.build 同款）——`player/v1` 只认 [HongguoVersionProfiles.playback]
     * （74332）+ vivo_8662_64 渠道 + PGT-AN10/os12 固定画像；74532/真实设备画像/35 键官方
     * 抓包形态同日实测全部回 200 空 body。固定画像与运行设备脱钩（TV 盒上跑也一致）。
     * 2026-12-23 起作回退通道（生产默认已切 [officialQuery30]）。
     *
     * `_rticket` 不占位，[HongguoPlaybackV5.sign] 会追加并调谐到 medusa selector==12。
     */
    private fun legacyQuery13(identity: HongguoDeviceRegister.Identity): List<Pair<String, String>> {
        val ver = HongguoVersionProfiles.playback
        return listOf(
            "aid" to "8662",
            "app_name" to "novelread",
            "version_code" to ver.code,
            "version_name" to ver.versionName,
            "manifest_version_code" to ver.code,
            "channel" to PLAYBACK_CHANNEL,
            "device_platform" to "android",
            "device_type" to PLAYBACK_DEVICE_TYPE,
            "os_version" to PLAYBACK_OS_VERSION,
            "update_version_code" to ver.code,
            "iid" to identity.installId,
            "cdid" to identity.cdid,
            "device_id" to identity.deviceId,
        )
    }

    /**
     * 官方全序形态（**2026-12-23 起生产默认**，真网 A/B 探针放行后切换）：
     * 键名与顺序**严格照抄 openhongguo playback_v5.go:37-67**（captured 2026-11-18 的
     * 7.4.3.32 客户端形态，共 29 键——Go 参照实现即 29 键，含 `_rticket` 空占位第 4 位）。
     * 键序是签名输入，必须逐位对齐；`_rticket` 占位值由 [HongguoPlaybackV5.sign] 按
     * key 名原位调谐（挪到第 4 位不影响 selector==12 凑值）。
     *
     * 设备相关键值（resolution/dpi/brand/os_api 等）取 PGT-AN10（华为 MatePad Pro 12.2，
     * 2800*1920 面板）与我方 os12 档案自洽的固定值——**刻意不照抄 Go 端 Xiaomi 14 默认
     * 画像**，避免与 13 键档案的 device_type/os_version 画像错开引入额外变量
     * （画像同源是下一批的事）。
     */
    private fun officialQuery30(identity: HongguoDeviceRegister.Identity): List<Pair<String, String>> {
        val ver = HongguoVersionProfiles.playback
        return listOf(
            "device_platform" to "android",
            "os" to "android",
            "ssmix" to "a",
            "_rticket" to "", // 占位第 4 位；sign 按 key 名原位调谐
            "cdid" to identity.cdid,
            "channel" to PLAYBACK_CHANNEL,
            "aid" to "8662",
            "app_name" to "novelread",
            "version_code" to ver.code,
            "version_name" to ver.versionName,
            "manifest_version_code" to ver.code,
            "update_version_code" to ver.code,
            "resolution" to OFFICIAL30_RESOLUTION,
            "dpi" to OFFICIAL30_DPI,
            "device_type" to PLAYBACK_DEVICE_TYPE,
            "device_brand" to OFFICIAL30_DEVICE_BRAND,
            "language" to "zh",
            "os_api" to OFFICIAL30_OS_API,
            "os_version" to PLAYBACK_OS_VERSION,
            "ac" to "wifi",
            "host_abi" to "arm64-v8a",
            "dragon_device_type" to "pad",
            "pv_player" to ver.code,
            "compliance_status" to "0",
            "need_personal_recommend" to "1",
            "player_so_load" to "1",
            "is_android_pad_screen" to "1",
            "iid" to identity.installId,
            "device_id" to identity.deviceId,
        )
    }

    /**
     * `player`/`preload` 的数据获取（单集/批量共用主体），返回 vid→entry 的 data 对象。
     * **单发即败，不做端点/参数级自动重试**（2026-12-03 定案：验证放行形态就是
     * device_level=1，失败重发只会给服务端限流续期——被拒请求计入 IP 限流，
     * 空响应期密集重发正是 11-23/12-03 两次封禁的成因）。失败进 [onEmptyBody] 熔断。
     * [countBackoff]=false 用于后台预取（预取失败不打进前台熔断，2026-11-25 定案）。
     */
    private fun fetchModelData(
        path: String,
        vids: List<String>,
        scene: String,
        identity: HongguoDeviceRegister.Identity,
        countBackoff: Boolean = true
    ): JSONObject {
        AppLog.d(TAG, "play $path vids=${vids.size} first=${vids.first()} scene=$scene level=$PLAY_DEVICE_LEVEL device=${identity.deviceId}")
        val q = playQuery(identity)
        // 诊断期：响应摘要塞进异常 message（android_logs 只回传异常行，message 可观测；
        // 真机验证稳定后 resp 探针可缩短或移除）
        var respProbe = ""
        return runCatching {
            // gzip body 同字节签名发送（官方 7.4.5.32 实测同样是 zlib level 9 的 gzip：
            // X-SS-STUB == MD5(gzip(body))，2026-11-24 抓包核对）
            // debug 桩（HongguoEmptyBodySimStub，仅 BuildConfig.DEBUG 生效）：替换响应为
            // 空 body 驱动换号自愈链端到端验证；release 短路恒 false 零影响
            val text = if (HongguoEmptyBodySimStub.shouldSimulateEmptyBody(path)) {
                ""
            } else {
                v5SignedPost(
                    "${HongguoNetProfiles.playHost()}$path",
                    q, gzipDeflate(modelBody(vids, PLAY_DEVICE_LEVEL, scene)), HongguoPlaybackV5.PLAYBACK_UA
                )
            }
            respProbe = text.take(1200)
            if (text.isEmpty()) onEmptyBody(path, countBackoff, identity.deviceId)
            val payload = JSONObject(text)
            val code = payload.optInt("Code", payload.optInt("code", 0))
            // 业务码统一走 throwForBizCode 分类；101000 仍按 BIZ_101000 透传（上层恢复链
            // 触发重注册的判据，对齐 HGTV 1371「101000→备用设备」语义；BIZ_100001=窗口/
            // 参数特征不触发）
            if (code != 0) throwForBizCode(payload, code, countBackoff)
            val data0 = payload.optJSONObject("data") ?: JSONObject()
            data0.optJSONObject("1004") ?: data0
        }.getOrElse { e ->
            // PlayException（空 body 熔断 / 业务码）原样抛出，其余（HTTP 码/解析）归入路由失败
            if (e is PlayException) throw e
            throw PlayException("${e.message} || resp=$respProbe", "PRELOAD_FAIL")
        }
    }

    /** 播放接口 body：`biz_param` 键序固定、use_server_dns=false、video_platform=1024、
     *  dr_scene=player|preload、mixed_video_id_map.1004；device_level 取
     *  [PLAY_DEVICE_LEVEL]（2026-12-03 验证放行值为 1）。 */

    /** preload/v1 批量 body（对齐 HGTV 1.3.8.6 o0 形态：device_level 4~5 /
     *  use_server_dns=true + cold_start_stage / video_platform=1024 /
     *  dr_scene=preload / mixed_video_id_map；1.3.8.6 对响应无 server_dns
     *  特殊解析，结构与 false 相同）。 */
    internal fun modelBody(vids: List<String>, deviceLevel: Int, scene: String): ByteArray {
        // 手写字符串而不是 JSONObject：官方抓包的 body 是固定键序的紧凑 JSON，org.json 的键序
        // 在单测环境（HashMap 实现）不保证，手写才能与之逐字节一致。vid 已由上层校验为纯数字。
        val ids = vids.joinToString(",") { "\"$it\"" }
        val json = "{\"biz_param\":{\"detail_page_version\":0,\"device_level\":$deviceLevel," +
            "\"disable_digg_stat\":false,\"disable_video_relate_book\":false," +
            "\"need_all_video_definition\":true,\"need_mp4_align\":false," +
            "\"use_os_player\":false,\"use_server_dns\":false,\"video_platform\":1024}," +
            "\"dr_scene\":\"$scene\",\"mixed_video_id_map\":{\"1004\":[$ids]}}"
        return json.toByteArray(Charsets.UTF_8)
    }

    /** gzip（官方 7.4.5.32 实测 zlib level 9、OS 字节 0xFF：把抓包 body 按这个参数压出的
     *  字节，其 MD5 与官方实际发出的 X-SS-STUB 完全相等，2026-11-24 抓包核对）。
     *  爪哇 GZIPOutputStream 固定 level 6 且 `def` 字段 protected 改不了，故手写 gzip 头/尾。
     *  同一份字节既签名又发送。 */
    internal fun gzipDeflate(data: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(byteArrayOf(0x1f, 0x8b.toByte(), 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xff.toByte()))
        val def = java.util.zip.Deflater(java.util.zip.Deflater.BEST_COMPRESSION, true)
        java.util.zip.DeflaterOutputStream(out, def).use { it.write(data) }
        val crc = java.util.zip.CRC32().apply { update(data) }.value
        out.write(
            byteArrayOf(
                (crc and 0xff).toByte(), ((crc shr 8) and 0xff).toByte(),
                ((crc shr 16) and 0xff).toByte(), ((crc shr 24) and 0xff).toByte(),
                (data.size and 0xff).toByte(), ((data.size shr 8) and 0xff).toByte(),
                ((data.size shr 16) and 0xff).toByte(), ((data.size shr 24) and 0xff).toByte()
            )
        )
        return out.toByteArray()
    }

    companion object {
        private const val TAG = "Hongguo"

        /** 直链剩余有效期低于此值就不当缓存用（给一集播放留余量）。 */
        internal const val PLAY_URL_EXPIRY_MARGIN_MS = 10L * 60 * 1000

        /** 缓存地址是否不可用：写入超过 [ttlMs]，或直链过期时间已知且距过期不足安全余量。 */
        internal fun isPlayUrlExpired(
            cachedAtMs: Long, expiresAtMs: Long, nowMs: Long, ttlMs: Long
        ): Boolean =
            nowMs - cachedAtMs > ttlMs ||
                (expiresAtMs > 0 && nowMs >= expiresAtMs - PLAY_URL_EXPIRY_MARGIN_MS)

        /** 播放 host 与画像四元组：改读 HongguoNetProfiles（version.json `hg_net`
         *  热更覆盖，2026-11-21 起；探针实证通过的组合就是其内置档——b 线 host +
         *  运行设备真实画像（HongguoEnv），HGTV F0.n3.f2118b 集群 a/b/c
         *  + lf/lq/hl 共 6 个候选）。 */

        /** video_tab 路径（果映形态无尾斜线；带不带尾斜线实测都放行）。 */
        private const val TAB_PATH = "/reading/bookapi/video_tab/multi_video_model/v1"
        internal const val PLAYER_PATH = "/novel/player/multi_video_model/player/v1"
        internal const val PRELOAD_PATH = "/novel/player/multi_video_model/preload/v1"

        /** `video_model/v1` 单集直取（官方当前客户端形态，2026-11-25 接入）：
         *  域名是 `reading.snssdk.com`（不是 fqnovel 域），路径带尾斜线。 */
        internal const val VIDEO_MODEL_HOST = "https://reading.snssdk.com"
        internal const val VIDEO_MODEL_PATH = "/novel/player/video_model/v1/"

        /** 官方当前客户端公共参数集里的固定画像（官方 7.4.5.32 常见机型；这一路要求
         *  「像官方手机客户端」，与注册身份的真实机型刻意分离）。 */
        private const val CURRENT_CHANNEL = "update_64"
        private const val CURRENT_DEVICE_TYPE = "25053RT47C"
        private const val CURRENT_DEVICE_BRAND = "Redmi"
        private const val CURRENT_OS_VERSION = "16"
        private const val CURRENT_OS_API = "36"

        /** `dr_scene`：官方起播用 player、预取用 preload（2026-11-13 抓包 9/20 条样本一致）。 */
        internal const val DR_PLAYER = "player"
        internal const val DR_PRELOAD = "preload"

        /** 播放接口 200 空 body 的异常 code：服务端限流特征，与设备身份无关（换注册方式
         *  同样空），不触发上层重注册，只触发熔断。 */
        const val EMPTY_BODY = "EMPTY_BODY"

        /** HTTP 200 空 body（1 次即达阈值，2026-12-23 自由化）：身份级软风控（设备级拉黑）
         *  特征——2026-12-15 MuMu 实证覆盖安装旧身份恒空、卸载重装全新身份 PASS，签名修
         *  复与退避等待都救不了已拉黑身份。上层据此触发「全新随机身份换号」自愈（不带旧
         *  ID 继承）。 */
        const val IDENTITY_BLOCKED = "IDENTITY_BLOCKED"

        /** 熔断冷却期内的异常 code（未发网络请求）。 */
        const val COOLDOWN = "COOLDOWN"

        // ---- 业务码分类常量（出处：MyDouyin `internal/hg/playback_fallback.go` 的
        //      classifyPlaybackCode，真网抓包沉淀的服务端业务码分组）。101000 不在映射里：
        //      保持 BIZ_101000 原样透传，上层重注册恢复链靠它触发。----
        /** 服务端限流：计熔断冷却（前台）或整批放弃预取（后台）。 */
        const val RATE_LIMITED = "RATE_LIMITED"

        /** 需登录红果账号后观看。 */
        const val AUTH_REQUIRED = "AUTH_REQUIRED"

        /** 内容不存在、已下架或暂不可观看。 */
        const val CONTENT_UNAVAILABLE = "CONTENT_UNAVAILABLE"

        /** `BaseResp.StatusCode=263175/263176`：设备级拒收，继续请求无益。 */
        const val DEVICE_REJECTED = "DEVICE_REJECTED"

        /** V5 模板画像：与 [HongguoPlaybackV5] 签名 proto 同源（proto 从 query 取
         *  channel/device_type/os_version），版本号另走 [HongguoVersionProfiles.default]。 */
        private const val V5_CHANNEL = "vivo_8662_64"
        private const val V5_DEVICE_TYPE = "PGT-AN10"
        private const val V5_OS_VERSION = "12"

        /** player/v1 播放画像（2026-12-03 真网验证放行整套）：与 [HongguoPlaybackV5] 的
         *  V5 模板画像同值，query/签名 proto/UA 三处一致才放行。 */
        private const val PLAYBACK_CHANNEL = "vivo_8662_64"
        private const val PLAYBACK_DEVICE_TYPE = "PGT-AN10"
        private const val PLAYBACK_OS_VERSION = "12"

        /** OFFICIAL30 生产形态的设备自洽值（PGT-AN10 = 华为 MatePad Pro 12.2：2800*1920
         *  面板、华为平板 densityDpi 档 320；os_api 与 PLAYBACK_OS_VERSION=12 即 Android 12
         *  配对 31）。只与 PGT-AN10/os12 档案对齐，不引入新机型变量。 */
        private const val OFFICIAL30_RESOLUTION = "2800*1920"
        private const val OFFICIAL30_DPI = "320"
        private const val OFFICIAL30_DEVICE_BRAND = "HUAWEI"
        private const val OFFICIAL30_OS_API = "31"

        /** 播放 body 的 device_level（2026-12-03 真网验证放行值；官方 11 月抓包为 3，
         *  现对 3 回空）。固定不升档：失败重发只会给服务端限流续期。 */
        private const val PLAY_DEVICE_LEVEL = 1

        // 预取 2026-12-23 起批量化（每批 ≤[PREFETCH_BATCH_SIZE] 集、1 次签名请求，
        // 见 [playUrlBatch]）；2026-11-25 的逐集形态与其 PREFETCH_GAP_MS(250→800)
        // 集间限速一起成为历史。旧批量 preload/v1 路由仍失效不可用。

        // ---- 预取邻居缓存（2026-12-23 批量化，参照 MyDouyin playback_batch.go）----
        // 批量请求一次带回多集，解析成功的分集留在进程内存缓存（与冷却态同级的进程态，
        // 不落盘）：同身份 15 分钟内的重复预取直接命中、零请求。键绑定 device_id（换号后
        // 旧缓存绝不复用）+ vid + 画质档位；命中校验 = 设备一致 + 未过期（TTL 15 分钟，
        // 叠加 [isPlayUrlExpired] 直链安全余量），任一不满足即弃——CDN 错误后的新解析
        // 绝不从缓存拿到同一坏 URL（参照实现 take 同款校验）。

        /** 每批最多分集数：1 次签名请求携带的 vid 数（MyDouyin playbackBatchSize 同款）。 */
        internal const val PREFETCH_BATCH_SIZE = 5

        /** 邻居缓存条目存活时长。 */
        private const val NEIGHBOUR_TTL_MS = 15L * 60_000L

        /** 邻居缓存条目上限（防异常调用撑爆内存；预取批次常态 ≤10 集）。 */
        private const val NEIGHBOUR_CACHE_MAX = 40

        /** 预取中止码：批量/重发请求命中任一则剩余请求全部放弃。 */
        private val PREFETCH_ABORT_CODES = listOf(COOLDOWN, RATE_LIMITED, DEVICE_REJECTED)

        private class NeighbourEntry(
            val deviceId: String,
            val play: PlayUrl,
            val cachedAtMs: Long
        )

        private val neighbourCache = LinkedHashMap<String, NeighbourEntry>()
        private val neighbourLock = Any()

        /** 缓存键：device_id|vid|画质档位（换设备/换号必 miss；档位不同不复用错误档）。 */
        internal fun neighbourCacheKey(deviceId: String, vid: String, pixels: Int): String =
            "$deviceId|$vid|$pixels"

        internal fun neighbourCachePut(
            deviceId: String, vid: String, pixels: Int, play: PlayUrl,
            now: Long = System.currentTimeMillis()
        ) {
            synchronized(neighbourLock) {
                if (neighbourCache.size >= NEIGHBOUR_CACHE_MAX) {
                    // 惰性清过期项；仍满则按插入序丢最老
                    neighbourCache.entries.removeAll {
                        isPlayUrlExpired(it.value.cachedAtMs, it.value.play.expiresAtMs, now, NEIGHBOUR_TTL_MS)
                    }
                    while (neighbourCache.size >= NEIGHBOUR_CACHE_MAX) {
                        neighbourCache.remove(neighbourCache.keys.first())
                    }
                }
                neighbourCache[neighbourCacheKey(deviceId, vid, pixels)] = NeighbourEntry(deviceId, play, now)
            }
        }

        /** 邻居缓存命中：设备一致 + 未过期才返回；过期项顺带移除，校验不过一律弃（null）。 */
        internal fun neighbourCacheTake(
            deviceId: String, vid: String, pixels: Int,
            now: Long = System.currentTimeMillis()
        ): PlayUrl? {
            synchronized(neighbourLock) {
                val key = neighbourCacheKey(deviceId, vid, pixels)
                val e = neighbourCache[key] ?: return null
                if (e.deviceId != deviceId) return null
                if (isPlayUrlExpired(e.cachedAtMs, e.play.expiresAtMs, now, NEIGHBOUR_TTL_MS)) {
                    neighbourCache.remove(key)
                    return null
                }
                return e.play
            }
        }

        internal fun resetNeighbourCacheForTest() {
            synchronized(neighbourLock) { neighbourCache.clear() }
        }

        // ---- 预取证死标志（2026-12-23 MuMu 实机二轮）----
        // 预取空 body（countBackoff=false）照旧不建前台冷却、不涨黑名单、不触发换号
        // （职责在前台链路），但「此身份已被预取证死」必须记录：否则 playUrlBatch 的
        // 冷却拦截永远查不到状态，预取无限重撞给服务端限流续期。标志只拦预取新请求
        // （邻居缓存命中照常消费），绝不拦前台（前台有完整换号自愈）。集合规模受换号
        // 风暴上限（24h 30 次）约束，无需再设上限。

        private val prefetchDeadDevices = HashSet<String>()
        private val prefetchDeadLock = Any()

        /** 预取空 body：标记该身份已被预取证死。 */
        internal fun markPrefetchDead(deviceId: String) {
            synchronized(prefetchDeadLock) { prefetchDeadDevices.add(deviceId) }
        }

        /** 该身份是否已被预取证死。 */
        internal fun isPrefetchDead(deviceId: String): Boolean =
            synchronized(prefetchDeadLock) { deviceId in prefetchDeadDevices }

        private fun clearPrefetchDead(deviceId: String) {
            synchronized(prefetchDeadLock) { prefetchDeadDevices.remove(deviceId) }
        }

        internal fun resetPrefetchDeadForTest() {
            synchronized(prefetchDeadLock) { prefetchDeadDevices.clear() }
        }

        // ---- 空响应熔断（2026-11-23 探针实证）----
        // 服务端对短时密集的播放接口请求回 200 空 body，封禁期内继续请求不提前解除，
        // 完全静默 8~30 分钟后恢复（当天 4 次变空全部发生在密集请求之后）。收到空 body
        // 即按连续次数递增冷却，冷却期内的取址直接拒绝、不发请求；成功一次清零。进程内存态。

        private const val COOLDOWN_BASE_MS = 3L * 60_000L
        private const val COOLDOWN_MAX_MS = 30L * 60_000L

        @Volatile private var blockedUntil = 0L
        @Volatile private var emptyStreak = 0

        /** 身份拉黑计数：仅前台「真·空 body」（HTTP 200 空 body）递增，与熔断退避计数
         *  [emptyStreak]（限流业务码也计）分开维护——写死规格：限流码/4xx/网络错误/超时
         *  不计入拉黑判定。达到阈值时 onEmptyBody 以 IDENTITY_BLOCKED 出口，上层换号。 */
        @Volatile private var identityBlackStreak = 0

        /** 递增冷却：3 → 6 → 12 → 24 → 30 分钟封顶。 */
        internal fun backoffMs(streak: Int): Long =
            (COOLDOWN_BASE_MS shl (streak - 1).coerceIn(0, 4)).coerceAtMost(COOLDOWN_MAX_MS)

        /** 记一次空响应并进入冷却，返回本次冷却时长。 */
        internal fun noteEmptyBody(): Long {
            emptyStreak += 1
            val backoff = backoffMs(emptyStreak)
            blockedUntil = System.currentTimeMillis() + backoff
            return backoff
        }

        /** 记一次真·空 body（前台路径）的拉黑计数，返回累计值。 */
        internal fun noteIdentityBlack(): Int {
            identityBlackStreak += 1
            return identityBlackStreak
        }

        /** 拉黑计数当前值（换号链日志用）。 */
        internal fun identityBlackCount(): Int = identityBlackStreak

        /**
         * 空 body 拉黑计数的出口 code：达到 [HongguoIdentitySwapPolicy.TRIGGER_STREAK]
         * （1 次，2026-12-23 起）= 身份拉黑特征，以 IDENTITY_BLOCKED 出口交上层换号；
         * 否则普通 EMPTY_BODY 熔断。纯函数，可单测。
         */
        internal fun emptyBodyExitCode(blackStreak: Int): String =
            if (HongguoIdentitySwapPolicy.shouldTriggerSwap(blackStreak)) IDENTITY_BLOCKED else EMPTY_BODY

        /** 冷却剩余毫秒；0 = 可发请求。 */
        internal fun cooldownRemainingMs(now: Long = System.currentTimeMillis()): Long =
            (blockedUntil - now).coerceAtLeast(0L)

        /** 取址成功：连续空响应计数、拉黑计数与冷却清零（换号自愈链也用它重置后再重试）。
         *  [deviceId] 非空时顺带清该身份的预取证死标志（前台取址成功=身份活着；换号后新
         *  deviceId 天然无标志，等价。null=旧调用点，不碰标志集合）。 */
        internal fun noteSuccess(deviceId: String? = null) {
            emptyStreak = 0
            identityBlackStreak = 0
            blockedUntil = 0L
            if (deviceId != null) clearPrefetchDead(deviceId)
        }

        internal fun resetCooldownForTest() = noteSuccess()

        /** 播放 UA：照抄官方 App 抓包格式（`zh_CN_#Hans` + `;tt-ok/…`），机型/系统版本取
         *  [HongguoEnv]（与 query 画像同源）。 */
        internal fun ua(versionCode: String): String = HongguoEnv.uaPlayback(versionCode)
    }

    /**
     * `preload` 路由的传输（2026-11-23 改走 V5 签名）：query 经 [HongguoPlaybackV5.sign] 把 medusa
     * selector 调谐到 12，头集对齐 HGTV 1.3.8.x V5 分支（L3.h，21 个头同名同序）。这份形态
     * 2026-11-24 00:02 在服务端收紧 medusa 校验后真网放行（`HgMedusaVerifyProbeTest`）。
     *
     * 此前这里用 Argus 通道的 signRequest 出 query 再补 medusa：query 的 selector 没调谐，
     * 15/16 的概率与只实现了 12 号分支的 medusa 不自洽。[body] 为 gzip 后的字节，签名与发送同一份。
     */
    private fun v5SignedPost(
        baseUrl: String, q: List<Pair<String, String>>, body: ByteArray, ua: String
    ): String {
        val req = buildPlayRequest(baseUrl, q, body, ua)
        http.newCall(req).execute().use { resp ->
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            // 路径带上端点名：player/preload 两路共用本函数，写死 "preload" 会误导排障
            AppLog.i(TAG, "play ${baseUrl.substringAfterLast("/novel/player/")} resp http=${resp.code} len=${bytes.size}")
            // 空 body 诊断（2026-11-25）：被拒时唯一线索只能在响应头（logid / Retry-After /
            // Server / Set-Cookie / Content-Length）。Set-Cookie 只留名字不打值，避免票据入日志。
            if (bytes.isEmpty()) {
                val hdrs = (0 until resp.headers.size).joinToString(" | ") { i ->
                    val name = resp.headers.name(i)
                    val value = if (name.equals("Set-Cookie", true)) "<omitted>" else resp.headers.value(i).take(160)
                    "$name=$value"
                }
                AppLog.w(TAG, "play empty body headers [$hdrs]")
            }
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            return String(bytes, Charsets.UTF_8)
        }
    }

    /**
     * 构造 `player`/`preload` 路由的请求（不发送）：V5 签名 + 头集组装都在这里，
     * 签名与 body 为同一份字节。
     *
     * 头集 = **V5 极简 8 头**（2026-12-03 真网验证放行，aston mobile-playback-v5.build
     * 同款）：签名产出的 x-khronos / x-helios / x-medusa / Content-Type / x-ss-stub，
     * 加 User-Agent / Accept / Content-Encoding。此前的 7.4.5.32 官方抓包 16 头集
     * （X-Argus/X-Ladon/X-Gorgon 装饰头等）属于已死形态——服务端按整套画像放行，
     * 新 query 配旧头集有被整单拒收的风险，装饰头一并去掉。
     */
    internal fun buildPlayRequest(
        baseUrl: String, q: List<Pair<String, String>>, body: ByteArray, ua: String
    ): Request {
        val signed = HongguoPlaybackV5.sign(q, System.currentTimeMillis(), body)
        return Request.Builder()
            .url("$baseUrl?${signed.query}")
            .header("User-Agent", ua)
            .header("Accept", "application/json")
            .header("Content-Encoding", "gzip")
            .apply { signed.headers.forEach { (k, v) -> header(k, v) } }
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
    }

    // ---- entry 解析：video_model 内联或 fallback_api 二跳（对照 parseEntryPlayInfo） ----
    private fun parseEntry(vid: String, entry: JSONObject, preferredPixels: Int = 0): PlayUrl {
        var model = entry.optJSONObject("video_model")
        if (model == null) {
            val modelStr = entry.optString("video_model")
            if (modelStr.isNotEmpty()) {
                try { model = JSONObject(modelStr) } catch (_: Exception) { }
            }
        }
        if (model == null) {
            throw PlayException("播放接口未返回本集片源模型", "MISSING_MODEL")
        }
        var info = model
        var inline = info.optJSONArray("video_list")?.length() ?: 0 > 0
        if (info.optJSONArray("video_list") == null) inline = false
        if (!inline) {
            // fallback_api 二跳：GET 返回 video_info.data
            val fallbackRaw = model.opt("fallback_api")
            val fallbackUrl = when (fallbackRaw) {
                is String -> {
                    val parsed = try { JSONObject(fallbackRaw) } catch (_: Exception) { null }
                    parsed?.optString("fallback_api")?.ifEmpty { fallbackRaw } ?: fallbackRaw
                }
                is org.json.JSONArray -> fallbackRaw.optString(0)
                else -> {
                    val obj = fallbackRaw as? JSONObject
                    obj?.optString("fallback_api") ?: ""
                }
            }
            if (fallbackUrl.isEmpty()) throw PlayException("播放接口未返回片源地址", "MISSING_MODEL")
            val outerText = http.newCall(
                Request.Builder().url(fallbackUrl)
                    .header("User-Agent", HongguoDeviceRegister.USER_AGENT)
                    .header("Accept", "application/json")
                    .build()
            ).execute().use { resp ->
                if (!resp.isSuccessful) throw PlayException("片源接口 HTTP ${resp.code}", "BUSINESS_REJECTED")
                resp.body?.string() ?: ""
            }
            if (outerText.isBlank()) throw PlayException("片源接口空响应", "EMPTY_RESPONSE")
            val outer = JSONObject(outerText)
            val outerCode = outer.optInt("Code", outer.optInt("code", 0))
            if (outerCode != 0) throw PlayException("片源接口拒绝", "BUSINESS_REJECTED")
            info = outer.optJSONObject("video_info")?.optJSONObject("data")
                ?: throw PlayException("片源接口缺少数据", "MISSING_MODEL")
        }

        // video_list 双形态：直取端点两种都见——JSONObject(键值)与 JSONArray(下标)
        data class Candidate(
            val obj: JSONObject, val codec: String, val codecRank: Int,
            val quality: String, val width: Int, val height: Int, val pixels: Int
        )
        val candidates = ArrayList<Candidate>()
        fun addItem(item: JSONObject?) {
            if (item == null) return
            if (item.optString("main_url").isEmpty() && item.optString("backup_url").isEmpty() &&
                item.optJSONArray("backup_url_list") == null
            ) return
            val meta = item.optJSONObject("video_meta") ?: JSONObject()
            val codec = item.optString("codec_type").ifEmpty { meta.optString("codec_type") }.lowercase()
            // 编码兼容优先：h264=0 / hevc=1；其余（bytevc2 等自研编码不支持）一律 3
            // 占位 rank2 已删——when 永假分支不可达，bytevc2 专属报错在 rows 为空时统一判
            val codecRank = when {
                codec in listOf("h264", "avc", "avc1") -> 0
                codec in listOf("hevc", "h265", "hvc1", "hev1", "bytevc1") -> 1
                else -> 3
            }
            val quality = item.optString("quality_desc").ifEmpty {
                item.optString("definition").ifEmpty { meta.optString("definition") }
            }
            var width = 0; var height = 0
            for (pair in listOf(
                listOf(item.optInt("vwidth", 0), item.optInt("vheight", 0)),
                listOf(item.optInt("width", 0), item.optInt("height", 0)),
                listOf(meta.optInt("vwidth", 0), meta.optInt("vheight", 0)),
                listOf(meta.optInt("width", 0), meta.optInt("height", 0))
            )) {
                if (pair[0] > 0 && pair[1] > 0) { width = pair[0]; height = pair[1]; break }
            }
            val pixels = if (width > 0 && height > 0) minOf(width, height)
            else Regex("\\d+").find(quality)?.value?.toIntOrNull() ?: 0
            candidates.add(Candidate(item, codec, codecRank, quality, width, height, pixels))
        }
        when (val vl = info.opt("video_list")) {
            is org.json.JSONArray -> for (i in 0 until vl.length()) addItem(vl.optJSONObject(i))
            is JSONObject -> for (key in vl.keys()) addItem(vl.optJSONObject(key))
        }
        val hasCompatible = candidates.any { it.codecRank < 2 }
        val rows = candidates.filter { it.codecRank < if (hasCompatible) 2 else 3 }
            .sortedWith(compareBy({ it.codecRank }, { -it.pixels }))
        if (rows.isEmpty()) {
            // 排障 dump：看 fplay/multi 响应里到底给了什么（2026-11-10 player/v1 形态；
            // video_list 为 JSONArray 时 optJSONObject 恒 null，附 codecs 汇总与二跳线索）
            runCatching {
                val codecs = candidates.joinToString(",") { it.codec }
                AppLog.w(TAG, "no codec candidates; info.keys=" + info.keys().asSequence().toList() +
                    " codecs=[" + codecs + "]" +
                    " video_list=" + (info.optJSONArray("video_list")?.toString()
                        ?.take(600) ?: "null") +
                    " fallback_api=" + model.opt("fallback_api")?.toString()?.take(200))
            }
            if (candidates.any { it.codec in listOf("bytevc2", "bvc2") } && !hasCompatible) {
                throw PlayException("本集使用 ByteVC2 编码，当前播放器暂不支持", "UNSUPPORTED_BYTEVC2")
            }
            throw PlayException("本集暂未提供兼容的 H.264/HEVC 片源", "MISSING_MODEL")
        }
        // 按目标档位选候选（Candidate 是本函数局部类，匹配逻辑收在函数内）：
        // preferred<=0 或候选全无尺寸信息 = 默认取最高档（rows.first）；
        // 有目标时取「不超过目标的最高档」，全超目标取最低档（就近降级），
        // 同档内保持编码兼容优先（rows 已按编码兼容优先、像素降序排好）。
        fun pickByPreference(preferred: Int): Candidate {
            if (preferred <= 0) return rows.first()
            val withPixels = rows.filter { it.pixels > 0 }
            if (withPixels.isEmpty()) return rows.first()
            val target = withPixels.filter { it.pixels <= preferred }.maxByOrNull { it.pixels }
                ?: withPixels.minByOrNull { it.pixels }!!
            return rows.first { it.pixels == target.pixels }
        }
        val best = pickByPreference(preferredPixels)
        // 进度条雪碧图（big_thumbs 与 video_list 平级，恒在 video_model 层；多条取格子最大者）
        val bigThumbs = model.optJSONArray("big_thumbs")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                .maxByOrNull { it.optInt("img_x_size", 0) }
                ?.let { t ->
                    val u = t.optString("img_url").ifEmpty {
                        t.optJSONArray("img_urls")?.optString(0) ?: ""
                    }
                    val cellW = t.optInt("img_x_size", 0)
                    val cellH = t.optInt("img_y_size", 0)
                    val xLen = t.optInt("img_x_len", 0)
                    val interval = t.optInt("interval", 0)
                    if (u.isNotEmpty() && cellW > 0 && cellH > 0 && xLen > 0 && interval > 0) {
                        BigThumbs(
                            imageUrl = u,
                            cellWidth = cellW,
                            cellHeight = cellH,
                            xLen = xLen,
                            intervalSec = interval,
                            frameCount = t.optInt("img_num", 0)
                        )
                    } else null
                }
        }
        // 本集全部可用档位（兼容编码候选，降序去重）供播放 UI 画质弹窗展示
        val availableQualities = candidates
            .filter { it.codecRank < (if (hasCompatible) 2 else 3) && it.pixels > 0 }
            .map { it.pixels }.distinct().sortedDescending()
        val spade = best.obj.optString("spade_a").ifEmpty {
            best.obj.optJSONObject("encrypt_info")?.optString("spade_a") ?: ""
        }
        // kid（CENC key id）：encrypt_info.kid / model 顶层 / 选中流对象三处依次找
        // （同集各档同 kid，openhongguo 2026-10-24 观察）。形态可能是 hex(32) 或 base64(24/22)，
        // 统一归一到 32 位 hex；解不出时留 null（ClearKey 不可用，回落整集解密）。
        val kidRaw = best.obj.optJSONObject("encrypt_info")?.optString("kid")?.takeIf { it.isNotEmpty() }
            ?: model.optString("kid").takeIf { it.isNotEmpty() }
            ?: best.obj.optString("kid").takeIf { it.isNotEmpty() }
        val kidHex = kidRaw?.let { raw -> normalizeKeyHex(raw) }
        if (kidRaw != null && kidHex == null) {
            AppLog.w(TAG, "kid unparsable len=${kidRaw.length} vid=$vid")
        }
        // spade_a 可能是非常规形态（base64 解不出/长度不足，直取端点偶见），
        // 容错按无密钥明文处理（URL 为明文流时正确；真加密流会在播放期自然报错）
        val contentKey = if (spade.isNotEmpty()) runCatching { deriveContentKey(spade) }.getOrNull() else null
        val keySeed = info.optString("key_seed")
        // 直链过期时刻（毫秒）：video_model 内 url_expire（优先）/expire_time，其次响应
        // data 顶层（entry 行）同名字段，秒级 Unix 时间戳 ×1000（optLong 兼容数字字符串）；
        // 全缺失存 0（未知，缓存层只按 TTL 判）
        val expireSec = model.optLong("url_expire").takeIf { it > 0 }
            ?: model.optLong("expire_time").takeIf { it > 0 }
            ?: entry.optLong("url_expire").takeIf { it > 0 }
            ?: entry.optLong("expire_time").takeIf { it > 0 }
            ?: 0L
        val expiresAtMs = expireSec * 1000L
        val urls = ArrayList<String>()
        best.obj.optString("main_url").takeIf { it.isNotEmpty() }?.let { urls.add(it) }
        best.obj.optString("backup_url").takeIf { it.isNotEmpty() }?.let { urls.add(it) }
        best.obj.optJSONArray("backup_url_list")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optString(i).takeIf { it.isNotEmpty() }?.let { urls.add(it) }
            }
        }
        for (candidate in urls) {
            try {
                val media = if (keySeed.isNotEmpty()) {
                    decryptSpadeUrl(candidate, decodeFlexibleBase64(keySeed))
                } else {
                    val plain = cleanUrl(candidate)
                    if (plain.startsWith("http")) plain
                    else runCatching {
                        // V5 起 URL 可能以 Base64 文本下发（PR#13 playbackURL 明文变体）
                        String(decodeFlexibleBase64(candidate), Charsets.UTF_8)
                            .trimEnd('\u0000').trim()
                    }.getOrElse { plain }
                }
                val checked = checkedUrl(media)
                AppLog.d(
                    TAG, "play picked codec=${best.codec} quality=${best.quality} " +
                        "${best.width}x${best.height} encrypted=${contentKey != null} host=${java.net.URI(checked).host}" +
                        " preferred=$preferredPixels available=$availableQualities"
                )
                return PlayUrl(
                    url = checked,
                    contentKeyHex = contentKey?.let { HongguoCrypto.toHex(it) },
                    codec = when (best.codec) {
                        "bytevc1" -> "hevc"
                        "bvc2" -> "bytevc2"
                        else -> best.codec
                    },
                    quality = best.quality.ifEmpty { if (best.pixels > 0) "${best.pixels}p" else "" },
                    width = best.width,
                    height = best.height,
                    durationSec = model.optLong("video_duration", info.optLong("video_duration", 0L)),
                    vid = vid,
                    pixels = best.pixels,
                    availableQualities = availableQualities,
                    bigThumbs = bigThumbs,
                    kidHex = kidHex,
                    expiresAtMs = expiresAtMs
                )
            } catch (_: Exception) {
                // 尝试下一候选 URL
            }
        }
        throw PlayException("本集片源地址无法解析", "INVALID_RESPONSE")
    }

    // ---- spade_a 内容密钥派生（对照 deriveContentKey） ----
    private fun deriveContentKey(value: String): ByteArray {
        val normalized = value.replace("-", "+").replace("_", "/")
        val raw = Base64.decode(normalized, Base64.DEFAULT)
        require(raw.size >= 3) { "spade_a too short" }
        var v8 = raw.size - ((raw[0].toInt() and 0xFF) xor (raw[1].toInt() and 0xFF) xor (raw[2].toInt() and 0xFF)) + 47
        v8 = minOf(v8, raw.size - 1)
        require(v8 >= 33) { "spade_a key length invalid" }
        val work = raw.copyOfRange(1, 1 + v8)
        var a = 85; var b = 246
        for (i in 0 until v8) {
            val old = work[i].toInt() and 0xFF
            val previous = if (i and 1 == 1) a else b
            if (i and 1 == 1) a = old else b = old
            val pop = Integer.bitCount(i)
            work[i] = ((-21 - pop + (previous xor old)) and 0xFF).toByte()
        }
        val hex = String(work.copyOfRange(1, 33), Charsets.US_ASCII)
        require(hex.matches(Regex("^[0-9a-fA-F]{32}$"))) { "App 视频密钥格式无效" }
        return HongguoCrypto.hexToBytes(hex.lowercase())
    }

    // ---- spade URL 解密（对照 decryptSpadeUrl：头 0xA8 xx 0x01 0x00 + AES-128-CBC） ----
    private fun decryptSpadeUrl(value: String, seed: ByteArray): String {
        val raw = decodeFlexibleBase64(value)
        require(raw.size >= 5) { "spade URL too short" }
        require((raw[0].toInt() and 0xFF) == 0xA8 && (raw[2].toInt() and 0xFF) == 0x01 && (raw[3].toInt() and 0xFF) == 0x00) {
            "spade URL header format error"
        }
        val cipherLength = (raw.size - 4) / 16 * 16
        require(cipherLength > 0) { "spade URL no block" }
        val constants = HongguoCrypto.hexToBytes(
            "4dd4c2e6b83162090e52b3c7a6733ba41cb2462b829ab58a196b39db57177524f49baf7f08e8d68d26a72e37c1a95a2f1f05a51892aef2949732b62a38aadd58"
        )
        val h1 = HongguoCrypto.sha512(seed)
        val h2 = HongguoCrypto.sha512(h1 + constants)
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(h2.copyOfRange(0, 16), "AES"), IvParameterSpec(h2.copyOfRange(16, 32)))
        var plaintext = cipher.doFinal(raw.copyOfRange(4, 4 + cipherLength))
        if (plaintext.isNotEmpty()) {
            val padding = plaintext[plaintext.size - 1].toInt() and 0xFF
            if (padding in 1..16 && padding <= plaintext.size) {
                plaintext = plaintext.copyOfRange(0, plaintext.size - padding)
            }
        }
        var end = plaintext.size
        while (end > 0 && plaintext[end - 1] == 0.toByte()) end--
        return String(plaintext.copyOfRange(0, end), Charsets.UTF_8)
    }

    private fun cleanUrl(value: String): String {
        // 去掉可能的外层引号与空白
        return value.trim().trim('"')
    }

    /** URL/地址字段可能是明文 http(s)、标准 Base64 或 URL-safe 无填充变体（V5 起，
     *  PR#13 decodePlaybackBase64）；统一规范化到标准填充形态再解。 */
    private fun decodeFlexibleBase64(value: String): ByteArray {
        val normalized = value.trim().replace("-", "+").replace("_", "/")
            .let { it + "=".repeat((4 - it.length % 4) % 4) }
        return Base64.decode(normalized, Base64.DEFAULT)
    }

    /** kid/key 字段形态归一：hex(32) 原样；base64(24/22, 可能 URL-safe) 解码转 hex；
     *  其余返回 null（调用方回落旧路径）。 */
    private fun normalizeKeyHex(raw: String): String? {
        val s = raw.trim()
        if (s.matches(Regex("^[0-9a-fA-F]{32}$"))) return s.lowercase()
        if (s.length in 22..24) {
            return runCatching {
                HongguoCrypto.toHex(decodeFlexibleBase64(s))
            }.getOrNull()?.takeIf { it.length == 32 }
        }
        return null
    }

    private fun checkedUrl(value: String): String {
        val uri = java.net.URI(value)
        val host = uri.host ?: throw PlayException("片源地址格式无效", "INVALID_RESPONSE")
        val domains = listOf("qznovelvod.com", "fqnovelvod.com", "douyinvod.com")
        val okHost = domains.any { host == it || host.endsWith(".$it") }
        if (uri.scheme != "https" || !okHost) {
            throw PlayException("片源返回了不受支持的服务地址", "SECURITY_BLOCKED")
        }
        return value
    }
}
