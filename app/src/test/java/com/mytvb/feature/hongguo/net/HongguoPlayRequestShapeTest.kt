package com.mytvb.feature.hongguo.net

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream

/**
 * 播放请求形态对拍（纯离线，不联网）：把我方 `player`/`preload` 两路请求的 query/body/头集
 * 与 **2026-12-03 真网验证放行形态**（aston314/hongguo-tv mobile-playback-v5 同款）逐项对齐。
 *
 * 验证实证的事实（本测试固化为断言，改动请求形态时必须同步）：
 * - query 13 键精简（74332/vivo_8662_64/PGT-AN10 固定画像），无空参数段；
 * - body `biz_param` 键序固定、`device_level=1` 起档、`use_server_dns=false`、`video_platform=1024`；
 * - `dr_scene`：起播 `player`、预取 `preload`；
 * - gzip 是 zlib level 9 + OS 字节 0xFF（按此压出的字节 MD5 与官方 `X-SS-STUB` 完全相等）；
 * - 头 = V5 极简 8 头（签名产出 + UA/Accept/Content-Encoding），无 Argus/Ladon/Gorgon 装饰头。
 */
class HongguoPlayRequestShapeTest {

    private fun identity() = HongguoDeviceRegister.Identity(
        deviceId = "7301234567890123",
        installId = "7301234567890124",
        cdid = "cdid-0000-1111-2222",
        openUdid = "openUdidHex",
        cookies = emptyMap(),
        klinkEgdi = "KLINK_EGDI_VALUE",
        deviceToken = "TOKEN_VALUE",
        clientUdid = "client-uuid",
    )

    private val play = HongguoPlay()

    /** 2026-12-03 真网验证放行的 13 键精简 query（aston mobile-playback-v5.build 同款）。 */
    private val playbackQueryKeys = listOf(
        "aid", "app_name", "version_code", "version_name", "manifest_version_code",
        "channel", "device_platform", "device_type", "os_version", "update_version_code",
        "iid", "cdid", "device_id",
    )

    @Test
    fun queryLayoutMatchesVerifiedForm() {
        // 2026-12-23 A/B 放行后生产默认已切 OFFICIAL30（键序快照见 HongguoPlaybackShapeTest）；
        // 本测试守的是 LEGACY13 回退通道——形态不变、键序不变
        val q = play.playQuery(identity(), QueryShape.LEGACY13)
        assertEquals(playbackQueryKeys, q.map { it.first })
        assertEquals(13, q.size)
        // 版本档案钉 playback（74332），渠道/画像为验证放行整套
        assertEquals("74332", q.toMap()["version_code"])
        assertEquals("7.4.3.32", q.toMap()["version_name"])
        assertEquals("vivo_8662_64", q.toMap()["channel"])
        assertEquals("PGT-AN10", q.toMap()["device_type"])
        assertEquals("12", q.toMap()["os_version"])
        // 播放请求不带 device_token（注册接口才带），也不带 klink_egdi（验证形态无此键）
        assertFalse(q.any { it.first == "device_token" })
        assertFalse(q.any { it.first == "klink_egdi" })
        // 设备绑定三件套必须带全
        assertEquals("7301234567890123", q.toMap()["device_id"])
        assertEquals("7301234567890124", q.toMap()["iid"])
        assertEquals("cdid-0000-1111-2222", q.toMap()["cdid"])
    }

    @Test
    fun encodeQueryRendersOfficialEmptyParamSegment() {
        // 官方 query 里就是 `a=1&&b=2` 这种连续分隔符，签名覆盖同一串
        val q = listOf("a" to "1", "" to "", "b" to "2")
        assertEquals("a=1&&b=2", HongguoPlaybackV5.encodeQuery(q))
        val signed = HongguoPlaybackV5.sign(q, 1_700_000_000_000, null)
        assertTrue(signed.query.contains("&&"))
    }

    @Test
    fun bodyMatchesOfficialShape() {
        // 官方抓包原文（player/v1，把 uid/token 换成我方值）：键序、布尔/数字字面量逐字节一致
        assertEquals(
            "{\"biz_param\":{\"detail_page_version\":0,\"device_level\":3,\"disable_digg_stat\":false," +
                "\"disable_video_relate_book\":false,\"need_all_video_definition\":true," +
                "\"need_mp4_align\":false,\"use_os_player\":false,\"use_server_dns\":false," +
                "\"video_platform\":1024},\"dr_scene\":\"player\",\"mixed_video_id_map\":" +
                "{\"1004\":[\"7701728427505634328\"]}}",
            String(play.modelBody(listOf("7701728427505634328"), 3, HongguoPlay.DR_PLAYER), Charsets.UTF_8),
        )
        // 预取三集形态（官方 preload 抓包最常见：1004 数组 3 个 id）
        assertEquals(
            "{\"biz_param\":{\"detail_page_version\":0,\"device_level\":3,\"disable_digg_stat\":false," +
                "\"disable_video_relate_book\":false,\"need_all_video_definition\":true," +
                "\"need_mp4_align\":false,\"use_os_player\":false,\"use_server_dns\":false," +
                "\"video_platform\":1024},\"dr_scene\":\"preload\",\"mixed_video_id_map\":" +
                "{\"1004\":[\"1\",\"2\",\"3\"]}}",
            String(play.modelBody(listOf("1", "2", "3"), 3, HongguoPlay.DR_PRELOAD), Charsets.UTF_8),
        )
        // 升档重发只改 device_level
        assertTrue(String(play.modelBody(listOf("1"), 5, HongguoPlay.DR_PRELOAD), Charsets.UTF_8)
            .contains("\"device_level\":5"))
    }

    @Test
    fun gzipIsOfficialLevelNineLayout() {
        val raw = play.modelBody(listOf("7701728427505634328"), 3, HongguoPlay.DR_PLAYER)
        val gz = play.gzipDeflate(raw)
        // gzip 头：magic 1f 8b / CM=8 / FLG=0 / MTIME=0 / XFL=0 / OS=0xFF（官方实测值）
        assertEquals(
            listOf(0x1f, 0x8b, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xff),
            gz.take(10).map { it.toInt() and 0xff },
        )
        // 可正确解回
        val back = GZIPInputStream(ByteArrayInputStream(gz)).use { it.readBytes() }
        assertTrue(back.contentEquals(raw))
    }

    @Test
    fun gzipReproducesOfficialStub() {
        // 官方 player/v1 抓包原 body（344B，含 1001/1004 两组）与它实际发出的 X-SS-STUB。
        // 我方 gzip 压出来的字节 MD5 与之相等 ⇒ 压缩参数（level 9 + OS 0xFF + 原始 deflate）逐字节复刻。
        val officialBody = "{\"biz_param\":{\"detail_page_version\":0,\"device_level\":3," +
            "\"disable_digg_stat\":false,\"disable_video_relate_book\":false," +
            "\"need_all_video_definition\":true,\"need_mp4_align\":false,\"use_os_player\":false," +
            "\"use_server_dns\":false,\"video_platform\":1024},\"dr_scene\":\"player\"," +
            "\"mixed_video_id_map\":{\"1001\":[\"7661916436301892633\"],\"1004\":[\"7701728427505634328\"]}}"
        assertEquals(344, officialBody.toByteArray(Charsets.UTF_8).size)
        val gz = play.gzipDeflate(officialBody.toByteArray(Charsets.UTF_8))
        assertEquals(
            "11FEB17A45717808AE5B2892FDF4BC1D",
            HongguoCrypto.toHex(HongguoCrypto.md5(gz)).uppercase(),
        )
    }

    @Test
    fun headerSetMatchesVerifiedForm() {
        val body = play.gzipDeflate(play.modelBody(listOf("7701728427505634328"), 1, HongguoPlay.DR_PLAYER))
        val req = play.buildPlayRequest(
            "https://api5-normal-sinfonlineb.fqnovel.com" + HongguoPlay.PLAYER_PATH,
            play.playQuery(identity()), body, HongguoPlaybackV5.PLAYBACK_UA,
        )
        val names = req.headers.names().toList()
        // 2026-12-03 真网验证的 V5 极简 8 头（签名产出 + UA/Accept/Content-Encoding）
        assertEquals(
            setOf(
                "x-khronos", "x-helios", "x-medusa", "Content-Type", "x-ss-stub",
                "User-Agent", "Accept", "Content-Encoding",
            ),
            names.toSet(),
        )
        assertEquals(8, names.size)
        // 74532 时代的装饰头已删（服务端按整套画像放行，多 profile 同发有整单拒收风险）
        listOf(
            "X-Argus", "X-Ladon", "X-Gorgon", "X-Xs-From-Web", "X-SS-Req-Ticket",
            "x-reading-request", "x-vc-bdturing-sdk-version", "x-tt-store-region",
        ).forEach {
            assertFalse("不应发送 $it", names.any { n -> n.equals(it, ignoreCase = true) })
        }
        // UA 是固定 PGT-AN10 模板（与 query 画像一致）
        assertEquals(HongguoPlaybackV5.PLAYBACK_UA, req.header("User-Agent"))
        // X-SS-STUB = MD5(实际发送的 gzip 字节)
        assertEquals(
            HongguoCrypto.toHex(HongguoCrypto.md5(body)).uppercase(),
            req.header("X-SS-STUB"),
        )
        // _rticket 是毫秒且允许为调谐 selector 偏移，与 X-Khronos 不脱节：|ticket/1000 - khronos| <= 2
        val query = req.url.encodedQuery ?: ""
        val ticket = HongguoMedusa.queryValue(query, "_rticket")
        assertNotNull(ticket)
        val diff = (ticket!!.toLong() / 1000) - req.header("X-Khronos")!!.toLong()
        assertTrue("ticket/khronos 相差 ${diff}s", diff in -2L..2L)
        // 两形态（13 键/官方全序）都不含空键空值参数段
        assertFalse(query.contains("&&"))
    }

    @Test
    fun playbackUaVersionMatchesQueryVersionCode() {
        // UA 版本号与 query version_code 同为 74332（2026-12-23 修正此前的 73932 矛盾）；
        // UA 仅是 HTTP 头，不在 x-khronos/x-helios/x-medusa 任何签名输入里
        assertTrue(HongguoPlaybackV5.PLAYBACK_UA.contains("/74332 "))
        assertEquals("74332", HongguoVersionProfiles.playback.code)
        assertEquals(
            "com.phoenix.read/74332 (Linux; U; Android 12; zh_CN_#Hans; PGT-AN10; Build/V417IR;tt-ok/3.12.13.20)",
            HongguoPlaybackV5.PLAYBACK_UA,
        )
    }
}
