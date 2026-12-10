package com.mytvb.feature.douyin.net

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

/**
 * 未登录调用需登录的接口（关注流 / 观看历史 / 当前用户）：前置闸抛出，不组装请求
 * 不发包——这些接口游客态必被拦，省一枪。
 */
internal class DouyinLoginRequiredException(val path: String) :
    IllegalStateException("抖音 $path 需要登录：会话无有效登录 cookie（sessionid）")

/** 业务码非 0（status_code 随异常携带，调用方按码决定处理）。 */
internal class DouyinStatusException(val path: String, val code: Int) :
    IllegalStateException("抖音 $path status_code=$code")

/** 命中风控（响应头 X-Vc-Bdturing-Parameters 非空）：要求先完成验证，不要重试硬闯。 */
internal class DouyinVerifyException(val path: String) :
    IllegalStateException("抖音 $path 命中风控，要求先完成验证")

/** 响应无可用内容：aweme_list 为空、条目均无可播地址或 aweme_detail 缺失。 */
internal class DouyinEmptyResultException(val path: String, detail: String) :
    IllegalStateException("抖音 $path 无可用内容：$detail")

/**
 * 传输层失败：HTTP 非 200 或空响应体（签名/登录态被拒时常为空体）。带完整取证：
 * 风控头有无、响应头摘要与响应体前 2KB，供离线核对被拒原因，明确失败不兜底。
 */
internal class DouyinHttpException(
    val path: String,
    val httpCode: Int,
    val riskHeader: Boolean,
    val headersSummary: String,
    val bodySnippet: String,
    message: String
) : IllegalStateException(message)

/**
 * 游标流一页的单次拉取（组装 + 发送 + 解析成页，不含续拉）。followFeed /
 * watchHistory 的空页续拉循环经此取页；默认实现走现有 OkHttp 路径，单测注入桩
 * 替换发送路径。
 */
internal fun interface DouyinFeedFetcher {
    /** 拉取 cursor 指定的一页（含 requireStatus 与剔除统计）。 */
    fun fetchPage(cursor: Long): DouyinFeedPage
}

/**
 * 抖音 web 接口最小网络层：ttwid 游客注册、推荐流一页、视频详情；登录态读接口
 * （关注流 / 观看历史 / 评论列表 / 当前登录用户）。
 *
 * 请求组装对照参考实现 margbug01/MyDouyin internal/dy/client.go 的 callWithLogin
 * （2026-12 读稿），顺序与编码不容改动——a_bogus 对整串 query 签名：
 * 1. baseQuery 假浏览器固定参数；2. `&verifyFp=<fp>&fp=<fp>`；3. `&<端点参数>`（已编码
 * 原样拼入）；4. `&msToken=<esc>`；5. `&a_bogus=<esc(sign(q))>` 追加在最后。
 * Cookie 是整串（游客即 `ttwid=...`；登录为整串登录 cookie 整体替换，其自身含
 * ttwid，参考 callWithLogin 972）；UA 与 baseQuery 的 browser_version 必须同版。
 *
 * 隔离约束：自建 OkHttpClient（构造参数注入），禁复用 B 站/红果 client；随
 * DouyinAbogus 保持 internal。
 */
internal class DouyinClient(
    private val http: OkHttpClient,
    private val store: DouyinSessionStore,
    private val signer: DouyinAbogus
) {

    private val random = SecureRandom()

    /**
     * 游客就位：没有 ttwid 时向字节游客注册口注册并保存；msToken / verifyFp 缺则
     * 按参考实现缺省口径本地生成并保存（verifyFp 进 query，msToken 进 query）。
     */
    @Synchronized
    fun ensureAnonymous() {
        if (store.get(KEY_TTWID).isNullOrEmpty()) {
            registerTtwid()
        }
        if (store.get(KEY_MS_TOKEN).isNullOrEmpty()) {
            store.put(KEY_MS_TOKEN, randString(107, TOKEN_CHARS))
        }
        if (store.get(KEY_VERIFY_FP).isNullOrEmpty()) {
            store.put(KEY_VERIFY_FP, defaultVerifyFp())
        }
    }

    /** 保存整串登录 cookie（浏览器导出的 douyin.com cookie 原文，如 `a=1; b=2`），会话即登录。 */
    fun setLoginCookie(cookie: String) {
        store.put(KEY_LOGIN_COOKIE, cookie)
    }

    /** 清除登录态（游客令牌 ttwid / msToken / verifyFp 保留）。 */
    fun clearLogin() {
        store.put(KEY_LOGIN_COOKIE, "")
    }

    /**
     * 登录判定：登录 cookie 串里存在非空 sessionid 项（参考 write.go LoggedIn
     * 52-59 口径：逐项比对 cookie 名，值为空不算）。
     */
    fun isLoggedIn(): Boolean = cookieValue(store.get(KEY_LOGIN_COOKIE), "sessionid") != null

    /** 需登录接口的前置闸：未登录直接抛 [DouyinLoginRequiredException]，不组装不发。 */
    private fun requireLogin(path: String) {
        if (!isLoggedIn()) {
            throw DouyinLoginRequiredException(path)
        }
    }

    /** 整串 cookie（`a=1; b=2`）里首个值非空的指定项（大小写不敏感），无则 null。 */
    private fun cookieValue(raw: String?, name: String): String? {
        if (raw.isNullOrEmpty()) {
            return null
        }
        for (part in raw.split(';')) {
            val kv = part.trim()
            val idx = kv.indexOf('=')
            if (idx <= 0 || !kv.substring(0, idx).trim().equals(name, ignoreCase = true)) {
                continue
            }
            val v = kv.substring(idx + 1).trim()
            if (v.isNotEmpty()) {
                return v
            }
        }
        return null
    }

    /**
     * 推荐流一页（/aweme/v1/web/tab/feed/）。refreshIndex 从 1 起（参考实现每次 Add(1)）。
     * onRequest 在发送前收到将发出的确切请求，onResponse 在解析前收到原始响应文本
     * （均探针测试落盘用，生产调用方不传）。
     */
    fun recommendFeed(
        refreshIndex: Int,
        onRequest: ((Request) -> Unit)? = null,
        onResponse: ((String) -> Unit)? = null
    ): DouyinFeedPage {
        val req = buildFeedRequest(refreshIndex)
        onRequest?.invoke(req)
        val text = send(req, FEED_PATH)
        onResponse?.invoke(text)
        val payload = JSONObject(text)
        requireStatus(payload, FEED_PATH)
        val rows = payload.optJSONArray("aweme_list") ?: JSONArray()
        val page = parseFeedRows(rows, payload.truthy("has_more"))
        if (page.items.isEmpty()) {
            throw DouyinEmptyResultException(
                FEED_PATH,
                "aweme_list ${page.rawCount} 条均不可播" +
                    "（图文 ${page.albumSkipped} / 直播 ${page.liveSkipped} / 无地址 ${page.noPlaySkipped}）"
            )
        }
        return page
    }

    /** 单条视频详情（/aweme/v1/web/aweme/detail/）。onRequest 同 recommendFeed。 */
    fun videoDetail(awemeId: String, onRequest: ((Request) -> Unit)? = null): DouyinVideo {
        val req = buildDetailRequest(awemeId)
        onRequest?.invoke(req)
        val text = send(req, DETAIL_PATH)
        val payload = JSONObject(text)
        requireStatus(payload, DETAIL_PATH)
        val aweme = payload.optJSONObject("aweme_detail")
            ?: throw DouyinEmptyResultException(DETAIL_PATH, "aweme_detail 缺失（视频不存在）")
        return parseVideo(aweme)
            ?: throw DouyinEmptyResultException(DETAIL_PATH, "aweme_detail 无可播地址")
    }

    /**
     * 关注流一页（/aweme/v1/web/follow/feed/，参考 socialFeed client.go 2625-2656）。
     * 需登录，未登录前置抛 [DouyinLoginRequiredException] 不发包。cursor 用上页返回的
     * [DouyinFeedPage.cursor]（响应 cursor，0 起）；条目在 data[].aweme，解析复用
     * [parseFeedRows]。整页被剔除成空且有下一页时按参考空页续拉（见
     * [fetchWithEmptyRetry]），上限照 socialFeed 2652 的连续空页 <3。
     */
    fun followFeed(
        cursor: Long = 0,
        onRequest: ((Request) -> Unit)? = null,
        onResponse: ((String) -> Unit)? = null
    ): DouyinFeedPage =
        followFeed(cursor, DouyinFeedFetcher { c ->
            val req = buildRequest(
                FOLLOW_FEED_PATH,
                "cursor=$c&level=1&count=20&pull_type=0" +
                    "&aweme_ids=&room_ids=&webcast_sdk_version=170400&webcast_version_code=170400"
            )
            onRequest?.invoke(req)
            val text = send(req, FOLLOW_FEED_PATH)
            onResponse?.invoke(text)
            val payload = JSONObject(text)
            requireStatus(payload, FOLLOW_FEED_PATH)
            parseFollowFeedPage(payload)
        })

    /** 关注流续拉入口（internal，单测注入 fetcher 桩；emptyLimit=3 照 socialFeed 2652）。 */
    internal fun followFeed(cursor: Long, fetcher: DouyinFeedFetcher): DouyinFeedPage {
        requireLogin(FOLLOW_FEED_PATH)
        val page = fetchWithEmptyRetry(cursor, SOCIAL_FEED_EMPTY_LIMIT) { fetcher.fetchPage(it) }
        if (page.items.isEmpty()) {
            throw DouyinEmptyResultException(
                FOLLOW_FEED_PATH,
                "aweme 条目 ${page.rawCount} 条均不可播" +
                    "（图文 ${page.albumSkipped} / 直播 ${page.liveSkipped} / 无地址 ${page.noPlaySkipped}）"
            )
        }
        return page
    }

    /**
     * 观看历史一页（/aweme/v1/web/history/read/，参考 History client.go 2694-2710）。
     * 需登录，未登录前置抛 [DouyinLoginRequiredException] 不发包。cursor 用上页返回的
     * [DouyinFeedPage.cursor]（响应 max_cursor，0 起）。空页续拉照 History 2706：无
     * 空页计数上限，has_more=0 或游标停滞即停（见 [fetchWithEmptyRetry]）。
     */
    fun watchHistory(
        cursor: Long = 0,
        onRequest: ((Request) -> Unit)? = null,
        onResponse: ((String) -> Unit)? = null
    ): DouyinFeedPage =
        watchHistory(
            cursor,
            DouyinFeedFetcher { c ->
                val req = buildRequest(HISTORY_PATH, "max_cursor=$c&count=20")
                onRequest?.invoke(req)
                val text = send(req, HISTORY_PATH)
                onResponse?.invoke(text)
                val payload = JSONObject(text)
                requireStatus(payload, HISTORY_PATH)
                parseHistoryPage(payload)
            }
        )

    /** 观看历史续拉入口（internal，单测注入 fetcher 桩；无空页上限，照 History 2706）。 */
    internal fun watchHistory(cursor: Long, fetcher: DouyinFeedFetcher): DouyinFeedPage {
        requireLogin(HISTORY_PATH)
        val page = fetchWithEmptyRetry(cursor, Int.MAX_VALUE) { fetcher.fetchPage(it) }
        if (page.items.isEmpty()) {
            throw DouyinEmptyResultException(
                HISTORY_PATH,
                "aweme_list ${page.rawCount} 条均不可播" +
                    "（图文 ${page.albumSkipped} / 直播 ${page.liveSkipped} / 无地址 ${page.noPlaySkipped}）"
            )
        }
        return page
    }

    /**
     * 空页续拉循环（参考 pager client.go 1598-1613：空页且 more 就用响应游标续拉，
     * 有条目即返回；循环退出仍空则空页交上层）。停止判定照参考各端点：socialFeed
     * （2646-2652）连续空页计数，more = has_more!=0 且游标前进且连续空页 <3；
     * History（2705-2706）无空页计数，more = has_more!=0 且游标前进（游标停滞即停）。
     * emptyLimit 传 3 走 socialFeed 口径，传 Int.MAX_VALUE 走 History 口径。返回首个
     * 有条目的页；达到停止条件仍空则返回最后的空页（调用方据此抛 EmptyResult，统计
     * 口径保留）。
     */
    private fun fetchWithEmptyRetry(
        startCursor: Long,
        emptyLimit: Int,
        fetch: (Long) -> DouyinFeedPage
    ): DouyinFeedPage {
        var cursor = startCursor
        var empty = 0
        while (true) {
            val page = fetch(cursor)
            if (page.items.isNotEmpty()) {
                return page
            }
            empty++
            // 空页判定（参考 Cursor != cursor）：has_more 停了或游标未前进即无下一页
            if (!page.hasMore || page.cursor == cursor || empty >= emptyLimit) {
                return page
            }
            cursor = page.cursor
        }
    }

    /**
     * 评论列表一页（/aweme/v1/web/comment/list/，参考 Comments client.go 2151-2174）。
     * 楼中楼 reply 不做。cursor 用上页返回的 [DouyinCommentPage.nextCursor]（0 起）。
     */
    fun comments(
        awemeId: String,
        cursor: Long = 0,
        onRequest: ((Request) -> Unit)? = null,
        onResponse: ((String) -> Unit)? = null
    ): DouyinCommentPage {
        val req = buildRequest(
            COMMENT_PATH,
            "aweme_id=$awemeId&cursor=$cursor&count=20&item_type=0" +
                "&insert_ids=&whale_cut_token=&cut_version=1&rcFT="
        )
        onRequest?.invoke(req)
        val text = send(req, COMMENT_PATH)
        onResponse?.invoke(text)
        val payload = JSONObject(text)
        requireStatus(payload, COMMENT_PATH)
        return parseCommentRows(payload, cursor)
    }

    /**
     * 当前登录用户（/aweme/v1/web/user/profile/self/，参考 Self client.go 1955-1968）。
     * 需登录：未登录前置抛 [DouyinLoginRequiredException] 不发包；响应 user.sec_uid
     * 为空视为登录失效同抛（参考 1964-1966 的 ErrNeedLogin 口径）。
     */
    /** selfProfile 的注入桩：单测替换登录态校验路径（不联网）；生产恒 null，行为不变。 */
    var selfProfileStub: (() -> DouyinProfile)? = null

    fun selfProfile(onRequest: ((Request) -> Unit)? = null): DouyinProfile {
        selfProfileStub?.let { return it() }
        requireLogin(SELF_PATH)
        val req = buildRequest(SELF_PATH, "")
        onRequest?.invoke(req)
        val text = send(req, SELF_PATH)
        val payload = JSONObject(text)
        requireStatus(payload, SELF_PATH)
        val profile = parseProfile(payload.optJSONObject("user"))
        if (profile.secUid.isEmpty()) {
            throw DouyinLoginRequiredException(SELF_PATH)
        }
        return profile
    }

    // ---- 请求组装（不发）；internal 供探针测试 dry-run 落盘核对 ----

    /** 推荐流请求：参数顺序与参考实现 Feed() 的 Sprintf 逐字一致（含空的 globalwid）。 */
    internal fun buildFeedRequest(refreshIndex: Int): Request =
        buildRequest(
            FEED_PATH,
            "count=10&refresh_index=$refreshIndex&video_type_select=1" +
                "&aweme_pc_rec_raw_data=%7B%7D&globalwid=&pull_type=0"
        )

    /** 详情请求：参考实现不转义 aweme_id（纯数字 id）。 */
    internal fun buildDetailRequest(awemeId: String): Request =
        buildRequest(DETAIL_PATH, "aweme_id=$awemeId")

    /**
     * 统一 GET 入口：拼 URL（见类注释的固定顺序）与头集，不发送。extra 必须是已编码好的
     * 端点参数原样串。签名的 q 与发送的 query 逐字节一致：q 的字符集只有 unreserved 与
     * %7B/%7D（OkHttp 规范化后不变），a_bogus 自身的 %2F/%3D 不参与签名。
     */
    private fun buildRequest(path: String, extra: String): Request {
        val ttwid = store.get(KEY_TTWID)?.takeIf { it.isNotEmpty() }
            ?: throw IllegalStateException("缺 ttwid：先调用 ensureAnonymous()")
        val fp = store.get(KEY_VERIFY_FP)?.takeIf { it.isNotEmpty() }
            ?: defaultVerifyFp().also { store.put(KEY_VERIFY_FP, it) }
        val ms = store.get(KEY_MS_TOKEN)?.takeIf { it.isNotEmpty() }
            ?: randString(107, TOKEN_CHARS).also { store.put(KEY_MS_TOKEN, it) }
        var q = BASE_QUERY +
            "&verifyFp=" + queryEscape(fp) +
            "&fp=" + queryEscape(fp)
        if (extra.isNotEmpty()) {
            q += "&" + extra
        }
        q += "&msToken=" + queryEscape(ms)
        // a_bogus 盖 a_bogus 之前的整串 query（GET body 空），追加在最后
        q += "&a_bogus=" + queryEscape(signer.sign(q, ""))
        val b = Request.Builder()
            .url("https://www.douyin.com$path?$q")
            .header("User-Agent", USER_AGENT)
            .header("Referer", "https://www.douyin.com/")
            .header("Cookie", "ttwid=$ttwid")
        // 登录态：Cookie 是登录 cookie 整串替换（参考 callWithLogin client.go 972 的
        // req.Header.Set("Cookie", l.cookie)，整串本身已含 ttwid）；串内含 UIFID 时
        // 加 uifid 与 x-tt-argus 头（972-980，网关校验用）
        val loginCookie = store.get(KEY_LOGIN_COOKIE).orEmpty()
        if (isLoggedIn()) {
            b.header("Cookie", loginCookie.trim())
            cookieValue(loginCookie, "UIFID")?.let { uifid ->
                b.header("uifid", uifid)
                b.header("x-tt-argus", "1")
            }
        }
        return b.get().build()
    }

    /**
     * 发送并校验：无风控头（对非 200 同样检查）→ HTTP 200 → 非空体，返回响应文本。
     * 非 200 也读响应头与响应体，把状态码、风控头有无、头摘要、体前 2KB 一并放进
     * [DouyinHttpException] 再抛（明确失败，不兜底）。
     */
    private fun send(req: Request, path: String): String {
        http.newCall(req).execute().use { resp ->
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            // 风控判定响应头（参考实现同款判定，命中即 ErrVerify）；非 200 同样生效
            val risk = !resp.header(RISK_HEADER).isNullOrEmpty()
            if (risk) {
                throw DouyinVerifyException(path)
            }
            if (resp.code != 200) {
                throw DouyinHttpException(
                    path, resp.code, risk, headersSummary(resp), bodySnippet(bytes),
                    "抖音 $path HTTP ${resp.code}（取证字段见异常的 headersSummary/bodySnippet）"
                )
            }
            val text = String(bytes, Charsets.UTF_8)
            if (text.isEmpty()) {
                throw DouyinHttpException(
                    path, 200, risk, headersSummary(resp), bodySnippet(bytes),
                    "抖音 $path 空响应（签名或登录态被拒）"
                )
            }
            return text
        }
    }

    /** 响应头摘要：全部头 name: value 逐行，截断到 2KB（异常取证用）。 */
    private fun headersSummary(resp: okhttp3.Response): String = buildString {
        for (i in 0 until resp.headers.size) {
            append(resp.headers.name(i)).append(": ").append(resp.headers.value(i)).append('\n')
        }
    }.take(2048)

    /** 取证体：前 2KB 字节按 UTF-8 解码（可能截断在多字节字符中间，仅取证用）。 */
    private fun bodySnippet(bytes: ByteArray): String =
        String(bytes.copyOf(minOf(2048, bytes.size)), Charsets.UTF_8)

    /** ttwid 游客注册：请求体/响应取 Cookie 口径照抄参考实现 registerAnonymous。 */
    private fun registerTtwid() {
        val body = """{"region":"cn","aid":1768,"needFid":false,"service":"www.ixigua.com",""" +
            """"migrate_info":{"ticket":"","source":"node"},"cbUrlProtocol":"https","union":true}"""
        val req = Request.Builder()
            .url(TTWID_REGISTER)
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            if (resp.code != 200) {
                throw DouyinHttpException(
                    "/ttwid/union/register/", resp.code, false, headersSummary(resp), bodySnippet(bytes),
                    "ttwid 注册 HTTP ${resp.code}（取证字段见异常的 headersSummary/bodySnippet）"
                )
            }
            for (raw in resp.headers("set-cookie")) {
                val pair = raw.substringBefore(';')
                val name = pair.substringBefore('=').trim()
                if (name == KEY_TTWID) {
                    store.put(KEY_TTWID, pair.substringAfter('='))
                    return
                }
            }
            throw DouyinEmptyResultException("/ttwid/union/register/", "响应未含 ttwid Cookie")
        }
    }

    /** 参考实现缺省 verifyFp：verify_<毫秒36进制>_<8>_<4>_<4>_<4>_<12>（alnum）。 */
    private fun defaultVerifyFp(): String =
        "verify_" + java.lang.Long.toString(System.currentTimeMillis(), 36) +
            "_" + randString(8, ALNUM) + "_" + randString(4, ALNUM) + "_" +
            randString(4, ALNUM) + "_" + randString(4, ALNUM) + "_" + randString(12, ALNUM)

    /** status_code 非 0 即抛（缺失视为 0，对照参考实现 Go 零值口径）。 */
    private fun requireStatus(payload: JSONObject, path: String) {
        val code = payload.optInt("status_code", 0)
        if (code != 0) {
            throw DouyinStatusException(path, code)
        }
    }

    /**
     * aweme_list 行 → 页（条目 + 剔除统计），internal 供单测。过滤口径对照参考实现：
     * 图文（images 有非空照片，参考 album client.go 1381 起）与直播（cell_room 在场）
     * 不进推荐流（参考 TV 层 shortCards mode_douyin.go 635-645）；选不出播放地址剔除
     * （参考 videos client.go 1367-1369 的 play == ""）；广告只打标不丢（1353 的 Ad）。
     */
    internal fun parseFeedRows(rows: JSONArray, hasMore: Boolean): DouyinFeedPage {
        var album = 0
        var live = 0
        var noPlay = 0
        val items = ArrayList<DouyinVideo>(rows.length())
        for (i in 0 until rows.length()) {
            val aweme = rows.optJSONObject(i)
            if (aweme == null) {
                noPlay++
            } else if (isAlbum(aweme)) {
                album++
            } else if (aweme.has("cell_room") && !aweme.isNull("cell_room")) {
                live++
            } else {
                val v = parseVideo(aweme)
                if (v == null) {
                    noPlay++
                } else {
                    items.add(v)
                }
            }
        }
        return DouyinFeedPage(items, hasMore, rows.length(), album, live, noPlay)
    }

    /**
     * 关注流响应 → 页：data[].aweme 收集成行数组（参考 socialFeed 2640-2645：aweme
     * 缺失的条目跳过）后走 [parseFeedRows]，cursor 取响应 cursor。internal 供单测。
     */
    internal fun parseFollowFeedPage(payload: JSONObject): DouyinFeedPage {
        val data = payload.optJSONArray("data") ?: JSONArray()
        val rows = JSONArray()
        for (i in 0 until data.length()) {
            val aweme = data.optJSONObject(i)?.optJSONObject("aweme") ?: continue
            rows.put(aweme)
        }
        return parseFeedRows(rows, payload.optInt("has_more", 0) != 0)
            .copy(cursor = payload.optLong("cursor", 0L))
    }

    /** 观看历史响应 → 页：aweme_list 走 [parseFeedRows]，cursor 取响应 max_cursor。internal 供单测。 */
    internal fun parseHistoryPage(payload: JSONObject): DouyinFeedPage {
        val rows = payload.optJSONArray("aweme_list") ?: JSONArray()
        return parseFeedRows(rows, payload.optInt("has_more", 0) != 0)
            .copy(cursor = payload.optLong("max_cursor", 0L))
    }

    /**
     * 评论响应 → 页（参考 comment() 2078-2081 的最小字段口径）：user.avatar_thumb 的
     * url_list 首个地址为头像；cid 空的坏行跳过（Go 零值口径下会成空条目，无意义）。
     * has_more 判定照参考 2170：非 0 且 cursor 较请求游标前进才算有下一页。
     * internal 供单测。
     */
    internal fun parseCommentRows(payload: JSONObject, requestCursor: Long): DouyinCommentPage {
        val list = payload.optJSONArray("comments") ?: JSONArray()
        val items = ArrayList<DouyinComment>(list.length())
        for (i in 0 until list.length()) {
            val c = list.optJSONObject(i) ?: continue
            val cid = c.optString("cid")
            if (cid.isEmpty()) {
                continue
            }
            val user = c.optJSONObject("user")
            items.add(
                DouyinComment(
                    commentId = cid,
                    text = c.optString("text"),
                    authorId = user?.optString("sec_uid").orEmpty(),
                    authorName = user?.optString("nickname").orEmpty(),
                    avatar = firstUrl(user?.optJSONObject("avatar_thumb")),
                    likes = c.optLong("digg_count", 0L),
                    createTimeSec = c.optLong("create_time", 0L),
                    ipLabel = c.optString("ip_label")
                )
            )
        }
        val next = payload.optLong("cursor", 0L)
        val hasMore = payload.optInt("has_more", 0) != 0 && next > requestCursor
        return DouyinCommentPage(items, next, hasMore)
    }

    /** profile 节点 → DouyinProfile（参考 profile struct 1853-1872 与 user() 1874-1881），internal 供单测。 */
    internal fun parseProfile(user: JSONObject?): DouyinProfile {
        if (user == null) {
            return DouyinProfile("", "", "", "", "", "", 0L, 0L, 0L, 0L)
        }
        // handle 口径照参考 user() 1875-1878：unique_id 缺时回落 short_id
        return DouyinProfile(
            secUid = user.optString("sec_uid"),
            nickname = user.optString("nickname"),
            signature = user.optString("signature"),
            avatar = firstUrl(user.optJSONObject("avatar_thumb")),
            uniqueId = user.optString("unique_id").ifEmpty { user.optString("short_id") },
            uid = user.optString("uid"),
            followingCount = user.optLong("following_count", 0L),
            followerCount = user.optLong("follower_count", 0L),
            awemeCount = user.optLong("aweme_count", 0L),
            totalFavorited = user.optLong("total_favorited", 0L)
        )
    }

    /** aweme 节点 → DouyinVideo；无 aweme_id 或选不出可播地址（含 aweme/v1/play）返回 null。 */
    internal fun parseVideo(aweme: JSONObject?): DouyinVideo? {
        aweme ?: return null
        val video = aweme.optJSONObject("video") ?: return null
        val id = aweme.optString("aweme_id")
        if (id.isEmpty()) {
            return null
        }
        // 候选集合：play_addr 先、bit_rate 后，去重保序（参考实现 addr.find 口径）
        val urls = LinkedHashSet<String>()
        collectPlayUrls(video.optJSONObject("play_addr"), urls)
        val gears = video.optJSONArray("bit_rate") ?: JSONArray()
        for (i in 0 until gears.length()) {
            collectPlayUrls(gears.optJSONObject(i)?.optJSONObject("play_addr"), urls)
        }
        // 首选对齐参考 playURL（client.go 1080-1139）；选不出即整条剔除（videos 1367-1369）
        val first = pickPlayUrl(video) ?: return null
        // 首选挪到最前，其余候选保序在后
        val ordered = listOf(first) + urls.filter { it != first }
        val author = aweme.optJSONObject("author")
        val stats = aweme.optJSONObject("statistics")
        return DouyinVideo(
            awemeId = id,
            desc = aweme.optString("desc"),
            authorId = author?.optString("sec_uid").orEmpty(),
            authorName = author?.optString("nickname").orEmpty(),
            coverUrl = firstUrl(video.optJSONObject("cover")),
            durationMs = video.optLong("duration", 0L),
            likeCount = stats?.optLong("digg_count", 0L) ?: 0L,
            commentCount = stats?.optLong("comment_count", 0L) ?: 0L,
            playUrls = ordered,
            gears = parseGears(video),
            isAd = aweme.optBoolean("is_ads", false)
        )
    }

    /** 图文判定：images 数组存在且有 url_list 非空的照片（参考 album client.go 1381 起：photos 全空不算）。 */
    private fun isAlbum(aweme: JSONObject): Boolean {
        val images = aweme.optJSONArray("images") ?: return false
        for (i in 0 until images.length()) {
            val list = images.optJSONObject(i)?.optJSONArray("url_list") ?: continue
            for (j in 0 until list.length()) {
                if (list.optString(j).isNotEmpty()) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * 播放地址选优，对照参考实现 playURL（client.go 1080-1139，hevc=false 口径）：
     * 1) dash 档（纯画面无声）与不含 `aweme/v1/play` 的档跳过；2) 分辨率不达 540p
     * （matchQualityClass 同文件 1064-1072 无匹配）跳过；3) H265 档跳过（需硬解确认，
     * 首版不取）；4) gear_name 以 adapt 开头的自适应档跳过；5) 其余 H.264 档按
     * data_size 最小者为首选（首个合格档无条件占位，之后 size>0 且更小才替换，
     * 同文件 1116-1117）；6) 无合格档回落 video.play_addr（1128-1130），回落后仍无
     * `aweme/v1/play` 地址则返回 null（参考 videos 1367-1369 整条剔除）。
     */
    private fun pickPlayUrl(video: JSONObject): String? {
        val gears = video.optJSONArray("bit_rate") ?: JSONArray()
        var best: JSONObject? = null
        var bestSize = 0L
        for (i in 0 until gears.length()) {
            val g = gears.optJSONObject(i) ?: continue
            val addr = g.optJSONObject("play_addr")
            if (g.optString("format") == "dash" || findPlayUrl(addr) == null) {
                continue
            }
            if (qualityClass(addr?.optInt("width", 0) ?: 0, addr?.optInt("height", 0) ?: 0) == null) {
                continue
            }
            if (g.optInt("is_h265", 0) != 0 || g.optString("gear_name").startsWith("adapt")) {
                continue
            }
            val size = addr?.optLong("data_size", 0L) ?: 0L
            if (bestSize == 0L || (size > 0L && size < bestSize)) {
                best = addr
                bestSize = size
            }
        }
        if (best == null) {
            best = video.optJSONObject("play_addr")
        }
        return findPlayUrl(best)
    }

    /** 参考 matchQualityClass（client.go 1064-1072）：按短边/长边匹配清晰度档名，低于 540p 返回 null。 */
    internal fun qualityClass(w: Int, h: Int): String? {
        val shortSide = minOf(w, h)
        val longSide = maxOf(w, h)
        // 判定顺序与阈值即参考 qualityClasses（client.go 1056-1062），不容改动
        if (shortSide >= 2000 || longSide >= 3840) return "4K"
        if (shortSide >= 1400 || longSide >= 2560) return "2K"
        if (shortSide >= 1080) return "1080P"
        if (shortSide >= 720) return "720P"
        if (shortSide >= 540) return "540P"
        return null
    }

    /** addr.url_list 里首个含 `aweme/v1/play` 的地址（参考 playURL 的 find 1086-1093），无则 null。 */
    private fun findPlayUrl(addr: JSONObject?): String? {
        val list = addr?.optJSONArray("url_list") ?: return null
        for (i in 0 until list.length()) {
            val u = list.optString(i)
            if (u.contains(PLAY_MARK)) {
                return u
            }
        }
        return null
    }

    /** bit_rate → 档位清单（含 dash / H265 档），label 不达 540p 为空串。 */
    private fun parseGears(video: JSONObject): List<DouyinGear> {
        val gears = video.optJSONArray("bit_rate") ?: return emptyList()
        val out = ArrayList<DouyinGear>(gears.length())
        for (i in 0 until gears.length()) {
            val g = gears.optJSONObject(i) ?: continue
            val addr = g.optJSONObject("play_addr")
            out.add(
                DouyinGear(
                    label = qualityClass(addr?.optInt("width", 0) ?: 0, addr?.optInt("height", 0) ?: 0).orEmpty(),
                    sizeBytes = addr?.optLong("data_size", 0L) ?: 0L,
                    h265 = g.optInt("is_h265", 0) != 0,
                    dash = g.optString("format") == "dash",
                    url = findPlayUrl(addr).orEmpty()
                )
            )
        }
        return out
    }

    /** url_list 里含 aweme/v1/play 的地址并入 urls（参考实现 addr.find 口径）。 */
    private fun collectPlayUrls(addr: JSONObject?, urls: LinkedHashSet<String>) {
        val list = addr?.optJSONArray("url_list") ?: return
        for (i in 0 until list.length()) {
            val u = list.optString(i)
            if (u.contains(PLAY_MARK)) {
                urls.add(u)
            }
        }
    }

    /** addr.url_list 首个非空地址（参考实现 addr.first 口径）。 */
    private fun firstUrl(addr: JSONObject?): String {
        val list = addr?.optJSONArray("url_list") ?: return ""
        for (i in 0 until list.length()) {
            val u = list.optString(i)
            if (u.isNotEmpty()) {
                return u
            }
        }
        return ""
    }

    /** has_more 双形态容错：1/0 数字与 true/false。 */
    private fun JSONObject.truthy(key: String): Boolean = when (val v = opt(key)) {
        is Boolean -> v
        is Number -> v.toDouble() != 0.0
        is String -> v == "true" || v == "1"
        else -> false
    }

    private fun randString(n: Int, set: String): String {
        val sb = StringBuilder(n)
        repeat(n) { sb.append(set[random.nextInt(set.length)]) }
        return sb.toString()
    }

    /** Go url.QueryEscape 等价：非 [A-Za-z0-9-_.~] 转 %XX（大写），空格转 +。 */
    private fun queryEscape(s: String): String {
        val out = StringBuilder(s.length)
        for (b in s.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            when (c) {
                in '0'.code..'9'.code, in 'A'.code..'Z'.code, in 'a'.code..'z'.code,
                '-'.code, '_'.code, '.'.code, '~'.code -> out.append(c.toChar())
                ' '.code -> out.append('+')
                else -> out.append('%')
                    .append(HEX[c shr 4]).append(HEX[c and 0xF])
            }
        }
        return out.toString()
    }

    companion object {
        /** 与 baseQuery 的 browser_version 必须同版的 UA（签名携带 UA）。 */
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/130.0.0.0 Safari/537.36"

        const val KEY_TTWID = "ttwid"
        const val KEY_MS_TOKEN = "msToken"
        const val KEY_VERIFY_FP = "verifyFp"

        /** 整串登录 cookie（浏览器导出的 douyin.com cookie 原文），空/缺即游客态。 */
        const val KEY_LOGIN_COOKIE = "loginCookie"

        /** 假浏览器固定参数（参考实现 baseQuery 原文，顺序敏感）。 */
        private const val BASE_QUERY =
            "device_platform=webapp&aid=6383&channel=channel_pc_web&pc_client_type=1" +
                "&version_code=190500&version_name=19.5.0&cookie_enabled=true" +
                "&screen_width=1920&screen_height=1080&browser_language=zh-CN" +
                "&browser_platform=Win32&browser_name=Chrome&browser_version=130.0.0.0" +
                "&browser_online=true&engine_name=Blink&engine_version=130.0.0.0" +
                "&os_name=Windows&os_version=10&cpu_core_num=8&device_memory=8&platform=PC"

        private const val FEED_PATH = "/aweme/v1/web/tab/feed/"
        private const val DETAIL_PATH = "/aweme/v1/web/aweme/detail/"
        private const val FOLLOW_FEED_PATH = "/aweme/v1/web/follow/feed/"
        private const val HISTORY_PATH = "/aweme/v1/web/history/read/"
        private const val COMMENT_PATH = "/aweme/v1/web/comment/list/"
        private const val SELF_PATH = "/aweme/v1/web/user/profile/self/"

        /** 关注流空页续拉上限（参考 socialFeed client.go 2652 的连续空页 <3）。 */
        private const val SOCIAL_FEED_EMPTY_LIMIT = 3
        private const val TTWID_REGISTER = "https://ttwid.bytedance.com/ttwid/union/register/"
        private const val PLAY_MARK = "aweme/v1/play"
        private const val RISK_HEADER = "X-Vc-Bdturing-Parameters"
        private const val HEX = "0123456789ABCDEF"

        private const val ALNUM =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        private const val TOKEN_CHARS = ALNUM + "-_"
    }
}
