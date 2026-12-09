package com.mytvb.model.video

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 网页版 v1 动态流（v1/feed/all & v1/feed/space）条目映射测试（issue#151/#172）。
 * JSON 形态取自 2026-12-03 真实响应样本（食贫道充电专属 / 真栗合作视频 / 亿点点不一样动态视频）。
 */
class UpDynamicFeedMappingTest {

    private val gson = Gson()

    @Test
    fun `充电专属视频正常映射且亮充电标不误标动态视频`() {
        val json = """
            {
              "type": "DYNAMIC_TYPE_AV",
              "basic": {"is_only_fans": true},
              "modules": {
                "module_author": {
                  "mid": 39627524,
                  "name": "食贫道",
                  "face": "https://i2.hdslb.com/bfs/face/1.jpg",
                  "pub_ts": "1795748405",
                  "pub_action": "投稿了视频"
                },
                "module_dynamic": {
                  "major": {
                    "type": "MAJOR_TYPE_ARCHIVE",
                    "archive": {
                      "aid": "117683311936792",
                      "bvid": "BV1uQ1JzuERH",
                      "title": "何 以 当 归 2",
                      "cover": "http://i0.hdslb.com/bfs/archive/1.jpg",
                      "duration_text": "01:59:35",
                      "badge": {"text": "充电专属"},
                      "stat": {"danmaku": "3.5万", "play": "199万"}
                    }
                  }
                }
              }
            }
        """.trimIndent()
        val video = gson.fromJson(json, DynamicFeedItem::class.java).toVideoModel()

        assertTrue(video != null)
        video!!
        assertEquals(117683311936792L, video.aid)
        assertEquals("BV1uQ1JzuERH", video.bvid)
        assertEquals("何 以 当 归 2", video.title)
        assertEquals("http://i0.hdslb.com/bfs/archive/1.jpg", video.pic)
        assertEquals(7175L, video.duration)
        assertEquals(1795748405L, video.pubDate)
        assertEquals(39627524L, video.owner?.mid)
        assertEquals("食贫道", video.owner?.name)
        assertEquals(1_990_000L, video.stat?.view)
        assertEquals(35_000L, video.stat?.danmaku)
        assertTrue(video.isChargingExclusive)
        assertFalse(video.isUnionVideo)
        assertEquals("", video.dynamicBadgeText)
    }

    @Test
    fun `联合投稿合作视频识别合作标`() {
        val json = """
            {
              "type": "DYNAMIC_TYPE_AV",
              "basic": {"is_only_fans": false},
              "modules": {
                "module_author": {
                  "mid": 210752,
                  "name": "真栗",
                  "face": "http://face/2.jpg",
                  "pub_ts": 1796000000,
                  "pub_action": "与他人联合创作"
                },
                "module_dynamic": {
                  "major": {
                    "type": "MAJOR_TYPE_ARCHIVE",
                    "archive": {
                      "aid": "117716463722190",
                      "bvid": "BV1MZkvzzESB",
                      "title": "KDA女团",
                      "cover": "http://i2.hdslb.com/bfs/archive/2.jpg",
                      "duration_text": "00:47",
                      "badge": {"text": "合作视频"},
                      "stat": {"danmaku": "376", "play": "109.3万"}
                    }
                  }
                }
              }
            }
        """.trimIndent()
        val video = gson.fromJson(json, DynamicFeedItem::class.java).toVideoModel()!!

        assertEquals(1796000000L, video.pubDate)
        assertEquals(47L, video.duration)
        assertEquals(1_093_000L, video.stat?.view)
        assertEquals(376L, video.stat?.danmaku)
        assertTrue(video.isUnionVideo)
        assertFalse(video.isChargingExclusive)
        // 动态流 v1 的 badge.text="合作视频" 透传为文本角标(cc9ae604 起;badge 缺失时按 pub_action 兜底)
        assertEquals("合作视频", video.dynamicBadgeText)
    }

    @Test
    fun `动态视频原生带动态视频角标且普通投稿不显标`() {
        val dyn = avItem(badgeText = "动态视频").toVideoModel()!!
        assertEquals(DynamicVideoClassifier.BADGE_TEXT_DYNAMIC_VIDEO, dyn.dynamicBadgeText)
        assertTrue(DynamicVideoClassifier.isDynamicVideo(dyn))
        assertFalse(dyn.isChargingExclusive)
        assertFalse(dyn.isUnionVideo)

        val normal = avItem(badgeText = "投稿视频").toVideoModel()!!
        assertEquals("", normal.dynamicBadgeText)
        assertFalse(DynamicVideoClassifier.isDynamicVideo(normal))
        assertFalse(normal.isChargingExclusive)
        assertFalse(normal.isUnionVideo)
    }

    @Test
    fun `非视频动态与空bvid过滤为null`() {
        val opus = """
            {
              "type": "DYNAMIC_TYPE_DRAW",
              "modules": {
                "module_dynamic": {"major": {"type": "MAJOR_TYPE_OPUS", "opus": {"title": "图文"}}}
              }
            }
        """.trimIndent()
        assertNull(gson.fromJson(opus, DynamicFeedItem::class.java).toVideoModel())

        val forward = """{"type": "DYNAMIC_TYPE_FORWARD", "modules": {}}"""
        assertNull(gson.fromJson(forward, DynamicFeedItem::class.java).toVideoModel())

        val noBvid = """
            {
              "type": "DYNAMIC_TYPE_AV",
              "modules": {
                "module_dynamic": {"major": {"archive": {"aid": "123", "bvid": ""}}}
              }
            }
        """.trimIndent()
        assertNull(gson.fromJson(noBvid, DynamicFeedItem::class.java).toVideoModel())
    }

    @Test
    fun `末页空字符串offset安全解析不崩溃`() {
        val json = """{"items": [], "has_more": false, "offset": ""}"""
        val resp = gson.fromJson(json, DynamicFeedResponse::class.java)
        assertFalse(resp.hasMore)
        assertEquals("", resp.offset)
        assertTrue(resp.items.isEmpty())
    }

    @Test
    fun `时长文本解析含小时段`() {
        val video = avItem(durationText = "01:02:03").toVideoModel()!!
        assertEquals(3723L, video.duration)
    }

    private fun avItem(
        badgeText: String = "投稿视频",
        durationText: String = "00:46"
    ): DynamicFeedItem {
        val json = """
            {
              "type": "DYNAMIC_TYPE_AV",
              "basic": {"is_only_fans": false},
              "modules": {
                "module_author": {"mid": 407054668, "name": "亿点点不一样", "pub_ts": "1791601210", "pub_action": "投稿了视频"},
                "module_dynamic": {
                  "major": {
                    "archive": {
                      "aid": "117686147222313",
                      "bvid": "BV1ffpY6nEZR",
                      "title": "t",
                      "cover": "http://c.jpg",
                      "duration_text": "$durationText",
                      "badge": {"text": "$badgeText"},
                      "stat": {"danmaku": "369", "play": "13.3万"}
                    }
                  }
                }
              }
            }
        """.trimIndent()
        return gson.fromJson(json, DynamicFeedItem::class.java)
    }
}
