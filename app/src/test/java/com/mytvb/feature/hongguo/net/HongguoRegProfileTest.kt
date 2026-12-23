package com.mytvb.feature.hongguo.net

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 注册画像可注入（2026-12-23 A-min）的纯离线回归测试：
 * - [HongguoRegProfiles.dynamic] 与 HongguoEnv 现值逐字段等值（生产默认零行为变化）；
 * - [HongguoRegProfiles.fixedPlayback] 与播放 OFFICIAL30 档案（HongguoPlay.kt companion
 *   的 PLAYBACK_* / OFFICIAL30_* 常量组，private 不便引用）钉值等值，防两处漂移；
 * - payload/query/UA 三处消费点在默认路径（active=dynamic）下与改造前等值、
 *   在 fixed 档案下画像字段全量随档案注入。
 */
class HongguoRegProfileTest {

    /** SessionView 测试桩（payload/query 只构造请求件，不发网络）。 */
    private class TestSession : HongguoDeviceRegister.SessionView {
        override var deviceId = ""
        override var installId = ""
        override var cdid = "cdid-test-0001"
        override var openUdid = "openudid-test-hex"
        override var clientUdid = "clientudid-test-uuid"
        override var deviceCreated = 1700000000000L
        override var cookies = mutableMapOf<String, String>()
        override var klinkEgdi = ""
        override var deviceToken = ""
    }

    private fun payloadHeader(profile: RegProfile): JSONObject {
        val bytes = HongguoDeviceRegister.payload(TestSession(), 1700000000000L, profile)
        return JSONObject(String(bytes, Charsets.UTF_8)).getJSONObject("header")
    }

    private fun regQuery(profile: RegProfile) =
        HongguoDeviceRegister.buildRegQuery(TestSession(), profile, 1700000000000L)

    // ---- 档案等值 ----

    @Test
    fun dynamicProfileMatchesHongguoEnv() {
        val p = HongguoRegProfiles.dynamic
        assertEquals(HongguoEnv.deviceBrand, p.brand)
        assertEquals(HongguoEnv.deviceType, p.model)
        assertEquals(HongguoEnv.osVersion, p.osVersion)
        assertEquals(HongguoEnv.osApi, p.osApi)
        assertEquals(HongguoEnv.resolution, p.resolution)
        assertEquals(HongguoEnv.dpi, p.dpi)
        assertEquals(HongguoEnv.dpi.toInt(), p.densityDpi)
        assertEquals(HongguoEnv.romIncremental, p.romIncremental)
        assertEquals(HongguoEnv.romVersion, p.romVersion)
        assertEquals(HongguoEnv.CHANNEL, p.channel)
        assertEquals(android.os.Build.ID ?: "V417IR", p.buildId)
        // 旧注册 UA 版本段 73532 现状保持（73532/74332 矛盾单变量隔离，只在 fixed 档案修）
        assertEquals("73532", p.uaVersionCode)
    }

    @Test
    fun fixedPlaybackMatchesPlaybackOfficial30Constants() {
        // 值互指 HongguoPlay.kt companion PLAYBACK_*/OFFICIAL30_* 常量组（private），
        // 此处钉值断言防两处漂移——改播放画像必须同步 HongguoRegProfiles.fixedPlayback
        val p = HongguoRegProfiles.fixedPlayback
        assertEquals("PGT-AN10", p.model)        // PLAYBACK_DEVICE_TYPE
        assertEquals("HUAWEI", p.brand)          // OFFICIAL30_DEVICE_BRAND
        assertEquals("12", p.osVersion)          // PLAYBACK_OS_VERSION
        assertEquals("31", p.osApi)              // OFFICIAL30_OS_API（Android 12 配对）
        assertEquals("2800*1920", p.resolution)  // OFFICIAL30_RESOLUTION
        assertEquals("320", p.dpi)               // OFFICIAL30_DPI
        assertEquals(320, p.densityDpi)
        assertEquals("vivo_8662_64", p.channel)  // PLAYBACK_CHANNEL
        assertEquals("V417IR", p.buildId)        // 与播放 UA Build/V417IR 同源
        // 顺手修注册 UA 73532 与 payload 74332 的内部矛盾
        assertEquals("74332", p.uaVersionCode)
    }

    @Test
    fun activeDefaultsToFixedPlayback() {
        // 生产默认 = 固定播放档案（2026-12-23 同源探针 P1 实测放行后切换）；
        // 回滚 = 把 HongguoRegProfiles.active 改回 dynamic
        assertEquals(HongguoRegProfiles.fixedPlayback, HongguoRegProfiles.active)
    }

    // ---- 消费点等值：dynamic（回滚值）与旧行为逐字段等值不回归 ----

    @Test
    fun payloadWithDynamicMatchesHongguoEnv() {
        val h = payloadHeader(HongguoRegProfiles.dynamic)
        assertEquals(HongguoEnv.CHANNEL, h.getString("channel"))
        assertEquals(HongguoEnv.deviceBrand, h.getString("device_brand"))
        assertEquals(HongguoEnv.deviceBrand, h.getString("device_manufacturer"))
        assertEquals(HongguoEnv.deviceType, h.getString("device_model"))
        assertEquals(HongguoEnv.osApi.toInt(), h.getInt("os_api"))
        assertEquals(HongguoEnv.osVersion, h.getString("os_version"))
        assertEquals(HongguoEnv.dpi.toInt(), h.getInt("density_dpi"))
        assertEquals(HongguoEnv.resolution.replace('*', 'x'), h.getString("resolution"))
        assertEquals(HongguoEnv.romIncremental, h.getString("rom"))
        assertEquals(HongguoEnv.romVersion, h.getString("rom_version"))
        // 画像注入不碰的固定字段（抽查）
        assertEquals(8662, h.getInt("aid"))
        assertEquals(74332, h.getInt("version_code"))
        assertEquals(74332, h.getInt("manifest_version_code"))
        assertEquals("arm64-v8a", h.getString("cpu_abi"))
        assertEquals("cdid-test-0001", h.getString("cdid"))
    }

    @Test
    fun payloadFixedFieldsKeepPreChangeShape() {
        val root = JSONObject(
            String(
                HongguoDeviceRegister.payload(TestSession(), 1700000000000L, HongguoRegProfiles.dynamic),
                Charsets.UTF_8
            )
        )
        assertEquals("ss_app_log", root.getString("magic_tag"))
        assertEquals(1700000000000L, root.getLong("_gen_time"))
        val h = root.getJSONObject("header")
        assertEquals("7.4.3.32", h.getString("app_version"))
        assertEquals("phone", h.getString("device_category"))
        assertEquals("Android", h.getString("os"))
        assertEquals("zh", h.getString("language"))
        assertEquals("Asia/Shanghai", h.getString("tz_name"))
        assertEquals("com.phoenix.read", h.getString("package"))
        assertEquals("红果免费短剧", h.getString("display_name"))
        assertEquals("CHINA MOBILE", h.getString("carrier"))
        // display_density 分档随 profile.densityDpi（JVM 兜底 240 → hdpi）
        assertEquals("hdpi", h.getString("display_density"))
    }

    @Test
    fun regQueryWithDynamicMatchesHongguoEnv() {
        val q = regQuery(HongguoRegProfiles.dynamic)
        assertEquals(HongguoEnv.CHANNEL, q["channel"])
        assertEquals(HongguoEnv.deviceBrand, q["device_brand"])
        assertEquals(HongguoEnv.deviceType, q["device_type"])
        assertEquals(HongguoEnv.dpi, q["dpi"])
        assertEquals(HongguoEnv.osApi, q["os_api"])
        assertEquals(HongguoEnv.osVersion, q["os_version"])
        assertEquals(HongguoEnv.resolution, q["resolution"])
        // 版本/身份/时间戳键不回归
        assertEquals("74332", q["version_code"])
        assertEquals("74332", q["manifest_version_code"])
        assertEquals("7.4.3.32", q["version_name"])
        assertEquals("cdid-test-0001", q["cdid"])
        assertEquals("openudid-test-hex", q["openudid"])
        assertEquals("1700000000", q["ts"])
        assertEquals("1700000000000", q["_rticket"])
        assertEquals("novelread", q["app_name"])
    }

    @Test
    fun registerUserAgentMatchesLegacyTemplate() {
        // USER_AGENT 常量（旧消费方共用）与旧模板逐段等值：73532 版本段 + dynamic 画像 + Cronet 尾串
        val ua = HongguoDeviceRegister.USER_AGENT
        assertTrue(ua.startsWith("com.phoenix.read/73532 (Linux; U; Android ${HongguoEnv.osVersion}; zh_CN; "))
        assertTrue(ua.contains("; ${HongguoEnv.deviceType}; Build/"))
        assertTrue(ua.endsWith("Cronet/TTNetVersion:04657795 2026-01-23 QuicVersion:c67e9834 2025-09-08)"))
        // userAgent(profile) 是 UA 的单一收口：常量 = userAgent(dynamic) 逐字节等值
        assertEquals(HongguoDeviceRegister.userAgent(HongguoRegProfiles.dynamic), ua)
    }

    // ---- fixed 档案：三处消费点全量随档案注入 ----

    @Test
    fun fixedPlaybackProfileFlowsIntoPayloadQueryUa() {
        val p = HongguoRegProfiles.fixedPlayback

        val h = payloadHeader(p)
        assertEquals(p.channel, h.getString("channel"))
        assertEquals(p.brand, h.getString("device_brand"))
        assertEquals(p.brand, h.getString("device_manufacturer"))
        assertEquals(p.model, h.getString("device_model"))
        assertEquals(p.osApi.toInt(), h.getInt("os_api"))
        assertEquals(p.osVersion, h.getString("os_version"))
        assertEquals(p.densityDpi, h.getInt("density_dpi"))
        assertEquals(p.resolution.replace('*', 'x'), h.getString("resolution"))
        assertEquals(p.romIncremental, h.getString("rom"))
        assertEquals(p.romVersion, h.getString("rom_version"))

        val q = regQuery(p)
        assertEquals(p.channel, q["channel"])
        assertEquals(p.brand, q["device_brand"])
        assertEquals(p.model, q["device_type"])
        assertEquals(p.dpi, q["dpi"])
        assertEquals(p.osApi, q["os_api"])
        assertEquals(p.osVersion, q["os_version"])
        assertEquals(p.resolution, q["resolution"])

        val ua = HongguoDeviceRegister.userAgent(p)
        assertTrue(ua.startsWith("com.phoenix.read/${p.uaVersionCode} (Linux; U; Android ${p.osVersion}; zh_CN; ${p.model}; "))
        assertTrue(ua.contains("Build/${p.buildId}; "))
    }

    @Test
    fun defaultActivePathUsesFixedPlaybackProfile() {
        // 生产默认路径（registerFresh 不传 profile = active = fixedPlayback）：
        // payload/query 画像全量随固定档案（切换后的回归钉）
        val p = HongguoRegProfiles.active
        val h = payloadHeader(p)
        assertEquals("PGT-AN10", h.getString("device_model"))
        assertEquals("HUAWEI", h.getString("device_brand"))
        assertEquals("vivo_8662_64", h.getString("channel"))
        assertEquals("2800x1920", h.getString("resolution"))
        assertEquals(31, h.getInt("os_api"))
        assertEquals("V417IR release-keys", h.getString("rom_version"))
        val q = regQuery(p)
        assertEquals("PGT-AN10", q["device_type"])
        assertEquals("vivo_8662_64", q["channel"])
        assertEquals("2800*1920", q["resolution"])
    }
}
