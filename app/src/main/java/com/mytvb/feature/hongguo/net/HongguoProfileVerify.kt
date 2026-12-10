package com.mytvb.feature.hongguo.net

import org.json.JSONObject

/**
 * 红果业务侧资料(`/reading/user/info/v1/` 响应的 data)校验结论。
 * 参考 MyDouyin internal/hg/account.go 的 fetchProfile:
 * - biz_user_id 有值 → [REASON_OK](资料可用);
 * - biz_user_id 为空而 user_id 有值 → [REASON_NOT_PROVISIONED](该账号尚未在官方 App 初始化资料);
 * - 两者皆空 / data 为空 → [REASON_INCONCLUSIVE];is_login 明确为 false → [REASON_NOT_LOGGED_IN]。
 *
 * 除 OK 外的结论目前只用于诊断日志,不得据此拒绝登录(2026-12-10 教训:接口返回结构未经真网确认时
 * 按拒绝处理会把登录整个拦死)。
 */
internal object HongguoProfileVerify {

    data class Result(val profile: HongguoAccount.Profile?, val reason: String)

    const val REASON_OK = "ok"
    const val REASON_NOT_PROVISIONED = "not_provisioned"
    const val REASON_NOT_LOGGED_IN = "not_logged_in"
    const val REASON_INCONCLUSIVE = "inconclusive"

    /** 响应 data 的键名清单(诊断日志用;不打印值)。 */
    fun keyNames(data: JSONObject?): String =
        data?.keys()?.asSequence()?.joinToString(",") ?: ""

    /** 仅当 is_login 字段存在且明确为 false / 0 才判未登录;字段缺失不判。 */
    fun isLoginFalse(data: JSONObject): Boolean = when (val v = data.opt("is_login")) {
        is Boolean -> !v
        is Number -> v.toInt() == 0
        is String -> v.trim() == "false" || v.trim() == "0"
        else -> false
    }

    /** 账号 id 归一:空白、"0"、"null"(org.json 对 JSON null 的 optString 结果)一律视为空。 */
    fun cleanId(value: String?): String =
        value.orEmpty().trim().takeUnless { it.isEmpty() || it == "0" || it == "null" }.orEmpty()

    fun classify(data: JSONObject?): Result {
        if (data == null) return Result(null, REASON_INCONCLUSIVE)
        if (isLoginFalse(data)) return Result(null, REASON_NOT_LOGGED_IN)
        val bizUserId = cleanId(data.optString("biz_user_id"))
        val userId = cleanId(
            data.optString("user_id_str").ifEmpty { data.optString("user_id") }.ifEmpty { data.optString("uid") }
        )
        val name = data.optString("user_name").ifEmpty { "红果用户" }
        val avatar = data.optString("avatar_url").ifEmpty { data.optString("expand_avatar_url") }
        if (bizUserId.isNotEmpty()) return Result(HongguoAccount.Profile(bizUserId, name, avatar), REASON_OK)
        if (userId.isNotEmpty()) return Result(null, REASON_NOT_PROVISIONED)
        return Result(null, REASON_INCONCLUSIVE)
    }
}
