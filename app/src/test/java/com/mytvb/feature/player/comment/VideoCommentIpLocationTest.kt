package com.mytvb.feature.player.comment

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 评论 IP 属地解析（issue#169）：reply_control.location 形如 "IP属地：广东"，
 * 官方界面只显示"广东"，故解析时剥前缀；缺失/空值降级为空（不显示）。
 */
class VideoCommentIpLocationTest {

    private fun parse(raw: JSONObject): String? =
        parseVideoCommentReplyItem(
            obj = raw,
            oid = 1L,
            contextTag = null,
            canOpenThread = false,
            upMid = 0L,
        )?.ipLocation

    private fun baseReply(replyControl: JSONObject?): JSONObject =
        JSONObject().apply {
            put("rpid", 100L)
            put("ctime", 1_700_000_000L)
            // count/rcount 保持一致，避开解析里的 ReplyCount 诊断日志分支
            put("count", 0)
            put("rcount", 0)
            put("member", JSONObject().put("mid", 42).put("uname", "u"))
            put("content", JSONObject().put("message", "hi"))
            if (replyControl != null) put("reply_control", replyControl)
        }

    @Test
    fun stripsChinesePrefix() {
        assertEquals("广东", parse(baseReply(JSONObject().put("location", "IP属地：广东"))))
    }

    @Test
    fun stripsHalfWidthColonPrefix() {
        assertEquals("河北", parse(baseReply(JSONObject().put("location", "IP属地:河北"))))
    }

    @Test
    fun missingLocationYieldsNull() {
        assertNull(parse(baseReply(JSONObject().put("time_desc", "21分钟前发布"))))
        assertNull(parse(baseReply(null)))
    }

    @Test
    fun blankLocationYieldsNull() {
        assertNull(parse(baseReply(JSONObject().put("location", "  "))))
    }

    @Test
    fun unprefixedLocationKeptAsIs() {
        assertEquals("广东", parse(baseReply(JSONObject().put("location", "广东"))))
    }
}
