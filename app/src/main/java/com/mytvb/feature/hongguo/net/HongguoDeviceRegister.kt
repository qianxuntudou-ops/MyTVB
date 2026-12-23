package com.mytvb.feature.hongguo.net

import com.mytvb.core.common.log.AppLog
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.SecureRandom
import java.util.TreeMap
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 红果匿名设备注册：对照自研 Go 版 passport_device.go 翻译。
 * 注册绝不携带手机号/登录码/账号票据（匿名引导）。
 *
 * 隔离约束：本类使用自建 OkHttpClient，不经过 B 站 NetworkManager；
 * 成功身份写入 HongguoSession（独立 SP）。
 */
object HongguoDeviceRegister {

    private const val DEVICE_API = "https://log5-applog.fqnovel.com"
    private const val APP_VERSION = "7.3.5.32"

    /**
     * 注册 UA 模板（画像源 = 传入档案，2026-12-23 画像可注入改造收口；UA 是 HTTP 头，
     * 不在 X-Gorgon 等任何签名输入里）。[HongguoRegProfiles.dynamic] 与旧实现
     * （HongguoEnv 直读 + 73532）逐字段等值；[HongguoRegProfiles.fixedPlayback] 的
     * 版本段为 74332（与 payload version_code 对齐）。
     */
    internal fun userAgent(profile: RegProfile): String =
        "com.phoenix.read/${profile.uaVersionCode} (Linux; U; Android ${profile.osVersion}; zh_CN; " +
            "${profile.model}; Build/${profile.buildId}; " +
            "Cronet/TTNetVersion:04657795 2026-01-23 QuicVersion:c67e9834 2025-09-08)"

    /**
     * 注册 UA 常量版（dynamic 档案）：动态真实环境 + 73532 版本。注册流程自身走
     * [userAgent]（随注册档案）；此常量保留给 HongguoAccount/HongguoSearch/HongguoSync/
     * HongguoPlay 等旧消费方，行为与改造前逐字段等值（71332 也同源 HongguoEnv，仅版本号差异）。
     */
    internal val USER_AGENT: String by lazy { userAgent(HongguoRegProfiles.dynamic) }
    private val KDF_SALT = HongguoCrypto.hexToBytes(
        "4dd4c2e6b83162090e52b3c7a6733ba41cb2462b829ab58a196b39db57177524f49baf7f08e8d68d26a72e37c1a95a2f1f05a51892aef2949732b62a38aadd58"
    )

    private val http: okhttp3.Call.Factory get() =
        // 共享出口单例：注册建立的 keep-alive 连接是播放会话载体
        //（连接会话模型：号绑定注册连接，跨连接空响应——2026-11-10 Node D/E 双实证）
        HongguoHttp.client()

    /** 真注册身份（video_model/v1 播放接口要求，不吃一次性随机值）。 */
    data class Identity(
        val deviceId: String,
        val installId: String,
        val cdid: String,
        val openUdid: String,
        val cookies: Map<String, String> = emptyMap(),
        /** 注册响应下发的设备令牌（播放 query 首参，HGTV 实证必带）。 */
        val klinkEgdi: String = "",
        /** 注册响应 device_token（HGTV 每个 API 请求 query 随带，开源参考线均丢弃——号活性关键嫌疑）。 */
        val deviceToken: String = "",
        /** 设备指纹（重注册沿用，HGTV b.java:5073 map 有旧值就带）。 */
        val clientUdid: String = "",
    )

    /**
     * 注册内核（不落盘）：调用方负责持久化。多视频模型等播放接口
     * 校验真实设备身份，匿名随机 id 会被空响应拒绝（Node/Go 版同行为）。
     *
     * @param carry 旧身份（身份继承重注册，对照 HGTV b.java r0：payload header 声明旧
     * device_id/install_id/klink_egdi（服务端关联新旧号），cdid/openUdid/clientUdid 设备指纹
     * 沿用不换——服务端按「设备换新号」语义下发关联新号；null=首装全新注册。
     *
     * @param profile 注册画像档案（2026-12-23 A-min 注入点）：默认 [HongguoRegProfiles.active]
     * （生产=fixedPlayback 固定 PGT-AN10 档案，同源探针 P1 实测放行后切换；回滚改
     * [HongguoRegProfiles.dynamic]）。生产调用点零改动。
     */
    fun registerFresh(
        carry: Identity? = null,
        profile: RegProfile = HongguoRegProfiles.active,
    ): Identity {
        val rnd = SecureRandom()
        val cdid = carry?.cdid?.takeIf { it.isNotEmpty() } ?: uuidV4(rnd)
        val openUdid = carry?.openUdid?.takeIf { it.isNotEmpty() } ?: run {
            val open = ByteArray(8); rnd.nextBytes(open); HongguoCrypto.toHex(open)
        }
        val clientUdid = carry?.clientUdid?.takeIf { it.isNotEmpty() } ?: uuidV4(rnd)
        val holder = InMemorySession(cdid, clientUdid, openUdid)
        carry?.let {
            holder.deviceId = it.deviceId
            holder.installId = it.installId
            holder.klinkEgdi = it.klinkEgdi
        }
        try {
            registerDevice(holder, profile)
        } catch (e: Exception) {
            // 失败原因落 AppLog（用户开「日志记录」即可导出）：注册流程此前只有 D 级
            // 裸日志，release 包被混淆剥掉后注册失败不留痕迹，表现为播放器打开即退
            // 而无从排查（2026-11-23）
            AppLog.w("Hongguo", "device register failed carry=${carry != null}: ${e.message}")
            throw e
        }
        return Identity(
            holder.deviceId, holder.installId, cdid, openUdid,
            holder.cookies, holder.klinkEgdi, holder.deviceToken, clientUdid
        )
    }

    /** 注册流程复用的最小会话视图（不依赖 Android Context）。 */
    private class InMemorySession(
        override var cdid: String,
        override var clientUdid: String,
        override var openUdid: String
    ) : SessionView {
        override var deviceId: String = ""
        override var installId: String = ""
        override var klinkEgdi: String = ""
        override var deviceToken: String = ""
        override var deviceCreated: Long = System.currentTimeMillis()
        override var cookies: MutableMap<String, String> = mutableMapOf()
    }

    /** registerDevice 只依赖这组读写点（HongguoSession 与 InMemorySession 各自实现）。 */
    interface SessionView {
        var deviceId: String
        var installId: String
        var cdid: String
        var openUdid: String
        var clientUdid: String
        var deviceCreated: Long
        var cookies: MutableMap<String, String>
        var klinkEgdi: String
        /** 注册响应下发的设备令牌（HGTV E.java:4397 实证：每个 API 请求 query 必带 device_token）。 */
        var deviceToken: String
    }

    private fun uuidV4(rnd: SecureRandom): String {
        val b = ByteArray(16)
        rnd.nextBytes(b)
        b[6] = ((b[6].toInt() and 0x0F) or 0x40).toByte()
        b[8] = ((b[8].toInt() and 0x3F) or 0x80).toByte()
        val hex = HongguoCrypto.toHex(b)
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-" +
            "${hex.substring(16, 20)}-${hex.substring(20, 32)}"
    }

    private fun deviceKey(seed: ByteArray): ByteArray {
        val h = HongguoCrypto.sha512(seed)
        return HongguoCrypto.sha512(h + KDF_SALT)
    }

    /** TTEncrypt V5：对照 passportTTEncrypt。 */
    private fun ttEncrypt(plain: ByteArray, seed: ByteArray): ByteArray {
        require(seed.size == 32) { "seed invalid" }
        val z = HongguoGzip.compress(plain)
        val hash = HongguoCrypto.sha512(z)
        var p = hash + z
        val padding = 16 - p.size % 16
        p += ByteArray(padding) { padding.toByte() }
        val key = deviceKey(seed)
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key.copyOfRange(0, 16), "AES"), IvParameterSpec(key.copyOfRange(16, 32)))
        val enc = cipher.doFinal(p)
        return byteArrayOf(0x74, 0x63, 5, 0x10, 0, 0) + seed + enc
    }

    /** TTDecrypt：对照 passportTTDecrypt。 */
    private fun ttDecrypt(b: ByteArray): ByteArray {
        require(b.size >= 38 + 80 && (b.size - 38) % 16 == 0) { "encrypted response invalid" }
        require(b[0] == 0x74.toByte() && b[1] == 0x63.toByte() && b[2] == 5.toByte()) { "bad magic" }
        val seed = b.copyOfRange(6, 38)
        val key = deviceKey(seed)
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key.copyOfRange(0, 16), "AES"), IvParameterSpec(key.copyOfRange(16, 32)))
        var p = cipher.doFinal(b.copyOfRange(38, b.size))
        val padding = p[p.size - 1].toInt() and 0xFF
        require(padding in 1..16) { "padding invalid" }
        p = p.copyOfRange(0, p.size - padding)
        require(p.size >= 64) { "payload too short" }
        val hash = HongguoCrypto.sha512(p.copyOfRange(64, p.size))
        require(hash.contentEquals(p.copyOfRange(0, 64))) { "integrity check failed" }
        return HongguoGzip.decompress(p.copyOfRange(64, p.size))
    }

    internal fun payload(session: SessionView, stamp: Long, profile: RegProfile): ByteArray {
        // 设备档案动态读真实环境（HongguoEnv）——注册环境必须与播放 query 环境同源一致
        // （2026-11-10 实测定案：HGTV 全程如实上报当前设备，伪装档案必拒）。
        // 2026-12-23 新证据：播放链固定 PGT-AN10 档案（HongguoPlay OFFICIAL30）12-03 起
        // 真网放行；注册端同源固定档案经探针 P1（HgRegProfileProbeTest）实测放行
        // （dyn=len=24643 fix=len=24781），生产默认已切 HongguoRegProfiles.fixedPlayback，
        // 回滚改 HongguoRegProfiles.dynamic（如实上报当前设备）。
        // 画像字段逐字段原位 put：键插入序 = 服务端见到的 JSON 字节序，不可重排——
        // dynamic 档案下与改造前逐字节等值（payload internal 化供 HongguoRegProfileTest 直测）。
        val header = JSONObject()
        header.put("aid", 8662)
        header.put("access", "wifi")
        header.put("app_version", "7.4.3.32")
        header.put("app_version_minor", "7.4.3.32")
        header.put("channel", profile.channel)
        header.put("device_brand", profile.brand)
        header.put("device_manufacturer", profile.brand)
        header.put("device_model", profile.model)
        header.put("device_category", "phone")
        header.put("device_platform", "android")
        header.put("os", "Android")
        header.put("os_api", profile.osApi.toInt())
        header.put("os_version", profile.osVersion)
        header.put("density_dpi", profile.densityDpi)
        header.put("display_density", displayDensityTag(profile.densityDpi))
        header.put("resolution", profile.resolution.replace('*', 'x'))
        header.put("language", "zh")
        header.put("timezone", 8)
        header.put("tz_name", "Asia/Shanghai")
        header.put("tz_offset", 28800)
        header.put("region", "CN")
        header.put("package", "com.phoenix.read")
        header.put("version_code", 74332)
        header.put("manifest_version_code", 74332)
        header.put("update_version_code", 74332)
        header.put("apk_first_install_time", session.deviceCreated)
        header.put("cdid", session.cdid)
        header.put("clientudid", session.clientUdid)
        header.put("openudid", session.openUdid)
        // 身份继承（HGTV b.java:5074-5103：重注册声明旧 device_id/install_id/klink_egdi，
        // 服务端按设备换号语义关联新旧号；首装时三值为空=不带，与 HGTV「有才带」一致）
        if (session.deviceId.isNotEmpty()) header.put("device_id", session.deviceId)
        if (session.installId.isNotEmpty()) header.put("install_id", session.installId)
        if (session.klinkEgdi.isNotEmpty()) header.put("klink_egdi", session.klinkEgdi)
        header.put("cpu_abi", HongguoEnv.HOST_ABI)
        header.put("display_name", "红果免费短剧")
        header.put("sdk_version", "3.7.0-rc.34-fanqie-xiaoshuo")
        header.put("sdk_target_version", 29)
        header.put("sdk_flavor", "china")
        header.put("guest_mode", 0)
        header.put("is_system_app", 0)
        header.put("not_request_sender", 0)
        header.put("oaid_may_support", true)
        header.put("mcc_mnc", "46000")
        header.put("carrier", "CHINA MOBILE")
        header.put("rom", profile.romIncremental)
        header.put("rom_version", profile.romVersion)
        header.put("sig_hash", "56a962410c494bbaf0b58dba20cae56f")
        header.put("ipv6_list", JSONArray0())
        header.put("sim_serial_number", JSONArray0())
        header.put("custom", JSONObject().apply {
            put("is_android_fold", 0)
            put("filter_warn", 0)
            put("web_ua", "")
            put("is_android_pad", 1)
            put("client_ipv4", "")
        })
        val root = JSONObject()
        root.put("magic_tag", "ss_app_log")
        root.put("header", header)
        root.put("_gen_time", stamp)
        return root.toString().toByteArray(Charsets.UTF_8)
    }

    /**
     * 注册 query 全字段（TreeMap 字典序，[HongguoCrypto.encodeQuery] 输入；internal 供
     * HongguoRegProfileTest 直测画像映射与不回归）。画像键取传入档案（与 payload/播放
     * query 同源；默认 dynamic=HongguoEnv 等值），时间戳键由 [stamp] 派生。
     */
    internal fun buildRegQuery(
        session: SessionView, profile: RegProfile, stamp: Long
    ): TreeMap<String, String> {
        val q = TreeMap<String, String>()
        q["ac"] = "wifi"; q["aid"] = "8662"; q["app_name"] = "novelread"
        q["channel"] = profile.channel; q["device_brand"] = profile.brand
        q["device_platform"] = "android"; q["device_type"] = profile.model
        q["dpi"] = profile.dpi; q["language"] = "zh"
        q["manifest_version_code"] = "74332"; q["os"] = "android"
        q["os_api"] = profile.osApi; q["os_version"] = profile.osVersion
        q["resolution"] = profile.resolution; q["ssmix"] = "a"
        q["update_version_code"] = "74332"; q["version_code"] = "74332"
        q["version_name"] = "7.4.3.32"
        q["cdid"] = session.cdid
        q["openudid"] = session.openUdid
        q["tt_data"] = "a"
        q["ts"] = (stamp / 1000).toString()
        q["_rticket"] = stamp.toString()
        q["package"] = "com.phoenix.read"
        return q
    }

    private fun JSONArray0(): org.json.JSONArray = org.json.JSONArray()

    private fun displayDensityTag(dpi: Int): String = when {
        dpi >= 560 -> "xxxhdpi"
        dpi >= 400 -> "xxhdpi"
        dpi >= 300 -> "xhdpi"
        dpi >= 200 -> "hdpi"
        else -> "mdpi"
    }

    private fun registerDevice(session: SessionView, profile: RegProfile) {
        val stamp = System.currentTimeMillis()
        val nowSec = stamp / 1000
        val seed = ByteArray(32)
        SecureRandom().nextBytes(seed)
        val body = ttEncrypt(payload(session, stamp, profile), seed)

        val q = buildRegQuery(session, profile, stamp)
        val rawQuery = HongguoCrypto.encodeQuery(q)

        val nonce = HongguoCrypto.randomU32()
        val stub = HongguoCrypto.md5(body)
        val req = Request.Builder()
            .url("$DEVICE_API/service/2/device_register/?$rawQuery")
            .post(body.toRequestBody(null))
            .header("User-Agent", userAgent(profile))
            .header("Content-Type", "application/octet-stream;tt-data=a")
            .header("Accept", "application/json; charset=utf-8,application/x-protobuf")
            .header("Content-Encoding", "gzip")
            .header("X-Tt-Request-Tag", "t=0;n=1")
            .header("Log-Encode-Type", "gzip")
            .header("Lc", "102")
            .header("Sdk-Version", "2")
            .header("Passport-Sdk-Version", "60755")
            .header("Passport-Sdk-Settings", "device_transfer_s_0,device_transfer_ab_1")
            .header("X-SS-DP", "8662")
            .header("X-Vc-Bdturing-Sdk-Version", "4.0.3.cn")
            .header("X-Tt-Store-Region", "cn")
            .header("X-Tt-Store-Region-Src", "did")
            .header("X-Khronos", nowSec.toString())
            .header("X-Argus", HongguoCrypto.base64(
                byteArrayOf(
                    nowSec.toByte(), (nowSec ushr 8).toByte(),
                    (nowSec ushr 16).toByte(), (nowSec ushr 24).toByte()
                )
            ))
            .header("X-SS-Req-Ticket", stamp.toString())
            .header("X-SS-STUB", HongguoCrypto.toHex(stub))
            .header("X-Gorgon", HongguoCrypto.gorgon(rawQuery, body, nowSec.toInt(), nonce and 0xFFFF))
            .build()
        http.newCall(req).execute().use { resp ->
            require(resp.isSuccessful) { "设备注册返回 HTTP ${resp.code}" }
            // 注册 client 是共享裸 OkHttp（不挂 jar：播放请求形态不能多出 Cookie 头），
            // 注册下发的设备级 Set-Cookie（odin_tt/ttreq 等，Domain=.fqnovel.com）在这里手动
            // 灌进共享 jar——否则短信登录（api5-normal-lq）收不到设备 cookie 触发风控 1202
            // （issue#139 报告人复现；官方 Y.java case2 全局收集+跨子域回发同语义）。
            resp.headers("Set-Cookie").forEach { line ->
                val first = line.substringBefore(';')
                val name = first.substringBefore('=').trim()
                val value = first.substringAfter('=', "").trim()
                if (name.isEmpty() || value.isEmpty()) return@forEach
                val d = Regex("domain=([^;]+)", RegexOption.IGNORE_CASE).find(line)
                    ?.groupValues?.get(1)?.trim()?.removePrefix(".")
                HongguoCookieJarHolder.jar.put(resp.request.url.host, name, value, d)
            }
            val bytes = resp.body?.bytes() ?: throw IllegalStateException("设备注册响应为空")
            val jsonText = if (bytes.size > 6 && bytes[0] == 0x74.toByte() && bytes[1] == 0x63.toByte()) {
                String(ttDecrypt(bytes), Charsets.UTF_8)
            } else {
                String(bytes, Charsets.UTF_8)
            }
            val obj = JSONObject(jsonText)
            fun idOf(a: String, b2: String): String {
                val v = obj.optString(a)
                return if (v.isNotEmpty()) v else obj.optString(b2)
            }
            val did = idOf("device_id_str", "device_id")
            val iid = idOf("install_id_str", "install_id")
            require(did.isNotEmpty() && iid.isNotEmpty() && did != "0" && iid != "0") {
                "设备注册未返回有效身份"
            }
            AppLog.d(
                "Hongguo",
                "register resp keys=${obj.keys().asSequence().take(24).toList()} " +
                    "klink=${obj.optString("klink_egdi").take(20)} token=${obj.optString("device_token").length}ch"
            )
            session.deviceId = did
            session.installId = iid
            session.klinkEgdi = obj.optString("klink_egdi")
            session.deviceToken = obj.optString("device_token")
            val cookies = session.cookies.toMutableMap()
            for (name in listOf("store-region", "store-region-src", "ttreq", "odin_tt")) {
                resp.headers("Set-Cookie").firstOrNull { it.startsWith("$name=") }?.let { header ->
                    val value = header.substringAfter("$name=").substringBefore(';')
                    cookies[name] = value
                }
            }
            cookies["install_id"] = iid
            session.cookies = cookies
        }
    }
}
