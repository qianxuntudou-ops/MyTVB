package com.mytvb.feature.hongguo.net

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Log
import com.mytvb.core.common.log.AppLog
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 红果账号三通道登录：扫码（网页免签）/ 短信（passport 签名）/ 导入 sessionid。
 * 对照自研 Go 版 account_scan.go / account_phone.go / HGTV F0.java 导入解析。
 * 票据存 HongguoSession（account_cookies/account_token/profile），与 B 站零共享。
 */
class HongguoAccount(private val session: HongguoSession, private val client: HongguoClient) {

    data class Profile(val uid: String, val name: String, val avatar: String)

    class AccountException(message: String, val code: String = "ACCOUNT_ERROR") : IllegalStateException(message)

    /**
     * 账号 cookie 存储，扫码域（hongguoduanju.com）与 passport 域
     * （api5-normal-lq.fqnovel.com）共用同一个 jar。
     *
     * 2026-11-25 issue#139：passport 的 sms_login 用独立 OkHttpClient 且未挂 CookieJar，
     * 服务端 Set-Cookie 下发的 sessionid 全被丢弃，收口从 cookie 存储取值必空 →
     * 输入正确验证码也永远报「会话票据」失败。官方（HGTV C0163h2/Y.java）正是逐段解析
     * 响应 Set-Cookie 收会话，此处对齐。
     */
    private val cookieJar = HongguoCookieJarHolder.jar

    /**
     * 登录代次：每次登出 / 一次登录成功时递增，在途的登录结果落盘前据此判定是否已过期。
     * 关闭登录弹窗**不**递增 —— 用户已提交的登录，关窗后也应照常完成（2026-12-09 用户定）。
     */
    private val loginGeneration = java.util.concurrent.atomic.AtomicInteger(0)

    /** 登录态已被服务端判定过期（票据仍在，界面应显示未登录并提示重登）。 */
    fun isSessionExpired(): Boolean = session.loggedIn && session.sessionExpired

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .cookieJar(cookieJar)
            .build()
    }

    private fun cookieValue(name: String): String = cookieJar.value(name)

    // ---- 扫码登录（hongguoduanju.com 网页通道，无签名） ----

    /** 申请二维码：返回 PNG bitmap + token + 过期秒数。 */
    fun startQrLogin(): QrTicket {
        val url = "https://hongguoduanju.com/passport/web/get_qrcode/" +
            "?aid=513755&passport_jssdk_version=3.4.10&passport_jssdk_type=normal" +
            "&account_sdk_source=web&is_from_ttaccountsdk=1&language=zh" +
            "&next=https%3A%2F%2Fhongguoduanju.com%2F"
        val text = http.newCall(
            Request.Builder().url(url)
                .header("User-Agent", DESKTOP_UA)
                .header("Referer", "https://hongguoduanju.com/")
                .header("Accept", "application/json, text/javascript")
                .build()
        ).execute().use { it.body?.string().orEmpty() }
        val payload = JSONObject(text)
        if (payload.optInt("error_code", payload.optInt("code", 0)) != 0) {
            throw AccountException("二维码申请失败：${payload.optString("message")}")
        }
        val data = payload.optJSONObject("data") ?: throw AccountException("二维码响应异常")
        val token = data.optString("token")
        val qrcode = data.optString("qrcode")
        var expire = data.optLong("expire_time", 180L)
        if (expire > 1_000_000_000_000L) expire /= 1000L
        expire = expire.coerceIn(60L, 600L)
        if (token.isEmpty() || !qrcode.startsWith("data:image/png;base64,")) {
            throw AccountException("二维码数据无效")
        }
        val png = Base64.decode(qrcode.removePrefix("data:image/png;base64,"), Base64.DEFAULT)
        val bitmap = BitmapFactory.decodeByteArray(png, 0, png.size)
            ?: throw AccountException("二维码解码失败")
        return QrTicket(token, bitmap, expire)
    }

    data class QrTicket(val token: String, val bitmap: Bitmap, val expireSec: Long) {
        /** 1 待扫码 / 2 已扫码待确认 / 3 已确认（拿 redirectUrl）/ 4 取消 / 5 过期。 */
        var status: Int = 1
        var redirectUrl: String = ""
    }

    /** 轮询一次扫码状态（调用方控制 1.8s 间隔与超时）。 */
    fun pollQrStatus(ticket: QrTicket) {
        val url = "https://hongguoduanju.com/passport/web/check_qrconnect/" +
            "?aid=513755&passport_jssdk_version=3.4.10&passport_jssdk_type=normal" +
            "&account_sdk_source=web&is_from_ttaccountsdk=1&language=zh" +
            "&next=https%3A%2F%2Fhongguoduanju.com%2F&token=${ticket.token}"
        val text = http.newCall(
            Request.Builder().url(url)
                .header("User-Agent", DESKTOP_UA)
                .header("Referer", "https://hongguoduanju.com/")
                .header("Accept", "application/json, text/javascript")
                .build()
        ).execute().use { it.body?.string().orEmpty() }
        if (text.isBlank()) return
        val data = JSONObject(text).optJSONObject("data") ?: return
        val newStatus = parseQrStatus(data)
        if (newStatus != ticket.status) {
            diag("qr poll status ${ticket.status}->$newStatus raw=${data.opt("status")} keys=${data.keys().asSequence().joinToString(",")}")
        }
        if (newStatus == 3) {
            ticket.redirectUrl = data.optString("redirect_url")
            if (ticket.redirectUrl.isEmpty()) {
                diagWarn("qr confirmed but redirect_url empty, resp=${text.take(300)}")
            }
        }
        ticket.status = newStatus
    }

    /** 扫码状态解析：新版 passport 下发字符串枚举（"new"/"scaned"/"confirmed"…），兼容旧数字 1~5。 */
    private fun parseQrStatus(data: JSONObject): Int {
        return when (val raw = data.opt("status")) {
            is Number -> raw.toInt()
            is String -> raw.trim().toIntOrNull() ?: when (raw.trim().lowercase()) {
                "new", "created" -> 1
                "scaned", "scanned" -> 2
                "confirmed", "confirm" -> 3
                "canceled", "cancelled" -> 4
                "expired" -> 5
                else -> 1.also { diagWarn("qr status unknown raw=$raw") }
            }
            else -> 1
        }
    }

    /** 扫码确认后完成登录：跟随 redirect（≤5 跳，仅 hongguoduanju.com）收 sessionid → 拉资料 → 存票据。 */
    fun finishQrLogin(ticket: QrTicket): Profile {
        val attempt = loginGeneration.get()
        var url = ticket.redirectUrl
        if (url.isEmpty()) throw AccountException("缺少确认跳转地址")
        diag("qr finish start host=${url.toHttpUrlOrNull()?.host}")
        for (hop in 0 until 5) {
            val parsed = url.toHttpUrlOrNull() ?: throw AccountException("跳转地址无效")
            if (!parsed.isHttps || !(parsed.host == "hongguoduanju.com" || parsed.host.endsWith(".hongguoduanju.com"))) {
                throw AccountException("跳转域不受支持", "SECURITY_BLOCKED")
            }
            val resp = http.newCall(
                Request.Builder().url(url)
                    .header("User-Agent", DESKTOP_UA)
                    .header("Referer", "https://hongguoduanju.com/")
                    .build()
            ).execute()
            val location = resp.header("Location")
            resp.close()
            if (location.isNullOrEmpty()) break
            diag("qr finish hop=$hop -> ${location.toHttpUrlOrNull()?.host}${location.toHttpUrlOrNull()?.encodedPath}")
            url = location
        }
        val sid = cookieValue("sessionid").ifEmpty { cookieValue("sessionid_ss") }
        diag("qr finish sidGot=${sid.isNotEmpty()} name=${cookieValue("sessionid_ss").isNotEmpty()} host=${cookieJar.loginHost}")
        if (sid.isEmpty()) throw AccountException("扫码未取得会话票据", "NO_SESSION")
        // 昵称权威来源 = 网页 SSR（passport info/v2 的账号级资料常是未初始化默认值「用户+数字」）
        var ssrName = ""
        var ssrAvatar = ""
        runCatching {
            val home = http.newCall(
                Request.Builder().url("https://hongguoduanju.com/")
                    .header("User-Agent", DESKTOP_UA)
                    .header("Referer", "https://hongguoduanju.com/")
                    .build()
            ).execute().use { it.body?.string().orEmpty() }
            ssrName = Regex("当前登录用户[：:]([^\"<]+)").find(home)?.groupValues?.get(1)?.trim().orEmpty()
            ssrAvatar = Regex("pc-profile__avatar-[A-Za-z0-9_]+\"><img src=\"([^\"]+)").find(home)?.groupValues?.get(1).orEmpty()
                .replace("&amp;", "&")   // HTML 实体还原，否则 query 签名参数对不上
                .replace("http://", "https://")
            diag("qr profile ssr name=$ssrName avatar=${ssrAvatar.isNotEmpty()} homeLen=${home.length}")
        }
        // passport 账号资料：uid 权威；头像仅在真实设置过时采用（mosaic-legacy 是未设置占位）
        val info = http.newCall(
            Request.Builder().url("https://hongguoduanju.com/passport/account/info/v2/")
                .header("User-Agent", DESKTOP_UA)
                .header("Referer", "https://hongguoduanju.com/")
                .build()
        ).execute().use { it.body?.string().orEmpty() }
        diag("qr finish info len=${info.length}")
        var uid = ""
        var passportName = ""
        var avatar = ""
        if (info.isNotBlank()) {
            val data = JSONObject(info).optJSONObject("data")
            uid = data?.optString("user_id_str").orEmpty().ifEmpty { data?.optString("user_id").orEmpty() }
            passportName = data?.optString("screen_name").orEmpty()
                .ifEmpty { data?.optString("name").orEmpty() }
                .ifEmpty { data?.optString("username").orEmpty() }
            avatar = data?.optString("avatar_url").orEmpty()
                .takeUnless { it.contains("mosaic-legacy") }
                .orEmpty()
        }
        val name = ssrName.ifEmpty { passportName }.ifEmpty { "红果用户" }
        // 头像：SSR 渲染的 src（官方默认图或真实头像）优先，passport 资料兜底（已滤 mosaic 占位）
        avatar = ssrAvatar.ifEmpty { avatar }
        // 落盘前查一次业务侧资料，只记日志不拦截
        verifyProfile()
        return saveAccount(uid, name, avatar, "qr", attempt)
    }

    // ---- 短信登录（api5-normal-lq passport 通道，签名 form POST） ----

    /** 发送验证码。@param phone E.164 或 11 位手机号。 */
    fun smsSendCode(phone: String) {
        val mobile = normalizePhone(phone)
        val form = "mobile=${xor05Hex(mobile)}" +
            "&account_sdk_source=app" +
            "&passport_support_flow=captcha%2Cverify" +
            "&mix_mode=1&auto_read=0&unbind_exist=34" +
            "&type=${xor05Hex("24")}"
        val payload = passportPost("/passport/mobile/send_code/v1/", form)
        val message = payload.optString("message")
        val errCode = payload.optJSONObject("data")?.optString("error_code").orEmpty()
        if (message != "success" || (errCode.isNotEmpty() && errCode != "0")) {
            val retry = payload.optJSONObject("data")?.optInt("retry_time", 0) ?: 0
            diagWarn("send_code rejected message=$message err=$errCode retry=$retry")
            throw AccountException(
                if (retry > 0) "发送太频繁，${retry}秒后重试" else "验证码发送失败：$message"
            )
        }
    }

    /** 验证码登录：成功存票据返回资料；遇短信上行 MFA 抛 [MfaRequiredException]。 */
    fun smsLogin(phone: String, code: String): Profile {
        val attempt = loginGeneration.get()
        val mobile = normalizePhone(phone)
        if (!code.matches(Regex("\\d{4,8}"))) throw AccountException("验证码格式无效")
        val form = "mobile=${xor05Hex(mobile)}" +
            "&code=${xor05Hex(code)}" +
            "&account_sdk_source=app" +
            "&passport_support_flow=captcha%2Cverify" +
            "&mix_mode=1"
        val payload = passportPost("/passport/mobile/sms_login/", form)
        return finishSmsLogin(payload, mobile, code, attempt)
    }

    /**
     * MFA 短信上行确认（对照 HGTV F0.O1.h：同接口重发，conf 键值展开回传 +
     * passport_mfa_retry_tag=1；conf 缺 sms_code_key 时用 [extraCode] 补）。
     * 用户用手机把 [MfaChallenge.smsContent] 发到 [MfaChallenge.channelMobile] 后调用。
     * 响应仍是 MFA 挑战时抛新的 [MfaRequiredException]（服务端可能更新短信内容）。
     */
    fun smsLoginMfa(phone: String, code: String, challenge: MfaChallenge, extraCode: String = ""): Profile {
        val attempt = loginGeneration.get()
        val mobile = normalizePhone(phone)
        val form = LinkedHashMap<String, String>()
        form["mobile"] = xor05Hex(mobile)
        form["code"] = xor05Hex(code)
        form["account_sdk_source"] = "app"
        form["passport_support_flow"] = "captcha,verify"
        form["mix_mode"] = "1"
        var hasSmsCodeKey = false
        try {
            val conf = JSONObject(challenge.rawConf)
            for (key in conf.keys()) {
                val value = conf.optString(key)
                if (value.isEmpty()) continue
                form[key] = if (key == "sms_code_key") xor05Hex(value) else value
                if (key == "sms_code_key") hasSmsCodeKey = true
            }
        } catch (_: Exception) {
            // conf 损坏：按字段直拼兜底
            if (challenge.smsCodeKey.isNotEmpty()) {
                form["sms_code_key"] = xor05Hex(challenge.smsCodeKey)
                hasSmsCodeKey = true
            }
            challenge.verifyTicket.takeIf { it.isNotEmpty() }?.let { form["verify_ticket"] = it }
            challenge.encryptUid.takeIf { it.isNotEmpty() }?.let { form["encrypt_uid"] = it }
        }
        form["passport_mfa_retry_tag"] = "1"
        if (!hasSmsCodeKey) form["sms_code_key"] = xor05Hex(extraCode)
        val payload = passportPost(
            "/passport/mobile/sms_login/",
            form.entries.joinToString("&") { (k, v) ->
                "$k=${java.net.URLEncoder.encode(v, "UTF-8")}"
            }
        )
        return finishSmsLogin(payload, mobile, code, attempt)
    }

    /**
     * sms_login 响应收口：MFA 挑战识别（O1.j 同款字段链）或完成登录。
     * 错误文案对齐官方 C0163h2.d：优先 description（error_code）；data 整个缺失时只回 message。
     * 会话票据缺失单独成句——服务端已受理但没下发 cookie，与「验证码错误」是两回事，
     * 用户按提示才能判断是重试还是换通道。
     */
    private fun finishSmsLogin(payload: JSONObject, mobile: String, code: String, attempt: Int): Profile {
        val data = payload.optJSONObject("data")
        val errCode = data?.optString("error_code").orEmpty().ifEmpty { payload.optString("error_code") }
        val description = data?.optString("description").orEmpty().ifEmpty { payload.optString("description") }
        if (data == null) {
            val message = payload.optString("message")
            diagWarn("sms_login no data topKeys=${payload.keys().asSequence().joinToString(",")} message=$message")
            throw AccountException(
                if (message.isEmpty() || message == "success") "账号服务返回的内容不完整，请稍后重试" else message,
                "NO_DATA"
            )
        }
        parseMfaChallenge(payload, data)?.let { throw MfaRequiredException(it) }
        if (errCode.isNotEmpty() && errCode != "0") {
            // 打 data 键名（不打值）：若服务端实际下发的是安全验证挑战而我们没识别成 MFA，
            // keys 里会出现 risk_info/verify 相关键名，这是「账号安全问题」假说的直接证据
            diagWarn("sms_login rejected err=$errCode desc=$description dataKeys=${data.keys().asSequence().joinToString(",")}")
            throw AccountException(
                description.ifEmpty { "验证失败，请检查验证码或稍后重试" } + "（$errCode）",
                "LOGIN_REJECTED:$errCode"
            )
        }
        val message = payload.optString("message")
        if (message.isNotEmpty() && message != "success") {
            diagWarn("sms_login verify failed desc=$description dataKeys=${data.keys().asSequence().joinToString(",")}")
            throw AccountException(
                description.ifEmpty { "验证失败，请检查验证码或稍后重试" },
                "VERIFY_FAILED"
            )
        }
        var uid = data.optString("user_id_str").ifEmpty { data.optString("user_id") }
        var name = data.optString("screen_name").ifEmpty { data.optString("name") }.ifEmpty { "红果用户" }
        var avatar = data.optString("avatar_url")
        val sid = cookieValue("sessionid").ifEmpty { cookieValue("sessionid_ss") }
        if (sid.isEmpty()) {
            // 官方 h() 的成功判定是「sessionid cookie 或 X-Tt-Token 二选一」；我们只认 cookie。
            // 若这里 token 有值而 cookie 没有（token-only 下发形态），日志能一眼辨出，届时再对齐放行链路
            // （不能简单把 token 并进 loggedIn 判据：passportPost 在被拒响应上也会滚收 token，会造成假登录）
            diagWarn("sms login no session cookie dataKeys=${data.keys().asSequence().joinToString(",")} tokenLen=${session.accountToken.length}")
            throw AccountException(
                if (session.accountToken.isNotEmpty()) {
                    "服务端仅下发了令牌票据（未发会话 Cookie），暂不支持该形态，请改用扫码登录"
                } else {
                    "会话建立失败：服务端未下发登录票据，请重试或改用扫码登录"
                },
                "NO_SESSION"
            )
        }
        // 落盘前查一次业务侧资料：拿到可用资料且本地缺失时补全；查不到不影响登录
        val verified = verifyProfile()
        if (verified != null && (uid.isEmpty() || name == "红果用户")) {
            uid = verified.uid.ifEmpty { uid }
            name = verified.name.ifEmpty { name }
            avatar = verified.avatar.ifEmpty { avatar }
        }
        return saveAccount(uid, name, avatar, "phone", attempt)
    }

    /** MFA 短信上行挑战（passport verify_center 下发的 mobile_up_sms_verify）。 */
    data class MfaChallenge(
        val encryptUid: String,
        val smsCodeKey: String,
        val logId: String,
        /** 用户发短信的目标号码。 */
        val channelMobile: String,
        /** 用户要发送的短信内容。 */
        val smsContent: String,
        val verifyTicket: String,
        val mobileTicket: String,
        val verifyScene: String,
        /** conf 原文（确认时键值展开回传）。 */
        val rawConf: String
    )

    class MfaRequiredException(val challenge: MfaChallenge) :
        IllegalStateException("该账号需要短信上行二次验证")

    /**
     * 从 sms_login 响应解析 MFA 挑战（对照 HGTV 1.3.8.4 C0163h2.j 全链：
     * verify_center_secondary_decision_conf 对象/字符串双形态（根级/data/verify_center）→
     * [findDecisionConfDeeply] 兜底递归扫描（键名含 decision_conf 或 risk_info，深度≤3）→
     * verify_ways 数组里 verify_way=mobile_up_sms_verify（conf 命中但 subtype 不匹配时也扫，官方同款）。
     * 非 MFA 响应返回 null。
     */
    private fun parseMfaChallenge(payload: JSONObject, data: JSONObject): MfaChallenge? {
        fun confOf(obj: JSONObject?): JSONObject? {
            if (obj == null) return null
            obj.optJSONObject("verify_center_secondary_decision_conf")?.let { return it }
            obj.optString("verify_center_secondary_decision_conf").takeIf { it.isNotEmpty() }?.let {
                return try {
                    JSONObject(it)
                } catch (_: Exception) {
                    null
                }
            }
            return null
        }

        var conf = confOf(payload) ?: confOf(data) ?: confOf(payload.optJSONObject("verify_center"))
            ?: findDecisionConfDeeply(data)
        if (conf != null && conf.optString("subtype") != "mobile_up_sms_verify") {
            // 官方 j() 同款：conf 命中但不是上行验证形态（如纯 risk_info 指纹）时，仍尝试 verify_ways
            conf = null
        }
        if (conf == null) {
            // 兜底：verify_ways 数组
            val ways = data.optJSONArray("verify_ways") ?: payload.optJSONArray("verify_ways")
            if (ways != null) {
                for (i in 0 until ways.length()) {
                    val w = ways.optJSONObject(i) ?: continue
                    if (w.optString("verify_way") == "mobile_up_sms_verify" &&
                        w.optString("channel_mobile").isNotEmpty() &&
                        w.optString("sms_content").isNotEmpty()
                    ) {
                        conf = w
                        break
                    }
                }
            }
        }
        if (conf == null) return null
        val channelMobile = conf.optString("channel_mobile")
        val smsContent = conf.optString("sms_content")
        if (channelMobile.isEmpty() || smsContent.isEmpty()) return null
        val logId = conf.optString("log_id").ifEmpty {
            conf.optJSONObject("event_params")?.optString("log_id").orEmpty()
        }.ifEmpty {
            conf.optJSONObject("extra_params")?.optString("log_id").orEmpty()
        }
        return MfaChallenge(
            encryptUid = conf.optString("encrypt_uid"),
            smsCodeKey = conf.optString("sms_code_key").ifEmpty {
                conf.optJSONObject("biz_params")?.optString("sms_code_key").orEmpty()
            },
            logId = logId,
            channelMobile = channelMobile,
            smsContent = smsContent,
            verifyTicket = conf.optString("verify_ticket").ifEmpty { conf.optString("ticket") },
            mobileTicket = conf.optString("mobile_ticket"),
            verifyScene = conf.optString("verify_scene").ifEmpty {
                conf.optString("passport_scene").ifEmpty { conf.optString("scene") }
            },
            rawConf = conf.toString()
        )
    }

    // ---- 导入通道（cookieStore.xml / sessionid / cookie 串） ----

    /**
     * 导入登录态，粘贴三种内容之一（对照 HGTV 1.3.6 L0.M0 + F0.AbstractC0133c）：
     * 1. 官方 App 的 cookieStore.xml 全文（TTNet 把 cookie 按 `https://snssdk.com/|name` 存
     *    shared_prefs，值是 TLV hex 编码的字符串数组）——取 snssdk.com 域、按白名单拼完整 cookie 串；
     * 2. 32 位十六进制 sessionid；
     * 3. 含 sessionid=... 的 cookie 串。
     * 导入即校验（拉资料失败不落盘）。
     */
    fun importSession(rawInput: String): Profile {
        val attempt = loginGeneration.get()
        val input = rawInput.trim()
        if (input.contains("<map") || input.contains("<string name=")) {
            importCookieStoreXml(input)
        } else {
            val sid = when {
                input.matches(Regex("^[0-9a-fA-F]{32}$")) -> input
                else -> Regex("sessionid(?:_ss)?=([0-9a-fA-F]{32})").find(input)?.groupValues?.get(1)
                    ?: throw AccountException("粘贴官方 App 的 cookieStore.xml 全文，或一个 sessionid")
            }
            putAccountCookie("sessionid", sid)
        }
        // 导入通道保持强校验：连资料都查不到，说明导入的登录态大概率已失效
        val profile = verifyProfile()
            ?: throw AccountException("登录态已失效或拉取资料失败（cookieStore.xml 要取最新的那一份）", "PROFILE_UNAVAILABLE")
        saveAccount(profile.uid, profile.name, profile.avatar, "import", attempt)
        return profile
    }

    /**
     * 解析官方 App 的 cookieStore.xml（[HongguoCookieStoreParser.parse]）：
     * 只收 snssdk.com 域条目，值经 TLV hex 解码。与 HGTV 一致不做 sid_guard 过期本地判定
     * （失效由资料拉取兜底报错）。
     */
    private fun importCookieStoreXml(xml: String) {
        val found = HongguoCookieStoreParser.parse(xml)
        for (name in HongguoCookieStoreParser.COOKIE_ORDER) found[name]?.let { putAccountCookie(name, it) }
    }

    private fun putAccountCookie(name: String, value: String) {
        cookieJar.put(QR_HOST, name, value)
    }

    /**
     * 给 query 填设备环境：**一律取运行设备真实值**（[HongguoEnv]，与注册/播放同源）。
     * 2026-11-24 之前这里硬编码 Redmi 25053RT47C / Android 16 / 1280*2772，同一个 device_id
     * 在注册、登录、播放三个接口上报三种自相矛盾的机型。
     */
    private fun applyDeviceEnv(q: MutableMap<String, String>) {
        q["device_brand"] = HongguoEnv.deviceBrand
        q["device_platform"] = "android"
        q["device_type"] = HongguoEnv.deviceType
        q["dpi"] = HongguoEnv.dpi
        q["os"] = "android"; q["os_api"] = HongguoEnv.osApi; q["os_version"] = HongguoEnv.osVersion
        q["resolution"] = HongguoEnv.resolution
        q["ssmix"] = "a"
    }

    /**
     * 落盘前查一次红果业务侧资料:走与云同步相同的登录态通道(完整签名 + Cookie + x-tt-token),
     * 票据取「CookieJar 优先、其次已保存的」——此刻新票据还没落盘,只在 jar 里。
     *
     * 只用来补全资料和留诊断日志,**不拦截登录**:2026-12-10 实测旧形态请求(版本 73532、lq 域名、
     * 仅基础签名)拿到的 data 没有 biz_user_id 也没有 user_id,按拒绝处理把扫码登录整个拦死。
     * 该接口的真实返回结构尚未经真网确认,确认前任何结论都只记日志
     * (看 `profile verify <结论> … keys=…` 这条日志确认结构后,再决定是否开启对未开通账号的拦截)。
     *
     * @return 可用的资料;null = 请求失败或没有明确结论。
     */
    fun verifyProfile(): Profile? {
        val sid = cookieValue("sessionid").ifEmpty { cookieValue("sessionid_ss") }
            .ifEmpty { session.accountCookies["sessionid"].orEmpty() }
        if (sid.isEmpty()) {
            diagWarn("profile verify skipped: no sessionid")
            return null
        }
        val cookies = LinkedHashMap<String, String>()
        HongguoCookieStoreParser.COOKIE_ORDER.forEach { name ->
            (cookieValue(name).ifEmpty { session.accountCookies[name].orEmpty() })
                .takeIf { it.isNotEmpty() }?.let { cookies[name] = it }
        }
        if (cookies["sessionid"].isNullOrEmpty()) cookies["sessionid"] = sid
        // 新账号的 x-tt-token 只认 jar 里的;session 里存的是上一个账号的,不能带
        val token = cookieValue("x-tt-token").takeIf { it.length >= 99 }
        var payload: JSONObject? = null
        for (attempt in 1..2) {
            try {
                payload = client.authGet(
                    "/reading/user/info/v1/", emptyMap(), accountCookies = cookies, accountToken = token
                )
                break
            } catch (e: Exception) {
                diagWarn("profile verify request failed attempt=$attempt err=${e.javaClass.simpleName}: ${e.message}")
                if (attempt == 1) Thread.sleep(1500)
            }
        }
        val data = payload?.optJSONObject("data")
        val result = HongguoProfileVerify.classify(data)
        if (result.reason == HongguoProfileVerify.REASON_OK) {
            diag("profile verify ok uidLen=${result.profile?.uid?.length} keys=${HongguoProfileVerify.keyNames(data)}")
        } else {
            diagWarn("profile verify ${result.reason} isLogin=${data?.opt("is_login")} keys=${HongguoProfileVerify.keyNames(data)}")
        }
        return result.profile
    }

    // ---- 票据存取 ----

    private fun saveAccount(uid: String, name: String, avatar: String, method: String, attempt: Int): Profile {
        // 落盘前核对登录代次：期间若发生登出 / 关闭登录弹窗 / 另一次登录已成功，放弃这次落盘
        if (loginGeneration.get() != attempt) {
            diagWarn("login cancelled: attempt=$attempt now=${loginGeneration.get()} method=$method")
            throw AccountException("账号状态已变化，已取消这次登录", "LOGIN_CANCELLED")
        }
        // 重新登录成功：清掉「登录态已过期」标记
        session.sessionExpired = false
        // 登录域优先（snapshot 内已按 cookieJar.loginHost 排序）：跨域同名 cookie
        // 取本次登录写入的那份，避免先扫码再短信登录时读到旧票据
        val cookies = HashMap(cookieJar.snapshot())
        session.accountCookies = cookies
        session.loginMethod = method
        // x-tt-token 第二票据（passport Set-Cookie 下发；请求 header 随带+响应滚动续期，对照 HGTV H0/b.java）
        cookies["x-tt-token"]?.takeIf { it.length >= 99 }?.let { session.accountToken = it }
        // sid_guard 过期解析（AbstractC0133c.b：`<uid>|<登录ts>|<有效秒>|...`，%7C 解码）
        cookies["sid_guard"]?.let { guard ->
            val parts = guard.replace("%7C", "|").split("|")
            if (parts.size >= 3) {
                val ts = parts[1].toLongOrNull()
                val ttl = parts[2].toLongOrNull()
                if (ts != null && ttl != null) session.accountExpires = ts + ttl
            }
        }
        val profile = Profile(uid, name, avatar)
        session.profile = JSONObject()
            .put("uid", uid).put("name", name).put("avatar", avatar)
            .toString()
        // 这次登录已成功：作废其余在途尝试
        loginGeneration.incrementAndGet()
        return profile
    }

    fun storedProfile(): Profile? {
        val raw = session.profile ?: return null
        if (session.accountCookies["sessionid"].isNullOrEmpty()) return null
        return try {
            val obj = JSONObject(raw)
            Profile(obj.optString("uid"), obj.optString("name"), obj.optString("avatar"))
        } catch (_: Exception) {
            null
        }
    }

    /** 退出：清账号票据（设备身份保留，对照 Go logout 语义）。
     *  票据全部走 Session 持久 setter，赋空即落盘清除——含 x-tt-token/expires/beat，
     *  否则 Client/Sync 的 x-tt-token 注入会在登出后仍带旧票据发请求。 */
    fun logout() {
        // 作废在途登录：防止登出后被旧票据覆盖
        loginGeneration.incrementAndGet()
        // 登出后是未登录态，不是「已过期」态
        session.sessionExpired = false
        session.accountCookies = mutableMapOf()
        session.profile = null
        session.loginMethod = ""
        session.accountToken = ""
        session.accountExpires = 0L
        session.lastBeatAt = 0L
        cookieJar.clear()
    }

    // ---- passport form POST（签名 + passport 头） ----

    /**
     * passport 通道专用 client：与 [http] 共用同一个 [cookieJar]。
     * sms_login 的成功会话走 Set-Cookie 下发（HGTV C0163h2/Y.java 实证），
     * 没有 jar 时服务端票据全丢，收口必然读不到 sessionid（issue#139）。
     */
    private val http2: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .cookieJar(cookieJar)
            .build()
    }

    private fun passportPost(path: String, form: String): JSONObject {
        // 设备须已注册（未注册的 device_id 会被 Passport 拒）
        if (!session.registered) {
            throw AccountException("设备身份未注册，请稍后重试")
        }
        val q = TreeMap<String, String>()
        q["ac"] = "wifi"; q["aid"] = "8662"; q["app_name"] = "novelread"
        q["channel"] = "update_64"
        applyDeviceEnv(q)
        q["device_id"] = session.deviceId
        q["iid"] = session.installId
        q["cdid"] = session.cdid
        q["openudid"] = session.openUdid
        q["language"] = "zh"; q["manifest_version_code"] = "73532"
        q["host_abi"] = "arm64-v8a"; q["dragon_device_type"] = "phone"
        q["pv_player"] = "73532"; q["compliance_status"] = "0"
        q["need_personal_recommend"] = "1"; q["player_so_load"] = "1"
        q["is_android_pad_screen"] = "0"
        q["update_version_code"] = "73532"; q["version_code"] = "73532"
        q["version_name"] = "7.3.5.32"
        val raw = form.toByteArray(Charsets.UTF_8)
        val signed = HongguoCrypto.signRequest(
            q, raw, System.currentTimeMillis(), session.deviceId,
            targetBranch = 2, version = "7.3.5.32"
        )
        val text = http2.newCall(
            Request.Builder()
                .url("https://$PASSPORT_HOST$path?${signed.query}")
                .post(raw.toRequestBody("application/x-www-form-urlencoded; charset=UTF-8".toMediaType()))
                .header("User-Agent", HongguoDeviceRegister.USER_AGENT)
                .header("Accept", "application/json")
                .apply { signed.headers.forEach { (k, v) -> header(k, v) } }
                .header("Passport-Sdk-Version", "5051452")
                .header("X-Vc-Bdturing-Sdk-Version", "4.0.3.cn")
                .header("Lc", "101")
                .header("Sdk-Version", "2")
                .header("X-SS-DP", "8662")
                .header("X-XS-From-Web", "0")
                .apply {
                    // store-region 回传（官方 l() 同款：收到的 Set-Cookie 原样随头回去，服务端就近路由）
                    cookieJar.value("store-region").takeIf { it.isNotEmpty() }?.let { header("X-Tt-Store-Region", it) }
                    cookieJar.value("store-region-src").takeIf { it.isNotEmpty() }?.let { header("X-Tt-Store-Region-Src", it) }
                }
                .build()
        ).execute().use { resp ->
            // x-tt-token 第二票据（HGTV H0/Y.java case2 同款：响应头 >=99 字符直接收，
            // 每次 passport 响应滚动续期；saveAccount 里只处理 cookie 形态的兜底）
            resp.headers.values("X-Tt-Token").firstOrNull()?.takeIf { it.length >= 99 }?.let {
                session.accountToken = it
                diag("passport X-Tt-Token len=${it.length}")
            }
            val body = resp.body?.string().orEmpty()
            diag(
                "passport resp path=$path http=${resp.code} len=${body.length} " +
                    "sidGot=${cookieValue("sessionid").isNotEmpty() || cookieValue("sessionid_ss").isNotEmpty()}"
            )
            if (body.isBlank() && !resp.isSuccessful) {
                throw AccountException("登录接口无响应（HTTP ${resp.code}）", "HTTP_${resp.code}")
            }
            body
        }
        if (text.isBlank()) throw AccountException("登录接口无响应（空响应体）", "EMPTY_BODY")
        return JSONObject(text)
    }

    // ---- 工具 ----

    /**
     * 诊断双通道：[Log.d] 在 debug 包 logcat 恒可见（release 被 R8 `-assumenosideeffects`
     * 连字符串常量一起剥除，issue#139 排查时报告人因此误判「修复没进包」）；[AppLog.d] 在
     * release 开「日志记录」后进内存缓冲，局域网导出可读。passport/扫码登录的诊断锚点一律走这里。
     */
    private fun diag(message: String) {
        Log.d("Hongguo", message)
        AppLog.d("Hongguo", message)
    }

    /** [diag] 的告警级：登录被拒 / 票据缺失等失败分支必打。 */
    private fun diagWarn(message: String) {
        Log.w("Hongguo", message)
        AppLog.w("Hongguo", message)
    }

    /** E.164 或 11 位号 → +86XXXXXXXXXXX。 */
    private fun normalizePhone(phone: String): String {
        val digits = phone.filter { it.isDigit() }
        return when {
            digits.length == 11 && !phone.startsWith("+") -> "+86$digits"
            phone.startsWith("+") -> "+$digits"
            else -> throw AccountException("手机号格式无效")
        }
    }

    /** 每字节 XOR 0x05 后 hex（对照 Go passport_client.go mobileCode）。 */
    private fun xor05Hex(value: String): String {
        val sb = StringBuilder(value.length * 2)
        for (b in value.toByteArray(Charsets.UTF_8)) {
            val v = (b.toInt() and 0xFF) xor 0x05
            sb.append("%02x".format(v))
        }
        return sb.toString()
    }

    private companion object {
        /** passport 域：短信登录接口 host，也是短信通道的 cookie 落盘域。 */
        const val PASSPORT_HOST = "api5-normal-lq.fqnovel.com"

        /** 网页扫码/导入通道的 cookie 域。 */
        const val QR_HOST = "hongguoduanju.com"

        const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
    }
}

/**
 * sms_login 兜底挑战扫描（对照 HGTV 1.3.8.4 C0163h2.e：深度 ≤3 递归找键名含 `decision_conf`
 * 或等于 `risk_info` 的值，对象/字符串 JSON 双形态）。
 * 服务端的风控/验证挑战载荷位置不固定（data 直接放、嵌在子对象里、或换 decision_conf 前缀键名），
 * 只认 verify_center_secondary_decision_conf 单键会漏接，漏接会把挑战当错误显示给用户
 * （issue#139「账号安全问题」假说的对齐修复）。返回 null = 没扫到。
 */
internal fun findDecisionConfDeeply(data: JSONObject, depth: Int = 0): JSONObject? {
    if (depth > 3) return null
    for (key in data.keys().asSequence()) {
        if (key.contains("decision_conf") || key == "risk_info") {
            data.optJSONObject(key)?.let { return it }
            val raw = data.optString(key)
            if (raw.isNotEmpty()) {
                runCatching { JSONObject(raw) }.getOrNull()?.let { return it }
            }
        }
    }
    for (key in data.keys().asSequence()) {
        val child = data.optJSONObject(key) ?: continue
        findDecisionConfDeeply(child, depth + 1)?.let { return it }
    }
    return null
}

/**
 * 官方 App cookieStore.xml 解析（对照 HGTV 1.3.6 L0.M0 + F0.AbstractC0133c）。
 * xml 形态：`<string name="https://snssdk.com/|cookie名">hex编码的字符串数组</string>`，
 * 值为 TLV 序列化（'t' + 2 字节 BE 长度 + 可打印 ASCII payload），cookie 名的下一项即值。
 */
internal object HongguoCookieStoreParser {

    /** cookie 拼串白名单与顺序（HGTV AbstractC0133c.f1871a，16 项）。 */
    val COOKIE_ORDER = listOf(
        "sessionid", "sessionid_ss", "sid_tt", "uid_tt", "uid_tt_ss", "d_ticket",
        "sid_guard", "session_tlb_tag", "store-region", "store-region-src",
        "install_id", "n_mh", "odin_tt", "ttreq", "passport_csrf_token",
        "passport_csrf_token_default"
    )

    /** 解析：只收 snssdk.com 域条目；无 sessionid/sessionid_ss 抛错。 */
    fun parse(xml: String): Map<String, String> {
        val found = LinkedHashMap<String, String>()
        val entry = Regex("<string name=\"(https?://[^\"]+?)/\\|([^\"]+)\">([^<]*)</string>")
        for (m in entry.findAll(xml)) {
            val host = m.groupValues[1]
                .removePrefix("http://").removePrefix("https://").removeSuffix("/")
            if (host != "snssdk.com") continue
            val name = m.groupValues[2]
            val value = decodeTlvCookieValue(m.groupValues[3], name) ?: continue
            found[name] = value
        }
        if (found["sessionid"].isNullOrEmpty() && found["sessionid_ss"].isNullOrEmpty()) {
            throw HongguoAccount.AccountException("没解析到 sessionid，请确认是官方 App 的 cookieStore.xml")
        }
        return found
    }

    /** TTNet cookieStore 值解码：hex 字节流里扫 't' + len16(BE) + ASCII payload 的字符串数组，取 name 的下一项。 */
    fun decodeTlvCookieValue(raw: String, name: String): String? {
        if (raw.isEmpty() || raw.length % 2 != 0) return null
        if (!Regex("^[0-9a-fA-F]+$").matches(raw)) return null
        return try {
            val bytes = ByteArray(raw.length / 2) {
                Integer.parseInt(raw.substring(it * 2, it * 2 + 2), 16).toByte()
            }
            val parts = ArrayList<String>()
            var i = 0
            while (i < bytes.size - 2) {
                val len = ((bytes[i + 1].toInt() and 0xFF) shl 8) or (bytes[i + 2].toInt() and 0xFF)
                if (bytes[i] == 0x74.toByte() && len in 1 until 2049 && i + 3 + len <= bytes.size) {
                    val payload = bytes.copyOfRange(i + 3, i + 3 + len)
                    if (payload.all { it in 32..126 }) {
                        parts.add(String(payload, Charsets.UTF_8))
                        i += len + 3
                        continue
                    }
                }
                i++
            }
            val idx = parts.indexOf(name)
            if (idx >= 0 && idx + 1 < parts.size) parts[idx + 1] else null
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * 账号 cookie 容器（OkHttp CookieJar）：按请求 host 分桶保存 Set-Cookie，扫码域与
 * passport 域共用。
 *
 * [loginHost] 记录最近一次写入会话票据的 host。两个域可能各有一份同名 `sessionid`
 * （同一进程里先扫码再短信登录），取值与落盘都优先它，否则 ConcurrentHashMap 的遍历
 * 顺序会让收口读到上一条登录的旧票据。纯 JVM 实现（不依赖 android.util.Log），可直接单测。
 */
/**
 * 全红果共享的单例 cookie 容器：账号通道（扫码/短信/导入）与设备注册响应灌入共用。
 * 官方是全局收集+按 Domain 匹配回发（HGTV Y.java case2 单 map 同语义），
 * 分散在各 client 的私有实例会造成跨域 cookie 互不可见（1202 根因之一）。
 */
internal object HongguoCookieJarHolder {
    val jar: HongguoCookieJar = HongguoCookieJar()
}

internal class HongguoCookieJar : CookieJar {

    private val store = ConcurrentHashMap<String, MutableMap<String, Cookie>>()

    @Volatile
    var loginHost: String = ""
        private set

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        val map = store[url.host] ?: ConcurrentHashMap<String, Cookie>().also { store[url.host] = it }
        val now = System.currentTimeMillis()
        for (c in cookies) {
            if (c.expiresAt == 0L || (c.expiresAt in 1 until now)) map.remove(c.name) else map[c.name] = c
        }
        // 会话票据落到哪个 host，该 host 即为本次登录域
        if (cookies.any { (it.name == "sessionid" || it.name == "sessionid_ss") && it.expiresAt > now }) {
            loginHost = url.host
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        // 标准 Cookie 语义：Domain=.fqnovel.com 的 cookie 匹配任意 *.fqnovel.com 请求。
        // 旧实现按 url.host 精确取桶——设备注册（log5-applog）下发的设备级 cookie 不会随
        // 短信登录（api5-normal-lq）回发，passport 收不到设备 cookie 触发风控（issue#139
        // 报告人复现 1202；tsukiyo 实证「不带 cookie 回 1202」同款）。同名跨域以登录域优先。
        val loginMap = loginHost.takeIf { it.isNotEmpty() }?.let { store[it] }
        val out = LinkedHashMap<String, Cookie>()
        loginMap?.values?.forEach { c -> if (c.matches(url)) out.putIfAbsent(c.name, c) }
        for ((_, m) in store) {
            if (m === loginMap) continue
            m.values.forEach { c -> if (c.matches(url)) out.putIfAbsent(c.name, c) }
        }
        return out.values.toList()
    }

    /** 取 cookie 值：登录域优先，其它域兜底。 */
    fun value(name: String): String {
        store[loginHost]?.get(name)?.value?.takeIf { it.isNotEmpty() }?.let { return it }
        return store.values.firstNotNullOfOrNull { it[name]?.value } ?: ""
    }

    /** 落盘快照：登录域先入，其它域只补缺失的 name（跨域同名以本次登录为准）。 */
    fun snapshot(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val maps = ArrayList<MutableMap<String, Cookie>>()
        store[loginHost]?.let { maps.add(it) }
        for ((host, map) in store) if (host != loginHost) maps.add(map)
        for (map in maps) {
            for ((name, cookie) in map) if (!out.containsKey(name)) out[name] = cookie.value
        }
        return out
    }

    /**
     * 导入/注册响应通道直接写入（没有 OkHttp 自动 jar 可走）；sessionid 即视为本次登录域。
     * [domain] 非空时按该域存储（跨子域匹配，如注册响应的 Domain=.fqnovel.com 设备 cookie），
     * 缺省 host-only（只在同 host 请求回发）。
     */
    fun put(host: String, name: String, value: String, domain: String? = null) {
        val map = store[host] ?: ConcurrentHashMap<String, Cookie>().also { store[host] = it }
        val builder = Cookie.Builder().name(name).value(value).path("/")
        if (domain != null) builder.domain(domain) else builder.domain(host)
        map[name] = builder.build()
        if (name == "sessionid" || name == "sessionid_ss") loginHost = host
    }

    fun clear() {
        store.clear()
        loginHost = ""
    }
}
