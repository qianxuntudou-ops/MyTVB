package com.mytvb.feature.hongguo.net

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 预取批量化单测（2026-12-23，参照 MyDouyin playback_batch.go；fetchBatch/fetchSingle
 * 全 fake 注入，禁真网）：批量分组（≤5 集/请求、每组 1 次请求）、按 vid 严格分发解析、
 * 邻居缺失单集重发一次仍缺跳过、邻居缓存命中/TTL 过期/直链余量弃用/换设备换档位失效、
 * 中止码放弃剩余组、冷却拦截在批量化后不回归（零请求且优先于邻居缓存）。
 */
class HongguoPlayBatchPrefetchTest {

    private fun identity(deviceId: String = "7301234567890123") = HongguoDeviceRegister.Identity(
        deviceId = deviceId,
        installId = "7301234567890124",
        cdid = "cdid-0000-1111-2222",
        openUdid = "openUdidHex",
        cookies = emptyMap(),
        klinkEgdi = "KLINK_EGDI_VALUE",
        deviceToken = "TOKEN_VALUE",
        clientUdid = "client-uuid",
    )

    @Before
    fun setUp() {
        HongguoPlay.resetCooldownForTest()
        HongguoPlay.resetNeighbourCacheForTest()
        HongguoPlay.resetPrefetchDeadForTest()
    }

    /** 可直接通过 parseEntry 的最小 entry：明文 h264 直链 + CDN 白名单域（qznovelvod.com）。 */
    private fun entryJson(vid: String, urlExpireSec: Long = 0L): JSONObject {
        val expire = if (urlExpireSec > 0) ",\"url_expire\":$urlExpireSec" else ""
        return JSONObject(
            "{\"video_model\":{\"video_list\":[{\"main_url\":\"https://qznovelvod.com/s/$vid\"," +
                "\"codec_type\":\"h264\",\"quality_desc\":\"1080p\",\"vwidth\":1080,\"vheight\":1920$expire}]}}"
        )
    }

    /** fetchModelData 剥掉 1004 分组层后的 data 形态：{vid: entry}。 */
    private fun dataOf(vararg entries: Pair<String, JSONObject>): JSONObject {
        val data = JSONObject()
        for ((vid, e) in entries) data.put(vid, e)
        return data
    }

    /** 正常批量 fake：记录每次请求的分组，整组全量返回。 */
    private fun fullBatchFake(calls: MutableList<List<String>>): (List<String>) -> JSONObject =
        { group ->
            calls.add(group)
            dataOf(*group.map { it to entryJson(it) }.toTypedArray())
        }

    private fun playUrl(vid: String, expiresAtMs: Long = 0L) = HongguoPlay.PlayUrl(
        url = "https://qznovelvod.com/s/$vid", contentKeyHex = null, codec = "h264",
        quality = "1080p", width = 1080, height = 1920, durationSec = 0L, vid = vid,
        pixels = 1080, availableQualities = listOf(1080), bigThumbs = null, kidHex = null,
        expiresAtMs = expiresAtMs
    )

    private val thirteen = (1L..13L).map { it.toString() }

    // ---- 批量分组：N 集降到 ceil(N/5) 次请求 ----

    @Test
    fun batchesByFiveWithOneRequestPerGroup() {
        val play = HongguoPlay()
        val calls = ArrayList<List<String>>()
        val out = play.playUrlBatchInternal(thirteen, identity(), 0, fullBatchFake(calls), { entryJson(it) })
        assertEquals("13 集 → 3 组", 3, calls.size)
        assertEquals(listOf(5, 5, 3), calls.map { it.size })
        assertEquals("组内保持原始相邻顺序", thirteen, calls.flatten())
        assertEquals(13, out.size)
    }

    @Test
    fun smallBatchIsOneRequest() {
        val play = HongguoPlay()
        val calls = ArrayList<List<String>>()
        val out = play.playUrlBatchInternal(
            listOf("1", "2", "3"), identity(), 0, fullBatchFake(calls), { entryJson(it) }
        )
        assertEquals(1, calls.size)
        assertEquals(3, out.size)
    }

    // ---- 按 ID 严格分发解析 + 邻居缺失降级重发 ----

    @Test
    fun missingVidRefilledOnceThenResolved() {
        val play = HongguoPlay()
        val calls = ArrayList<List<String>>()
        val refills = ArrayList<String>()
        val out = play.playUrlBatchInternal(
            listOf("1", "2"), identity(), 0,
            fetchBatch = { group ->
                calls.add(group)
                // 服务端批量响应只回了 "2"："1" 行缺失（含别的剧的 "99" 行也不许误分发）
                dataOf("99" to entryJson("99"), "2" to entryJson("2"))
            },
            fetchSingle = { vid ->
                refills.add(vid)
                entryJson(vid)
            },
        )
        assertEquals("缺失集单集重发一次", listOf("1"), refills)
        assertEquals(setOf("1", "2"), out.keys)
        assertTrue("组外语（99）不得混入结果", "99" !in out.keys)
    }

    @Test
    fun refillStillMissingSkipsOnlyThatVid() {
        val play = HongguoPlay()
        val refills = ArrayList<String>()
        val out = play.playUrlBatchInternal(
            listOf("1", "2"), identity(), 0,
            fetchBatch = { dataOf("2" to entryJson("2")) },
            fetchSingle = { vid ->
                refills.add(vid)
                throw HongguoPlay.PlayException("播放接口未返回本集片源", "MISSING_MODEL")
            },
        )
        assertEquals(listOf("1"), refills)
        assertEquals("重发仍缺则只跳过该集，不拖累其他集", setOf("2"), out.keys)
    }

    // ---- 失败隔离：中止码放弃剩余 / 非中止继续下一组 ----

    @Test
    fun abortCodeDropsRemainingGroups() {
        val play = HongguoPlay()
        val calls = ArrayList<List<String>>()
        var n = 0
        val out = play.playUrlBatchInternal(
            thirteen, identity(), 0,
            fetchBatch = { group ->
                n++
                if (n == 2) throw HongguoPlay.PlayException("rate limited", HongguoPlay.RATE_LIMITED)
                calls.add(group)
                dataOf(*group.map { it to entryJson(it) }.toTypedArray())
            },
            fetchSingle = { entryJson(it) },
        )
        assertEquals("第 2 组撞中止码：只发 2 次请求，组 3 放弃", 2, n)
        assertEquals("已成功组保留", 5, out.size)
    }

    @Test
    fun nonAbortBatchFailureContinuesNextGroup() {
        val play = HongguoPlay()
        var n = 0
        val out = play.playUrlBatchInternal(
            thirteen, identity(), 0,
            fetchBatch = { group ->
                n++
                if (n == 1) throw HongguoPlay.PlayException("empty body", HongguoPlay.EMPTY_BODY)
                dataOf(*group.map { it to entryJson(it) }.toTypedArray())
            },
            fetchSingle = { entryJson(it) },
        )
        assertEquals("非中止失败不放弃剩余组", 3, n)
        assertEquals("组 2/3 的 8 集照常解析", 8, out.size)
    }

    @Test
    fun refillAbortDropsWholeBatch() {
        val play = HongguoPlay()
        var batchCalls = 0
        val refills = ArrayList<String>()
        val out = play.playUrlBatchInternal(
            thirteen, identity(), 0,
            fetchBatch = { group ->
                batchCalls++
                if (batchCalls == 2) {
                    // 组 2 只回首集，其余 4 集缺失触发重发
                    dataOf(group.first() to entryJson(group.first()))
                } else {
                    dataOf(*group.map { it to entryJson(it) }.toTypedArray())
                }
            },
            fetchSingle = { vid ->
                refills.add(vid)
                throw HongguoPlay.PlayException("rate limited", HongguoPlay.RATE_LIMITED)
            },
        )
        assertEquals("组 1 + 组 2 两次批量请求，组 3 不再请求", 2, batchCalls)
        assertEquals("重发首个缺失集（组2第2集）即中止，不再重发其余缺失", listOf(thirteen[6]), refills)
        assertEquals("组 1 全部 + 组 2 已分发的首集", 6, out.size)
    }

    // ---- 邻居缓存：命中 / TTL 过期 / 直链余量 / 换设备换档位 ----

    @Test
    fun neighbourCacheHitMakesSecondPrefetchZeroRequest() {
        val play = HongguoPlay()
        val calls = ArrayList<List<String>>()
        val vids = listOf("1", "2")
        val out1 = play.playUrlBatchInternal(vids, identity(), 0, fullBatchFake(calls), { entryJson(it) })
        assertEquals(1, calls.size)
        val out2 = play.playUrlBatchInternal(vids, identity(), 0, fullBatchFake(calls), { entryJson(it) })
        assertEquals("二次预取零请求（全命中缓存）", 1, calls.size)
        assertEquals(out1, out2)
    }

    @Test
    fun neighbourCacheTakeWithinTtlThenExpired() {
        val t = 1_700_000_000_000L
        HongguoPlay.neighbourCachePut("dev", "9", 1080, playUrl("9"), now = t)
        assertNotNull(HongguoPlay.neighbourCacheTake("dev", "9", 1080, now = t + 15 * 60_000L))
        assertNull("超过 15 分钟 TTL 即弃", HongguoPlay.neighbourCacheTake("dev", "9", 1080, now = t + 15 * 60_000L + 1))
    }

    @Test
    fun neighbourCacheDroppedWhenLinkNearExpiry() {
        val t = System.currentTimeMillis()
        // 直链 5 分钟后过期：低于 10 分钟安全余量，进了缓存也立即不可用
        HongguoPlay.neighbourCachePut("dev", "9", 1080, playUrl("9", expiresAtMs = t + 5 * 60_000L), now = t)
        assertNull(HongguoPlay.neighbourCacheTake("dev", "9", 1080, now = t + 1_000))
        // 余量充足（20 分钟后过期）则正常命中
        HongguoPlay.neighbourCachePut("dev", "8", 1080, playUrl("8", expiresAtMs = t + 20 * 60_000L), now = t)
        assertNotNull(HongguoPlay.neighbourCacheTake("dev", "8", 1080, now = t + 1_000))
    }

    @Test
    fun neighbourCacheInvalidOnOtherDevice() {
        val t = System.currentTimeMillis()
        HongguoPlay.neighbourCachePut("devA", "9", 1080, playUrl("9"), now = t)
        assertNull("换设备/换号必 miss（旧缓存绝不复用）", HongguoPlay.neighbourCacheTake("devB", "9", 1080, now = t))
        assertNotNull("原设备不受影响", HongguoPlay.neighbourCacheTake("devA", "9", 1080, now = t))
    }

    @Test
    fun neighbourCacheInvalidOnOtherPixels() {
        val t = System.currentTimeMillis()
        HongguoPlay.neighbourCachePut("dev", "9", 1080, playUrl("9"), now = t)
        assertNull("画质档位不同不复用错误档", HongguoPlay.neighbourCacheTake("dev", "9", 720, now = t))
    }

    @Test
    fun cacheMissOnOtherDeviceTriggersRealRequest() {
        val play = HongguoPlay()
        val calls = ArrayList<List<String>>()
        val vids = listOf("1", "2")
        play.playUrlBatchInternal(vids, identity("devA"), 0, fullBatchFake(calls), { entryJson(it) })
        val out = play.playUrlBatchInternal(vids, identity("devB"), 0, fullBatchFake(calls), { entryJson(it) })
        assertEquals("换设备后缓存不复用，重新发请求", 2, calls.size)
        assertEquals(2, out.size)
    }

    // ---- 冷却拦截不回归（批量化后仍是入口零请求短路，且优先于邻居缓存）----

    @Test
    fun cooldownStillBlocksBatchEntryEvenWithWarmCache() {
        val play = HongguoPlay()
        val calls = ArrayList<List<String>>()
        // 无冷却时预填邻居缓存
        play.playUrlBatchInternal(listOf("1", "2"), identity(), 0, fullBatchFake(calls), { entryJson(it) })
        assertEquals(1, calls.size)
        HongguoPlay.noteEmptyBody()
        try {
            assertTrue(HongguoPlay.cooldownRemainingMs() > 0)
            val beforeIdle = HongguoHttp.ok.connectionPool.idleConnectionCount()
            val t0 = System.currentTimeMillis()
            val out = play.playUrlBatch(listOf("3", "4", "5"), identity())
            val elapsed = System.currentTimeMillis() - t0
            assertTrue("冷却期整批放弃", out.isEmpty())
            assertTrue("耗时 ${elapsed}ms，疑似发了网络请求", elapsed < 3_000)
            assertEquals("零请求断言：连接池无新空闲连接", beforeIdle, HongguoHttp.ok.connectionPool.idleConnectionCount())
        } finally {
            HongguoPlay.resetCooldownForTest()
        }
        // 冷却短路没消耗邻居缓存：放行后同批零请求全命中
        val out2 = play.playUrlBatch(listOf("1", "2"), identity())
        assertEquals("放行后未新增请求", 1, calls.size)
        assertEquals(2, out2.size)
    }

    // ---- 预取证死标志（2026-12-23 MuMu 实机二轮：预取空 body 置死，只拦预取新请求）----

    @Test
    fun prefetchDeadBlocksNewRequestsButNotCacheHits() {
        val play = HongguoPlay()
        val calls = ArrayList<List<String>>()
        // 先正常预取，缓存 "1"/"2"
        play.playUrlBatchInternal(listOf("1", "2"), identity(), 0, fullBatchFake(calls), { entryJson(it) })
        assertEquals(1, calls.size)
        HongguoPlay.markPrefetchDead("7301234567890123")
        // 含缓存集 + 全新集的混合批：缓存项照常返回，新集零请求
        val out = play.playUrlBatchInternal(
            listOf("1", "2", "8", "9"), identity(), 0, fullBatchFake(calls), { entryJson(it) }
        )
        assertEquals("死身份不再发新请求", 1, calls.size)
        assertEquals("已缓存项消费不受死标志影响", setOf("1", "2"), out.keys)
        // 全 miss 批：直接空 Map
        val out2 = play.playUrlBatchInternal(listOf("8", "9"), identity(), 0, fullBatchFake(calls), { entryJson(it) })
        assertTrue(out2.isEmpty())
        assertEquals(1, calls.size)
    }

    @Test
    fun frontSuccessClearsDeadFlagAndResumesPrefetch() {
        val play = HongguoPlay()
        val calls = ArrayList<List<String>>()
        val dev = "7301234567890123"
        HongguoPlay.markPrefetchDead(dev)
        assertTrue(HongguoPlay.isPrefetchDead(dev))
        // 前台取址成功（换号自愈链同款）清当前身份死标志
        HongguoPlay.noteSuccess(dev)
        assertTrue(HongguoPlay.isPrefetchDead(dev).not())
        val out = play.playUrlBatchInternal(listOf("1"), identity(dev), 0, fullBatchFake(calls), { entryJson(it) })
        assertEquals("前台成功后预取恢复", 1, calls.size)
        assertEquals(1, out.size)
    }

    @Test
    fun deadFlagIsPerDevice() {
        val play = HongguoPlay()
        val calls = ArrayList<List<String>>()
        HongguoPlay.markPrefetchDead("devX")
        assertTrue(HongguoPlay.isPrefetchDead("devX"))
        assertTrue("换号后新 deviceId 天然无标志", HongguoPlay.isPrefetchDead("devY").not())
        // 新身份预取照常发请求
        val out = play.playUrlBatchInternal(listOf("1"), identity("devY"), 0, fullBatchFake(calls), { entryJson(it) })
        assertEquals(1, calls.size)
        assertEquals(1, out.size)
        // 旧身份死标志仍在（不被新身份成功误清）
        assertTrue(HongguoPlay.isPrefetchDead("devX"))
    }
}
