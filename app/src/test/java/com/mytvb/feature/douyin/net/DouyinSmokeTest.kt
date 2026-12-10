package com.mytvb.feature.douyin.net

import com.mytvb.NetProbeGuard
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 抖音 web 链路的**单枪**真网验证（机制照 scripts/hgtv-sign/README.md「真网验证：单枪流程」）：
 * ensureAnonymous（ttwid 游客注册，字节侧，注册后缓存复用）→ recommendFeed → 取首条 →
 * 对 playUrls[0] 发带 `Range: bytes=0-65535` 的 GET 验证可播。播放请求头只有 UA 与
 * `Referer: https://www.douyin.com/`、不带 Cookie（对照参考实现 mode_douyin.go 26-27）。
 * detail（/aweme/v1/web/aweme/detail/）游客态 403，首版不依赖：拆到独立用例
 * [detailProbe]，只有放行文件 FIRE_DETAIL 存在才发，独立于 FIRE。
 *
 * 运行方式：**必须带 `--no-build-cache`**——FIRE 放行状态不在 Gradle 缓存键里，不带时
 * 上次结果 FROM-CACHE 空跑，真发不会发生。单枪示例：
 * ```
 * MYTVB_NET_PROBE=true ./gradlew :app:testDebugUnitTest --no-build-cache \
 *   --tests "com.mytvb.feature.douyin.net.DouyinSmokeTest"
 * ```
 * 登录态读接口的探针（关注流 FIRE_FOLLOW / 观看历史 FIRE_HISTORY / 评论 FIRE_COMMENT，
 * 各自独立放行文件才发）需要登录 cookie：环境变量 `MYTVB_DY_COOKIE` 传浏览器导出的
 * douyin.com cookie 整串，未登录时关注流与历史直接判未登录、不发包。
 * 两段式，避免探针自身的毛病浪费枪：
 *  - 默认 dry-run：ttwid 注册（缺时真注册）+ 组装请求落盘，**不向 www.douyin.com 发任何请求**；
 *  - 探针目录创建 FIRE 文件才真发，发完即删该文件，重跑不会再发。
 *
 * 每一步的请求（URL、query、头、a_bogus）与响应（feed 原始响应体截 256KB、解析统计、
 * 首条档位清单、play 的状态码/Content-Type/Content-Range/字节数/前 16 字节 hex）都落盘
 * `app/build/douyin-probe/` 下，供离线核对（落盘的是发送前收到的确切请求）。
 * 被拒立即停手，不要连跑。
 */
class DouyinSmokeTest {

    @Test
    fun smoke() {
        NetProbeGuard.assumeEnabled()
        val dir = probeDir().apply { mkdirs() }
        val fire = File(dir, "FIRE")
        val http = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()
        val store = FileSessionStore(File(dir, "session.json"))
        val client = DouyinClient(http, store, DouyinAbogus(DouyinClient.USER_AGENT))

        // 身份先行：ttwid 是注册制身份（字节侧接口，非抖音主站），缺时真注册并缓存
        try {
            client.ensureAnonymous()
        } catch (e: Exception) {
            println("DOUYIN[probe] ensureAnonymous EXC ${e.javaClass.simpleName}: ${e.message}")
            return
        }
        dump(
            dir, "01_session.json", JSONObject()
                .put("ttwid", store.get(DouyinClient.KEY_TTWID))
                .put("msToken", store.get(DouyinClient.KEY_MS_TOKEN))
                .put("verifyFp", store.get(DouyinClient.KEY_VERIFY_FP))
        )

        if (!fire.exists()) {
            // dry-run：只组装并落盘。detail 用占位 aweme_id 核对 query/a_bogus 拼法
            dumpRequest(dir, "02_feed_request_dry.json", client.buildFeedRequest(1))
            dumpRequest(dir, "03_detail_request_dry.json", client.buildDetailRequest(DRY_AWEME_ID))
            println("DOUYIN[probe] DRY-RUN 未发送；确认后创建 ${fire.path} 再重跑才会真发")
            return
        }
        fire.delete()

        // 1) 推荐流一页（原始响应体截 256KB 落盘）
        val t0 = System.currentTimeMillis()
        var feedBody = ""
        val page = client.recommendFeed(
            1,
            onRequest = { dumpRequest(dir, "02_feed_request.json", it) },
            onResponse = { feedBody = it }
        )
        File(dir, "03_feed_body.txt").writeBytes(truncated(feedBody, FEED_BODY_LIMIT))
        val first = page.items.first()
        dump(
            dir, "04_feed_response.json", JSONObject()
                .put("ms", System.currentTimeMillis() - t0)
                .put("items", page.items.size)
                .put("hasMore", page.hasMore)
                // 解析统计：原始条数与各类剔除条数（四者之和 = rawCount）
                .put("rawCount", page.rawCount)
                .put("albumSkipped", page.albumSkipped)
                .put("liveSkipped", page.liveSkipped)
                .put("noPlaySkipped", page.noPlaySkipped)
                .put("first", itemSummary(first))
        )
        println(
            "DOUYIN[probe] feed items=${page.items.size} raw=${page.rawCount}" +
                " album=${page.albumSkipped} live=${page.liveSkipped} noPlay=${page.noPlaySkipped}" +
                " hasMore=${page.hasMore} first=${first.awemeId} gears=${first.gears.size}"
        )

        // 2) 首选播放地址带 Range 的 GET：头只有 UA 与 Referer，无 Cookie（参考 mode_douyin.go 26-27）
        val playUrl = first.playUrls[0]
        val playReq = Request.Builder()
            .url(playUrl)
            .header("User-Agent", DouyinClient.USER_AGENT)
            .header("Referer", "https://www.douyin.com/")
            .header("Range", "bytes=0-65535")
            .build()
        dumpRequest(dir, "05_play_request.json", playReq)
        val t1 = System.currentTimeMillis()
        http.newCall(playReq).execute().use { resp ->
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            val ok = (resp.code == 200 || resp.code == 206) && bytes.isNotEmpty()
            dump(
                dir, "06_play_response.json", JSONObject()
                    .put("http", resp.code)
                    .put("ms", System.currentTimeMillis() - t1)
                    .put("bytes", bytes.size)
                    .put("contentRange", resp.header("Content-Range"))
                    .put("contentType", resp.header("Content-Type"))
                    .put("head16Hex", headHex(bytes))
                    .put("ok", ok)
            )
            println("DOUYIN[probe] play http=${resp.code} bytes=${bytes.size} head16=${headHex(bytes)}")
            if (!ok) {
                error("播放地址不可播：HTTP ${resp.code} bytes=${bytes.size} url=$playUrl")
            }
        }
        println("DOUYIN[probe] FIRE 链路通过，落盘目录 ${dir.absolutePath}")
    }

    /**
     * detail（/aweme/v1/web/aweme/detail/）单独真发用例，独立于 [smoke] 的 FIRE：
     * 默认不真发，放行文件 FIRE_DETAIL 存在才发（发完即删，重跑不会再发）。
     * 游客态 403（上一枪实测），本用例只取证不断言：403 时把 [DouyinHttpException]
     * 的状态码/风控头/头摘要/体前 2KB 落盘，供核对 detail 是否仍不可用。
     */
    @Test
    fun detailProbe() {
        NetProbeGuard.assumeEnabled()
        val dir = probeDir().apply { mkdirs() }
        val fire = File(dir, "FIRE_DETAIL")
        if (!fire.exists()) {
            println("DOUYIN[probe] detail 默认不真发；确要取证时创建 ${fire.path} 再重跑")
            return
        }
        fire.delete()
        val http = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()
        val store = FileSessionStore(File(dir, "session.json"))
        val client = DouyinClient(http, store, DouyinAbogus(DouyinClient.USER_AGENT))
        client.ensureAnonymous()

        // detail 要真实 aweme_id：先取一页推荐流拿首条（d1 前缀落盘，不覆盖 smoke 的文件）
        val page = client.recommendFeed(1, onRequest = { dumpRequest(dir, "d1_feed_request.json", it) })
        val id = page.items.first().awemeId
        println("DOUYIN[probe] detail probe aweme=$id")

        try {
            val video = client.videoDetail(id) { dumpRequest(dir, "d2_detail_request.json", it) }
            dump(
                dir, "d3_detail_response.json", JSONObject()
                    .put("ok", true)
                    .put("video", itemSummary(video))
            )
            println("DOUYIN[probe] detail 可用 aweme=${video.awemeId} playUrls=${video.playUrls.size}")
        } catch (e: DouyinHttpException) {
            dump(
                dir, "d3_detail_response.json", JSONObject()
                    .put("ok", false)
                    .put("http", e.httpCode)
                    .put("riskHeader", e.riskHeader)
                    .put("headersSummary", e.headersSummary)
                    .put("bodySnippet", e.bodySnippet)
            )
            println("DOUYIN[probe] detail HTTP ${e.httpCode} risk=${e.riskHeader}（取证已落盘）")
        }
    }

    /**
     * 关注流（/aweme/v1/web/follow/feed/）真发用例，独立放行文件 FIRE_FOLLOW（发完
     * 即删）。需登录：未登录（会话无有效 sessionid）直接判未登录、不发包（放行文件
     * 保留，注入 cookie 后无需重建）；登录 cookie 经环境变量 MYTVB_DY_COOKIE 注入。
     */
    @Test
    fun followFeedProbe() {
        NetProbeGuard.assumeEnabled()
        val dir = probeDir().apply { mkdirs() }
        val fire = File(dir, "FIRE_FOLLOW")
        if (!fire.exists()) {
            println("DOUYIN[probe] followFeed 默认不真发；确要取证时创建 ${fire.path} 再重跑")
            return
        }
        val client = probeClient(dir)
        if (!client.isLoggedIn()) {
            println("DOUYIN[probe] followFeed 未登录（会话无 sessionid），不发包；经 MYTVB_DY_COOKIE 注入登录 cookie 后重跑")
            return
        }
        fire.delete()

        try {
            val page = client.followFeed(0, onRequest = { dumpRequest(dir, "f1_follow_feed_request.json", it) })
            dump(dir, "f2_follow_feed_response.json", feedPageSummary(page))
            println(
                "DOUYIN[probe] followFeed items=${page.items.size} cursor=${page.cursor}" +
                    " hasMore=${page.hasMore} raw=${page.rawCount}"
            )
        } catch (e: DouyinHttpException) {
            dump(
                dir, "f2_follow_feed_response.json", JSONObject()
                    .put("ok", false)
                    .put("http", e.httpCode)
                    .put("riskHeader", e.riskHeader)
                    .put("headersSummary", e.headersSummary)
                    .put("bodySnippet", e.bodySnippet)
            )
            println("DOUYIN[probe] followFeed HTTP ${e.httpCode} risk=${e.riskHeader}（取证已落盘）")
        }
    }

    /**
     * 观看历史（/aweme/v1/web/history/read/）真发用例，独立放行文件 FIRE_HISTORY
     * （发完即删）。需登录：未登录直接判未登录、不发包（放行文件保留，注入 cookie
     * 后无需重建）。
     */
    @Test
    fun historyProbe() {
        NetProbeGuard.assumeEnabled()
        val dir = probeDir().apply { mkdirs() }
        val fire = File(dir, "FIRE_HISTORY")
        if (!fire.exists()) {
            println("DOUYIN[probe] watchHistory 默认不真发；确要取证时创建 ${fire.path} 再重跑")
            return
        }
        val client = probeClient(dir)
        if (!client.isLoggedIn()) {
            println("DOUYIN[probe] watchHistory 未登录（会话无 sessionid），不发包；经 MYTVB_DY_COOKIE 注入登录 cookie 后重跑")
            return
        }
        fire.delete()

        try {
            val page = client.watchHistory(0, onRequest = { dumpRequest(dir, "h1_history_request.json", it) })
            dump(dir, "h2_history_response.json", feedPageSummary(page))
            println(
                "DOUYIN[probe] watchHistory items=${page.items.size} cursor=${page.cursor}" +
                    " hasMore=${page.hasMore} raw=${page.rawCount}"
            )
        } catch (e: DouyinHttpException) {
            dump(
                dir, "h2_history_response.json", JSONObject()
                    .put("ok", false)
                    .put("http", e.httpCode)
                    .put("riskHeader", e.riskHeader)
                    .put("headersSummary", e.headersSummary)
                    .put("bodySnippet", e.bodySnippet)
            )
            println("DOUYIN[probe] watchHistory HTTP ${e.httpCode} risk=${e.riskHeader}（取证已落盘）")
        }
    }

    /**
     * 评论列表（/aweme/v1/web/comment/list/）真发用例，独立放行文件 FIRE_COMMENT
     * （发完即删）。游客态可发：aweme_id 从推荐流首条取（真发一枪 feed），评论取首页。
     */
    @Test
    fun commentProbe() {
        NetProbeGuard.assumeEnabled()
        val dir = probeDir().apply { mkdirs() }
        val fire = File(dir, "FIRE_COMMENT")
        if (!fire.exists()) {
            println("DOUYIN[probe] comments 默认不真发；确要取证时创建 ${fire.path} 再重跑")
            return
        }
        fire.delete()
        val client = probeClient(dir)

        // 评论要真实 aweme_id：先取一页推荐流拿首条（c1 前缀落盘）
        val page = client.recommendFeed(1, onRequest = { dumpRequest(dir, "c1_feed_request.json", it) })
        val id = page.items.first().awemeId
        println("DOUYIN[probe] comment probe aweme=$id")

        try {
            val comments = client.comments(id, 0, onRequest = { dumpRequest(dir, "c2_comment_request.json", it) })
            dump(
                dir, "c3_comment_response.json", JSONObject()
                    .put("awemeId", id)
                    .put("items", comments.items.size)
                    .put("nextCursor", comments.nextCursor)
                    .put("hasMore", comments.hasMore)
                    .put("first", commentSummary(comments.items.firstOrNull()))
            )
            println(
                "DOUYIN[probe] comments aweme=$id items=${comments.items.size}" +
                    " nextCursor=${comments.nextCursor} hasMore=${comments.hasMore}"
            )
        } catch (e: DouyinHttpException) {
            dump(
                dir, "c3_comment_response.json", JSONObject()
                    .put("ok", false)
                    .put("http", e.httpCode)
                    .put("riskHeader", e.riskHeader)
                    .put("headersSummary", e.headersSummary)
                    .put("bodySnippet", e.bodySnippet)
            )
            println("DOUYIN[probe] comments HTTP ${e.httpCode} risk=${e.riskHeader}（取证已落盘）")
        }
    }

    /**
     * 探针客户端：session.json 会话（ttwid 等跨 dry-run/FIRE 复用）+ 环境变量
     * MYTVB_DY_COOKIE 注入登录 cookie（写进 store，注入结果打印不落 cookie 明文）。
     */
    private fun probeClient(dir: File): DouyinClient {
        val http = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()
        val store = FileSessionStore(File(dir, "session.json"))
        val client = DouyinClient(http, store, DouyinAbogus(DouyinClient.USER_AGENT))
        client.ensureAnonymous()
        System.getenv("MYTVB_DY_COOKIE")?.takeIf { it.isNotBlank() }?.let {
            store.put(DouyinClient.KEY_LOGIN_COOKIE, it)
            println("DOUYIN[probe] 已注入 MYTVB_DY_COOKIE 登录 cookie（isLoggedIn=${client.isLoggedIn()}）")
        }
        return client
    }

    /** feed 页响应摘要：条数、游标、剔除统计与首条概要（关注流 / 观看历史共用）。 */
    private fun feedPageSummary(page: DouyinFeedPage): JSONObject = JSONObject()
        .put("items", page.items.size)
        .put("hasMore", page.hasMore)
        .put("cursor", page.cursor)
        .put("rawCount", page.rawCount)
        .put("albumSkipped", page.albumSkipped)
        .put("liveSkipped", page.liveSkipped)
        .put("noPlaySkipped", page.noPlaySkipped)
        .put("first", page.items.firstOrNull()?.let { itemSummary(it) } ?: JSONObject())

    /** 评论概要（长字段截断，落盘可读）。 */
    private fun commentSummary(c: DouyinComment?): JSONObject {
        if (c == null) {
            return JSONObject()
        }
        return JSONObject()
            .put("commentId", c.commentId)
            .put("text", c.text.take(80))
            .put("authorId", c.authorId)
            .put("authorName", c.authorName)
            .put("avatar", c.avatar.take(120))
            .put("likes", c.likes)
            .put("createTimeSec", c.createTimeSec)
            .put("ipLabel", c.ipLabel)
    }

    /** 仓库根 app/build/douyin-probe（user.dir 从 app/ 起步时向上找 settings.gradle.kts）。 */
    private fun probeDir(): File {
        var root: File? = File(System.getProperty("user.dir") ?: ".")
        while (root != null && !File(root, "settings.gradle.kts").exists()) root = root.parentFile
        return File(root ?: error("找不到仓库根（settings.gradle.kts）"), "app/build/douyin-probe")
    }

    /** 请求落盘：URL、query、a_bogus（解码值）与全部头。 */
    private fun dumpRequest(dir: File, name: String, req: Request) {
        dump(
            dir, name, JSONObject()
                .put("method", req.method)
                .put("url", req.url.toString())
                .put("query", req.url.encodedQuery)
                .put("a_bogus", req.url.queryParameter("a_bogus"))
                .put(
                    "headers",
                    JSONArray().apply {
                        for (h in req.headers.names()) put(JSONArray(listOf(h, req.header(h))))
                    }
                )
        )
    }

    /** 响应摘要里的条目概要（长字段截断，落盘可读），含档位清单与广告打标。 */
    private fun itemSummary(v: DouyinVideo): JSONObject = JSONObject()
        .put("awemeId", v.awemeId)
        .put("desc", v.desc.take(80))
        .put("authorId", v.authorId)
        .put("authorName", v.authorName)
        .put("durationMs", v.durationMs)
        .put("likeCount", v.likeCount)
        .put("commentCount", v.commentCount)
        .put("coverUrl", v.coverUrl.take(120))
        .put("isAd", v.isAd)
        .put("playUrls", JSONArray(v.playUrls.map { it.take(120) }))
        .put(
            "gears",
            JSONArray().apply {
                for (g in v.gears) {
                    put(
                        JSONObject()
                            .put("label", g.label)
                            .put("sizeBytes", g.sizeBytes)
                            .put("h265", g.h265)
                            .put("dash", g.dash)
                            .put("url", g.url.take(120))
                    )
                }
            }
        )

    /** 前 16 字节的十六进制（文件魔数核对：mp4 应见 ftyp 盒）。 */
    private fun headHex(bytes: ByteArray): String =
        bytes.take(16).joinToString("") { "%02X".format(it.toInt() and 0xFF) }

    /** 原始响应体按字节截断（可能截断在多字节字符中间，仅取证落盘用）。 */
    private fun truncated(body: String, limit: Int): ByteArray {
        val bytes = body.toByteArray(Charsets.UTF_8)
        return if (bytes.size <= limit) bytes else bytes.copyOf(limit)
    }

    private fun dump(dir: File, name: String, o: JSONObject) {
        File(dir, name).writeText(o.toString(1), Charsets.UTF_8)
    }

    /** 探针专用文件会话库：ttwid 等缓存到 session.json，跨 dry-run/FIRE 复用（生产用 PrefsDouyinSessionStore）。 */
    private class FileSessionStore(private val file: File) : DouyinSessionStore {

        private val map = LinkedHashMap<String, String>()

        init {
            if (file.exists()) {
                val o = JSONObject(file.readText(Charsets.UTF_8))
                for (k in o.keys()) map[k] = o.optString(k)
            }
        }

        @Synchronized
        override fun get(key: String): String? = map[key]

        @Synchronized
        override fun put(key: String, value: String) {
            map[key] = value
            file.parentFile?.mkdirs()
            file.writeText(JSONObject(map).toString(1), Charsets.UTF_8)
        }
    }

    private companion object {
        /** dry-run 详情请求的占位 aweme_id（真发时取 feed 首条，不用别人视频号）。 */
        const val DRY_AWEME_ID = "0"

        /** feed 原始响应体落盘截断长度（256KB）。 */
        const val FEED_BODY_LIMIT = 256 * 1024
    }
}
