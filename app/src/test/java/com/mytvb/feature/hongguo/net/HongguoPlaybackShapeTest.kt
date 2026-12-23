package com.mytvb.feature.hongguo.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 播放 query 形态（[QueryShape]）纯函数级快照（纯离线，不联网）：
 * - OFFICIAL30 键名与顺序**全等对照表**（键序是签名输入，必须逐位对齐 openhongguo
 *   playback_v5.go:37-67 的官方全序）；
 * - Cronet UA 串与形态配套关系；
 * - 生产默认已是 OFFICIAL30（2026-12-23 A/B 放行后切换），LEGACY13 回退通道完整保留；
 * - `_rticket` 空占位第 4 位经 sign 调谐后键序不变形、selector==12 仍成立。
 */
class HongguoPlaybackShapeTest {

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

    /** openhongguo playback_v5.go:37-67 的官方全序（29 键，`_rticket` 空占位第 4 位）。
     *  改任何键序/键集必须同步本表并对照 Go 参照实现。 */
    private val officialAllOrderKeys = listOf(
        "device_platform", "os", "ssmix", "_rticket", "cdid", "channel", "aid", "app_name",
        "version_code", "version_name", "manifest_version_code", "update_version_code",
        "resolution", "dpi", "device_type", "device_brand", "language", "os_api", "os_version",
        "ac", "host_abi", "dragon_device_type", "pv_player", "compliance_status",
        "need_personal_recommend", "player_so_load", "is_android_pad_screen", "iid", "device_id",
    )

    @Test
    fun official30KeyOrderSnapshot() {
        val q = HongguoPlay().playQuery(identity(), QueryShape.OFFICIAL30)
        assertEquals(officialAllOrderKeys, q.map { it.first })
        // _rticket 固定第 4 位（0-based 索引 3）空占位（值由 sign 调谐写入）
        assertEquals(3, q.indexOfFirst { it.first == "_rticket" })
        assertEquals("", q.toMap()["_rticket"])
        val m = q.toMap()
        // 档案键值：版本/渠道与 13 键档案同源
        assertEquals("vivo_8662_64", m["channel"])
        assertEquals("8662", m["aid"])
        assertEquals("novelread", m["app_name"])
        assertEquals("74332", m["version_code"])
        assertEquals("7.4.3.32", m["version_name"])
        assertEquals("74332", m["manifest_version_code"])
        assertEquals("74332", m["update_version_code"])
        assertEquals("74332", m["pv_player"])
        // PGT-AN10/os12 档案自洽值（勿混入 Go 端 Xiaomi 14 画像）
        assertEquals("android", m["device_platform"])
        assertEquals("android", m["os"])
        assertEquals("a", m["ssmix"])
        assertEquals("2800*1920", m["resolution"])
        assertEquals("320", m["dpi"])
        assertEquals("PGT-AN10", m["device_type"])
        assertEquals("HUAWEI", m["device_brand"])
        assertEquals("zh", m["language"])
        assertEquals("31", m["os_api"])
        assertEquals("12", m["os_version"])
        assertEquals("wifi", m["ac"])
        assertEquals("arm64-v8a", m["host_abi"])
        assertEquals("pad", m["dragon_device_type"])
        assertEquals("0", m["compliance_status"])
        assertEquals("1", m["need_personal_recommend"])
        assertEquals("1", m["player_so_load"])
        assertEquals("1", m["is_android_pad_screen"])
        // 设备绑定三件套来自身份
        assertEquals("7301234567890124", m["iid"])
        assertEquals("cdid-0000-1111-2222", m["cdid"])
        assertEquals("7301234567890123", m["device_id"])
    }

    @Test
    fun official30CronetUaMatchesGoTemplate() {
        // playback_v5.go:18-24 模板逐字对齐（74332/PGT-AN10/V417IR 与我方档案同源）
        assertEquals(
            "com.phoenix.read/74332 (Linux; U; Android 12; zh_CN; PGT-AN10; " +
                "Build/V417IR; Cronet/TTNetVersion:8d40f833 2026-03-03 " +
                "QuicVersion:21ac1950 2025-11-18)",
            HongguoPlaybackV5.PLAYBACK_UA_CRONET,
        )
        // 形态与 UA 配套：LEGACY13→tt-ok 串、OFFICIAL30→Cronet 串
        assertEquals(HongguoPlaybackV5.PLAYBACK_UA, HongguoPlaybackV5.uaFor(QueryShape.LEGACY13))
        assertEquals(HongguoPlaybackV5.PLAYBACK_UA_CRONET, HongguoPlaybackV5.uaFor(QueryShape.OFFICIAL30))
    }

    @Test
    fun defaultShapeIsOfficial30() {
        val id = identity()
        // 无参调用 = OFFICIAL30：2026-12-23 A/B 放行（legacy13=24904 official30=24754）后切生产默认
        assertEquals(HongguoPlay().playQuery(id, QueryShape.OFFICIAL30), HongguoPlay().playQuery(id))
        assertEquals(officialAllOrderKeys, HongguoPlay().playQuery(id).map { it.first })
        // LEGACY13 回退通道完整保留：显式传参可得 13 键精简形态
        val legacy = HongguoPlay().playQuery(id, QueryShape.LEGACY13)
        assertEquals(13, legacy.size)
        assertFalse(legacy.any { it.first == "_rticket" })
        assertFalse("回退形态不得混入官方全序键", legacy.any { it.first == "resolution" })
    }

    @Test
    fun official30TuningKeepsKeyOrder() {
        val q = HongguoPlay().playQuery(identity(), QueryShape.OFFICIAL30)
        val signer = HongguoMedusa.signer(
            HongguoMedusa.Profile.fromParams { k -> q.firstOrNull { it.first == k }?.second }
        )
        val now = 1795500000123L
        val signed = HongguoPlaybackV5.signWith(q, now, null, signer, 0x1234)
        // 调谐按 key 名原位覆盖 `_rticket`：签名后键序与占位序完全一致
        assertEquals(
            officialAllOrderKeys,
            signed.query.split('&').map { it.substringBefore('=') },
        )
        // `_rticket` 值落在毫秒+偏移窗口内（第 4 位原位写入，不是末尾追加）
        val ticket = signed.query.substringAfter("_rticket=").substringBefore('&').toLong()
        assertTrue(ticket - now in 0 until 1000)
        // 调谐目的仍成立：selector==12
        val ts = (now / 1000).toInt()
        assertEquals(
            12,
            HongguoMedusa.selectorOf(
                HongguoCrypto.sm3(signed.query.toByteArray(Charsets.UTF_8)), ByteArray(16), ts,
            ),
        )
    }
}
