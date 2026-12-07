package com.mytvb.feature.player.comment

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 评论内视频链接解析（issue#183）：BV 号/b23.tv 网页链接/av 号/无链接。 */
class VideoCommentLinkParseTest {

    private fun item(message: String): VideoCommentItem =
        parseVideoCommentReplyItem(
            obj = JSONObject(
                """
                {
                  "rpid": 1, "mid": 2, "like": 5, "action": 0, "ctime": 100,
                  "member": {"uname": "u", "mid": "2", "avatar": "",
                             "level_info": {"current_level": 1}, "vipStatus": 0},
                  "content": {"message": "$message", "emote": {}}
                }
                """.trimIndent(),
            ),
            oid = 1L,
            contextTag = null,
            canOpenThread = false,
            upMid = 0L,
        )!!

    @Test
    fun `裸BV号提取`() {
        assertEquals(listOf("BV1GJ411x7h"), item("快看 BV1GJ411x7h").videoLinks.map { it.id })
    }

    @Test
    fun `jump_url富文本提取`() {
        // 官方链接评论：message 是标题中文，BV 藏在 content.jump_url 的 key 里
        val obj = JSONObject(
            """
            {
              "rpid": 3, "mid": 2, "like": 5, "action": 0, "ctime": 100,
              "member": {"uname": "u", "mid": "2", "avatar": "",
                         "level_info": {"current_level": 1}, "vipStatus": 0},
              "content": {
                "message": "【中日字幕】井上正大(门矢士)求助！",
                "jump_url": {
                  "https://b23.tv/BV1GJ411x7h?share_source=copy_web": {
                    "title": "【中日字幕】井上正大(门矢士)求助！",
                    "prefix": "", "suffix": "", "state": 0
                  }
                }
              }
            }
            """.trimIndent(),
        )
        val parsed = parseVideoCommentReplyItem(
            obj, oid = 1L, contextTag = null, canOpenThread = false, upMid = 0L,
        )!!
        assertEquals(listOf("BV1GJ411x7h"), parsed.videoLinks.map { it.id })
        assertEquals("【中日字幕】井上正大(门矢士)求助！", parsed.videoLinks.first().title)
    }

    @Test
    fun `b23短链里的BV提取`() {
        assertEquals(listOf("BV1GJ411x7h"), item("https://b23.tv/BV1GJ411x7h 转发").videoLinks.map { it.id })
    }

    @Test
    fun `av号提取为av前缀`() {
        assertEquals(listOf("av170001"), item("经典永流传 av170001").videoLinks.map { it.id })
    }

    @Test
    fun `无链接为null`() {
        assertEquals(emptyList<String>(), item("罗老师好").videoLinks)
    }

    @Test
    fun `多链接全部提取去重保序`() {
        val parsed = item(
            "https://www.bilibili.com/video/BV1Z2kzzaEz5/ " +
                "https://www.bilibili.com/video/BV1XwlkzJFEY/ " +
                "https://www.bilibili.com/video/BV1AykcZnETS/ BV1Z2kzzaEz5"
        )
        assertEquals(
            listOf("BV1Z2kzzaEz5", "BV1XwlkzJFEY", "BV1AykcZnETS"),
            parsed.videoLinks.map { it.id },
        )
    }

    @Test
    fun `正文链接替换为中文标题`() {
        val obj = JSONObject(
            """
            {
              "rpid": 9, "mid": 2, "like": 0, "action": 0, "ctime": 1,
              "member": {"uname": "u", "mid": "2", "avatar": "",
                         "level_info": {"current_level": 1}, "vipStatus": 0},
              "content": {
                "message": "https://www.bilibili.com/video/BV1Z2kzzaEz5/ 好看",
                "jump_url": {
                  "https://www.bilibili.com/video/BV1Z2kzzaEz5/": {
                    "title": "【中日字幕】到达深圳", "prefix": "", "suffix": "", "state": 0
                  }
                }
              }
            }
            """.trimIndent(),
        )
        val parsed = parseVideoCommentReplyItem(
            obj, oid = 1L, contextTag = null, canOpenThread = false, upMid = 0L,
        )!!
        assertEquals(
            "【中日字幕】到达深圳 好看",
            commentMessageWithLinkTitles(parsed.message, parsed.videoLinks),
        )
    }
}
