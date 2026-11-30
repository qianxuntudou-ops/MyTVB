package com.mytvb.network

import java.net.URLDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * buildUrl 参数编码回归（评论翻页 -403 根因）。
 *
 * WBI 的 w_rid 按 percent 编码后的值计算，但 buildUrl 曾经原样拼接：
 * 评论翻页 cursor 是 base64、偶发含 `+`，服务端按表单解码会把 `+` 变成空格，
 * 验签对不上。B 站对 Wbi 签名错误返回 -403（文档明确「Wbi 签名错误时返回 -403 而非
 * -352」），表现为某些页永远翻不动、15s 冷却重试也无效。
 */
class BiliClientBuildUrlTest {

    @Test
    fun `base64 cursor 中的加号斜杠等号都被编码`() {
        val cursor = "CAESEDE4MzkxNTA0NDgzNzQ4NTAagAEKfvCH8oK9CbCmqb68CcC0p/K8CfDJ+4O9CZD="
        val url = BiliClient.buildUrl(
            "x/v2/reply/wbi/main",
            mapOf("pagination_str" to """{"offset":"$cursor"}"""),
        )
        // 裸 + 会被服务端解成空格 → 必须编码
        assertFalse("url 不应含裸 +: $url", url.contains("+"))
        assertTrue(url.contains("%2B"))
        assertTrue(url.contains("%2F"))
        assertTrue(url.contains("%3D"))
        // 解码后与签名输入的原始值完全一致
        assertEquals(
            """{"offset":"$cursor"}""",
            URLDecoder.decode(url.substringAfter("pagination_str="), "UTF-8"),
        )
    }

    @Test
    fun `普通参数保持可读`() {
        val url = BiliClient.buildUrl("x/web-interface/popular", mapOf("pn" to "1", "ps" to "20"))
        assertEquals("https://api.bilibili.com/x/web-interface/popular?pn=1&ps=20", url)
    }

    @Test
    fun `baseUrl 已带查询参数时用 amp 连接`() {
        val url = BiliClient.buildUrl("https://example.com/path?x=1", mapOf("y" to "2"))
        assertEquals("https://example.com/path?x=1&y=2", url)
    }
}
