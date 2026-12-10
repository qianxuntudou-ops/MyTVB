package com.mytvb.feature.douyin.net

import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 播放地址选优与 feed 条目过滤的纯 JVM 单测（不联网；org.json 用真库，
 * app/build.gradle.kts 的 testImplementation "org.json:json"）。断言口径以参考
 * 实现 margbug01/MyDouyin 为准：
 *  - 选优 playURL：internal/dy/client.go 1080-1139（dash / 无 aweme/v1/play 档跳过
 *    1105，adapt 前缀跳过 1113-1115，Size 最小者占位 1116-1117，无合格档回落 top
 *    1128-1130，play == "" 整条剔除 internal/dy/client.go 1367-1369）；
 *  - 分辨率档 matchQualityClass：client.go 1064-1072（阈值表 1056-1062，短边不达
 *    540p 无匹配即跳过）；
 *  - 条目过滤：videos client.go 1340-1376（图文判定 album 1381 起：images 有非空
 *    照片；直播 cell_room）+ TV 层 shortCards internal/core/mode_douyin.go 635-645
 *    （图文/直播不进推荐流）；
 *  - 关注流 / 观看历史 / 评论列表解析与登录态口径（socialFeed 2625-2656、History
 *    2694-2710、Comments 2151-2174、LoggedIn write.go 52-59、callWithLogin 972-980），
 *    以及关注流空页续拉（pager 1598-1613：socialFeed 2646-2652 空页上限 3，注入
 *    DouyinFeedFetcher 桩不发包）。
 */
class DouyinClientParseTest {

    /** 被测方法均在 client 实例上；构造参数不参与解析路径，不发任何请求。 */
    private fun client(store: DouyinSessionStore = InMemoryDouyinSessionStore()): DouyinClient =
        DouyinClient(OkHttpClient(), store, DouyinAbogus(DouyinClient.USER_AGENT))

    // ---- 构造辅助：play_addr 与 aweme 的最小 JSON 形状（字段名对照参考 addr struct 1042-1047） ----

    private fun playAddr(url: String, w: Int, h: Int, size: Long): JSONObject = JSONObject()
        .put("url_list", JSONArray().put(url))
        .put("width", w)
        .put("height", h)
        .put("data_size", size)

    private fun gear(name: String, h265: Boolean, format: String, addr: JSONObject): JSONObject = JSONObject()
        .put("gear_name", name)
        .put("is_h265", if (h265) 1 else 0)
        .put("format", format)
        .put("play_addr", addr)

    private fun aweme(id: String, top: JSONObject, gears: JSONArray? = null): JSONObject {
        val video = JSONObject().put("play_addr", top)
        if (gears != null) {
            video.put("bit_rate", gears)
        }
        return JSONObject().put("aweme_id", id).put("video", video)
    }

    private fun feedPage(vararg rows: Any?): DouyinFeedPage =
        client().parseFeedRows(JSONArray().apply { for (r in rows) put(r ?: JSONObject.NULL) }, false)

    // ---- 选优：混合档位，首选是 H.264 非 adapt 非 dash 里 Size 最小者 ----

    @Test
    fun h264SmallestNonDashNonAdaptWins() {
        val gears = JSONArray()
            .put(gear("adapt_540", false, "mp4", playAddr(BASE + "?adapt", 540, 960, 1_000_000L))) // adapt 跳过
            .put(gear("dash_1080", false, "dash", playAddr(BASE + "?dash", 1080, 1920, 2_000_000L))) // dash 跳过
            .put(gear("hevc_1080", true, "mp4", playAddr(BASE + "?h265", 1080, 1920, 3_000_000L))) // H265 跳过
            .put(gear("1080p_0", false, "mp4", playAddr(BASE + "?big", 1080, 1920, 5_000_000L))) // 合格
            .put(gear("720p_0", false, "mp4", playAddr(BASE + "?small", 720, 1280, 4_000_000L))) // 合格且最小
            .put(gear("360p_0", false, "mp4", playAddr("https://v.example.com/low", 480, 854, 100L))) // 不达 540p 跳过
        val v = client().parseVideo(aweme("v1", playAddr(BASE + "?top", 1080, 1920, 9_000_000L), gears))!!

        // 首选在最前，其余候选保持 play_addr → bit_rate 的收集顺序去重（无 mark 的 360p 不进候选）
        assertEquals(
            listOf("?small", "?top", "?adapt", "?dash", "?h265", "?big"),
            v.playUrls.map { it.substringAfterLast('/') }
        )
        // 档位清单含全部 6 档（含 dash / H265 / 低清），label 按 matchQualityClass
        assertEquals(6, v.gears.size)
        assertEquals(listOf("540P", "1080P", "1080P", "1080P", "720P", ""), v.gears.map { it.label })
        assertEquals(listOf(false, true, false, false, false, false), v.gears.map { it.dash })
        assertEquals(listOf(false, false, true, false, false, false), v.gears.map { it.h265 })
        assertEquals(100L, v.gears[5].sizeBytes)
        assertEquals("", v.gears[5].url)
    }

    @Test
    fun allDashGearsFallBackToPlayAddr() {
        val gears = JSONArray()
            .put(gear("dash_1080", false, "dash", playAddr(BASE + "?d1", 1080, 1920, 2_000_000L)))
            .put(gear("dash_720", false, "dash", playAddr(BASE + "?d2", 720, 1280, 1_000_000L)))
        val v = client().parseVideo(aweme("v1", playAddr(BASE + "?top", 1080, 1920, 9_000_000L), gears))!!

        // 参考实现 playURL 1128-1130：无合格档回落 top（video.play_addr）
        assertEquals(BASE + "?top", v.playUrls[0])
        assertTrue(v.gears.all { it.dash })
    }

    @Test
    fun onlyAdaptGearsFallBackToPlayAddr() {
        val gears = JSONArray()
            .put(gear("adapt_540", false, "mp4", playAddr(BASE + "?adapt", 540, 960, 1_000_000L)))
        val v = client().parseVideo(aweme("v1", playAddr(BASE + "?top", 1080, 1920, 9_000_000L), gears))!!

        // 参考实现 playURL 1113-1115：adapt 档不参与 best，回落 top（即使 adapt 更小）
        assertEquals(BASE + "?top", v.playUrls[0])
    }

    @Test
    fun below540GearSkippedInPick() {
        val gears = JSONArray()
            .put(gear("360p_0", false, "mp4", playAddr(BASE + "?low", 480, 854, 100L))) // 最小但不达 540p
            .put(gear("720p_0", false, "mp4", playAddr(BASE + "?s720", 720, 1280, 4_000_000L)))
        val v = client().parseVideo(aweme("v1", playAddr(BASE + "?top", 1080, 1920, 9_000_000L), gears))!!

        // 参考实现 matchQualityClass 1064-1072：480p 无匹配档，不参与 best
        assertEquals(BASE + "?s720", v.playUrls[0])
        assertEquals("", v.gears[0].label)
        assertEquals(BASE + "?low", v.gears[0].url)
    }

    // ---- feed 过滤：图文 / 直播 / 无可用地址剔除并计数（参考 shortCards + videos 口径） ----

    @Test
    fun albumLiveAndNoPlayRowsSkippedWithCounts() {
        val album = JSONObject()
            .put("aweme_id", "a1")
            .put("images", JSONArray().put(JSONObject().put("url_list", JSONArray().put("https://p.douyin.com/x.jpeg"))))
        val live = JSONObject()
            .put("aweme_id", "l1")
            .put("cell_room", JSONObject().put("rawdata", JSONObject()))
        val noAddr = aweme("n1", playAddr("https://v.example.com/noMark", 1080, 1920, 1L)) // 无 aweme/v1/play
        val ok = aweme("v1", playAddr(BASE + "?top", 1080, 1920, 9_000_000L))

        val page = feedPage(ok, album, live, noAddr, JSONObject.NULL)

        assertEquals(listOf("v1"), page.items.map { it.awemeId })
        assertEquals(5, page.rawCount)
        assertEquals(1, page.albumSkipped)
        assertEquals(1, page.liveSkipped)
        // 无地址条目 + 非对象坏行都计入无可用地址
        assertEquals(2, page.noPlaySkipped)
    }

    @Test
    fun albumNeedsNonEmptyPhotoUrl() {
        // 参考 album（client.go 1381 起）：photos 全空不算图文，照视频路径走（此处无地址 → 剔除）
        val emptyPhotos = JSONObject()
            .put("aweme_id", "e1")
            .put("images", JSONArray().put(JSONObject().put("url_list", JSONArray())))
        val album = JSONObject()
            .put("aweme_id", "a1")
            .put("images", JSONArray().put(JSONObject().put("url_list", JSONArray().put("https://p.douyin.com/x.jpeg"))))

        val page = feedPage(emptyPhotos, album)

        assertEquals(0, page.items.size)
        assertEquals(1, page.albumSkipped)
        assertEquals(1, page.noPlaySkipped)
    }

    // ---- 关注流 / 观看历史 / 评论列表解析（字段名对照参考实现各端点响应 struct） ----

    @Test
    fun followFeedPageCollectsDataAweme() {
        // 参考 socialFeed client.go 2629-2645：条目在 data[].aweme，aweme 缺失的跳过
        val payload = JSONObject()
            .put("has_more", 1)
            .put("cursor", 456L)
            .put(
                "data",
                JSONArray()
                    .put(JSONObject().put("aweme", aweme("f1", playAddr(BASE + "?top", 1080, 1920, 9_000_000L))))
                    .put(JSONObject()) // 无 aweme 的条目
                    .put(JSONObject().put("aweme", JSONObject.NULL)) // aweme 为 null
            )
        val page = client().parseFollowFeedPage(payload)

        assertEquals(listOf("f1"), page.items.map { it.awemeId })
        assertEquals(456L, page.cursor)
        assertTrue(page.hasMore)
    }

    @Test
    fun historyPageParsesAwemeListAndMaxCursor() {
        // 参考 History client.go 2695-2706：aweme_list + max_cursor，has_more 数字口径
        val album = JSONObject()
            .put("aweme_id", "a1")
            .put("images", JSONArray().put(JSONObject().put("url_list", JSONArray().put("https://p.douyin.com/x.jpeg"))))
        val payload = JSONObject()
            .put("has_more", 1)
            .put("max_cursor", 789L)
            .put(
                "aweme_list",
                JSONArray().put(aweme("h1", playAddr(BASE + "?top", 1080, 1920, 9_000_000L))).put(album)
            )
        val page = client().parseHistoryPage(payload)

        assertEquals(listOf("h1"), page.items.map { it.awemeId })
        assertEquals(789L, page.cursor)
        assertEquals(1, page.albumSkipped)
        assertTrue(page.hasMore)
    }

    @Test
    fun commentRowsParseWithCursorAndHasMore() {
        val page = client().parseCommentRows(
            commentPayload(
                comment("c1", "好耶", "阿明", 12L, 1_700_000_000L, "广东"),
                comment("c2", "赞", "小红", 0L, 1_700_000_100L, "北京"),
                cursor = 120L, hasMore = 1
            ),
            0L
        )

        assertEquals(listOf("c1", "c2"), page.items.map { it.commentId })
        assertEquals(listOf("阿明", "小红"), page.items.map { it.authorName })
        assertEquals(listOf("sec_c1", "sec_c2"), page.items.map { it.authorId })
        assertEquals(listOf(12L, 0L), page.items.map { it.likes })
        assertEquals(listOf(1_700_000_000L, 1_700_000_100L), page.items.map { it.createTimeSec })
        assertEquals(listOf("广东", "北京"), page.items.map { it.ipLabel })
        assertEquals(listOf("https://p.douyin.com/c1.jpeg", "https://p.douyin.com/c2.jpeg"), page.items.map { it.avatar })
        assertEquals(120L, page.nextCursor)
        assertTrue(page.hasMore)
    }

    @Test
    fun commentHasMoreNeedsCursorAdvance() {
        // 参考 Comments client.go 2170：has_more != 0 但 cursor 未前进 → 没有下一页
        val stuck = client().parseCommentRows(commentPayload(cursor = 0L, hasMore = 1), 0L)
        assertTrue(!stuck.hasMore)
        val ended = client().parseCommentRows(commentPayload(cursor = 120L, hasMore = 0), 0L)
        assertTrue(!ended.hasMore)
        // cid 空的坏行跳过（Go 零值口径会成空条目）
        val bad = client().parseCommentRows(
            commentPayload(comment("", "坏行", "人", 1L, 2L, "上海"), cursor = 5L, hasMore = 0), 0L
        )
        assertEquals(0, bad.items.size)
    }

    // ---- 关注流空页续拉（参考 pager client.go 1598-1613；注入 DouyinFeedFetcher 桩，不发包） ----

    @Test
    fun followFeedRetriesEmptyPageThenSucceeds() {
        // 第一页空且 has_more=1 游标前进 → 用响应游标续拉；第二页有数据即返回
        val c = client().apply { setLoginCookie("sessionid=s") }
        val calls = ArrayList<Long>()
        val page = c.followFeed(0, DouyinFeedFetcher { cursor ->
            calls.add(cursor)
            c.parseFollowFeedPage(
                if (calls.size == 1) {
                    JSONObject().put("has_more", 1).put("cursor", 100L).put("data", JSONArray())
                } else {
                    JSONObject().put("has_more", 0).put("cursor", 200L)
                        .put(
                            "data",
                            JSONArray().put(
                                JSONObject().put("aweme", aweme("f2", playAddr(BASE + "?top", 1080, 1920, 9_000_000L)))
                            )
                        )
                }
            )
        })

        assertEquals(listOf(0L, 100L), calls) // 桩被调用两次，第二次用响应游标
        assertEquals(listOf("f2"), page.items.map { it.awemeId })
        assertEquals(200L, page.cursor)
    }

    @Test
    fun followFeedThrowsAfterThreeEmptyPages() {
        // socialFeed 空页上限（client.go 2652 的 empty<3）：连续 3 个空页（游标恒前进）
        // 后停，抛 DouyinEmptyResultException 而不是无限拉
        val c = client().apply { setLoginCookie("sessionid=s") }
        val calls = ArrayList<Long>()
        try {
            c.followFeed(0, DouyinFeedFetcher { cursor ->
                calls.add(cursor)
                c.parseFollowFeedPage(
                    JSONObject().put("has_more", 1).put("cursor", cursor + 100L).put("data", JSONArray())
                )
            })
            fail("连续空页达上限应当抛 DouyinEmptyResultException，却正常返回")
        } catch (e: DouyinEmptyResultException) {
            assertEquals(listOf(0L, 100L, 200L), calls)
        }
    }

    // ---- 登录态：isLoggedIn 口径（write.go LoggedIn 52-59）与登录后请求头 ----

    @Test
    fun isLoggedInFollowsSessionidOnly() {
        val c = client()
        assertTrue(!c.isLoggedIn())
        c.setLoginCookie("ttwid=X; other=y") // 无 sessionid
        assertTrue(!c.isLoggedIn())
        c.setLoginCookie("sessionid=") // 值空不算（参考 LoggedIn：ck.Value != ""）
        assertTrue(!c.isLoggedIn())
        c.setLoginCookie("ttwid=X; sessionid=abc; other=y")
        assertTrue(c.isLoggedIn())
        c.clearLogin()
        assertTrue(!c.isLoggedIn())
    }

    @Test
    fun loginRequiredBeforeAnyPacket() {
        // 未登录调需登录接口：前置闸抛出，请求根本不组装不发送（不发任何包）
        val c = client()
        assertLoginRequired { c.followFeed(0) }
        assertLoginRequired { c.watchHistory(0) }
        assertLoginRequired { c.selfProfile() }
    }

    private fun assertLoginRequired(call: () -> Any?) {
        try {
            call()
            fail("未登录应当抛 DouyinLoginRequiredException，却正常返回")
        } catch (e: DouyinLoginRequiredException) {
            assertTrue(e.message!!.contains("登录"))
        }
    }

    @Test
    fun loggedInRequestCarriesLoginCookieAndUifidHeaders() {
        // 参考 callWithLogin client.go 972-980：Cookie 是登录 cookie 整串替换（自身含
        // ttwid），不再拼游客项；串内含 UIFID 时加 uifid 与 x-tt-argus
        val store = InMemoryDouyinSessionStore()
        store.put(DouyinClient.KEY_TTWID, "T1")
        val c = client(store)
        c.setLoginCookie("ttwid=T0; sessionid=abc; UIFID=UI9; foo=bar")

        val req = c.buildFeedRequest(1)
        assertEquals("ttwid=T0; sessionid=abc; UIFID=UI9; foo=bar", req.header("Cookie"))
        assertEquals("UI9", req.header("uifid"))
        assertEquals("1", req.header("x-tt-argus"))
    }

    @Test
    fun anonymousRequestCarriesNoLoginHeaders() {
        val store = InMemoryDouyinSessionStore()
        store.put(DouyinClient.KEY_TTWID, "T1")
        val req = client(store).buildFeedRequest(1)

        assertEquals("ttwid=T1", req.header("Cookie"))
        assertNull(req.header("uifid"))
        assertNull(req.header("x-tt-argus"))
    }

    // ---- 本文件新增用例的 JSON 构造辅助 ----

    /** 评论行的最小形状（字段名对照参考 comment struct client.go 2051-2065）。 */
    private fun comment(id: String, text: String, nick: String, likes: Long, time: Long, ip: String): JSONObject =
        JSONObject()
            .put("cid", id)
            .put("text", text)
            .put(
                "user",
                JSONObject()
                    .put("nickname", nick)
                    .put("sec_uid", "sec_$id")
                    .put("avatar_thumb", JSONObject().put("url_list", JSONArray().put("https://p.douyin.com/$id.jpeg")))
            )
            .put("digg_count", likes)
            .put("create_time", time)
            .put("ip_label", ip)

    /** 评论列表响应的最小形状（参考 Comments client.go 2156-2162）。 */
    private fun commentPayload(vararg rows: JSONObject, cursor: Long, hasMore: Int): JSONObject =
        JSONObject()
            .put("comments", JSONArray().apply { for (r in rows) put(r) })
            .put("cursor", cursor)
            .put("has_more", hasMore)

    private companion object {
        /** 含 aweme/v1/play 的地址前缀（参考实现 find 1086-1093 的判定串）。 */
        const val BASE = "https://www.douyin.com/aweme/v1/play/"
    }
}
