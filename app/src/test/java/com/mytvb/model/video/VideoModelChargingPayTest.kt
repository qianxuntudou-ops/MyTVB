package com.mytvb.model.video

import com.google.gson.Gson
import com.mytvb.core.common.json.GsonHolder
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 充电专属 charging_pay 判定测试（issue#198）。
 *
 * 热门类流接口（x/web-interface/popular、ranking/v2、archive/related）用
 * charging_pay: {"level": 20} 标记充电专属视频，不下发 is_upower_exclusive 等现有
 * 判定字段，isChargingExclusive 增补 chargingPay.level > 0 一路后须保持原有判定不变，
 * 且对无 charging_pay 的旧缓存（Gson 路径）保持兼容。
 */
class VideoModelChargingPayTest {

    private val gson = Gson()

    private fun fromJson(json: String): VideoModel = VideoModel.fromJson(JSONObject(json))

    @Test
    fun `fromJson 带 charging_pay level 20 判定为充电专属`() {
        val video = fromJson("""{"bvid":"BV1","title":"t","charging_pay":{"level":20}}""")
        assertTrue(video.isChargingExclusive)
        assertEquals(20, video.chargingPay?.level)
    }

    @Test
    fun `fromJson 无 charging_pay 不判定为充电专属`() {
        val video = fromJson("""{"bvid":"BV1","title":"t"}""")
        assertFalse(video.isChargingExclusive)
        assertNull(video.chargingPay)
    }

    @Test
    fun `fromJson charging_pay level 0 不判定为充电专属`() {
        val video = fromJson("""{"bvid":"BV1","title":"t","charging_pay":{"level":0}}""")
        assertFalse(video.isChargingExclusive)
        assertEquals(0, video.chargingPay?.level)
    }

    @Test
    fun `fromJson charging_pay 为 null 或空对象都不抛异常且不判定`() {
        val nullPay = fromJson("""{"bvid":"BV1","title":"t","charging_pay":null}""")
        assertFalse(nullPay.isChargingExclusive)
        assertNull(nullPay.chargingPay)
        val emptyObj = fromJson("""{"bvid":"BV1","title":"t","charging_pay":{}}""")
        assertFalse(emptyObj.isChargingExclusive)
        assertNull(emptyObj.chargingPay)
    }

    @Test
    fun `Gson 带 charging_pay level 20 判定为充电专属`() {
        val video = gson.fromJson(
            """{"bvid":"BV1","title":"t","charging_pay":{"level":20}}""",
            VideoModel::class.java
        )
        assertTrue(video.isChargingExclusive)
        assertEquals(20, video.chargingPay?.level)
    }

    @Test
    fun `Gson 旧格式缓存不含 charging_pay 兼容不抛异常`() {
        val json = """
            {
              "aid": 123,
              "bvid": "BV1old",
              "title": "旧缓存条目",
              "pic": "http://i0.hdslb.com/bfs/archive/1.jpg",
              "duration": 61,
              "pubdate": 1700000000,
              "owner": {"mid": 2, "name": "某UP", "face": "http://i0.hdslb.com/bfs/face/2.jpg"},
              "stat": {"aid": 123, "view": 100, "danmaku": 10, "reply": 5, "like": 9},
              "cid": 456,
              "tname": "科普",
              "rights": {"autoplay": 1, "pay": 0, "ugc_pay": 0}
            }
        """.trimIndent()
        val video = gson.fromJson(json, VideoModel::class.java)
        assertFalse(video.isChargingExclusive)
        assertNull(video.chargingPay)
        assertEquals("BV1old", video.bvid)
        assertEquals("某UP", video.authorName)
        assertEquals(100L, video.viewCount)
    }

    @Test
    fun `Gson 序列化再反序列化 chargingPay 保持`() {
        // VideoModel 有 by lazy 委托字段，round-trip 必须用网络层 CONFIGURED Gson
        // （自带 LazyExclusionStrategy，相关推荐/缓存即走该实例）；裸 Gson() 会反射实例化 Lazy 接口
        val configuredGson = GsonHolder.CONFIGURED
        val video = configuredGson.fromJson(
            """{"bvid":"BV1","title":"t","charging_pay":{"level":20}}""",
            VideoModel::class.java
        )
        val roundTrip = configuredGson.fromJson(configuredGson.toJson(video), VideoModel::class.java)
        assertEquals(20, roundTrip.chargingPay?.level)
        assertTrue(roundTrip.isChargingExclusive)
    }

    @Test
    fun `fromJson rights is_cooperation 亮联合投稿不受 charging_pay 影响`() {
        val on = fromJson("""{"bvid":"BV1","title":"t","rights":{"is_cooperation":1}}""")
        assertTrue(on.isUnionVideo)
        val off = fromJson("""{"bvid":"BV1","title":"t","rights":{"is_cooperation":0}}""")
        assertFalse(off.isUnionVideo)
    }

    @Test
    fun `fromJson is_upower_exclusive 原有判定不受影响`() {
        val video = fromJson("""{"bvid":"BV1","title":"t","is_upower_exclusive":true}""")
        assertTrue(video.isChargingExclusive)
    }
}
