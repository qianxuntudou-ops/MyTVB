package com.mytvb.feature.hongguo.net

import org.json.JSONObject

/**
 * 账号接口限流（响应 code=100）后的上报冷却策略（参考 MyDouyin internal/hg/account.go 的 reportCooldown*）：
 * 服务端在 data.min_ban_time 给出等待秒数，钳制到 [COOLDOWN_MIN_MS, COOLDOWN_MAX_MS]；取不到用默认值。
 */
internal object HongguoReportCooldown {
    const val COOLDOWN_MIN_MS = 30_000L
    const val COOLDOWN_MAX_MS = 600_000L
    const val COOLDOWN_DEFAULT_MS = 90_000L
    const val RATE_LIMITED_CODE = "100"

    private val MIN_BAN_TIME = Regex("\"?min_ban_time\"?\\s*[:=]\\s*(\\d+)")

    /** 从账号接口响应原文里取服务端要求的等待秒数；取不到或非正数返回 0。先看 JSON 的 data.min_ban_time，再按正则兜底（兼容写在 message 里）。 */
    fun parseMinBanTimeSec(rawBody: String?): Long {
        if (rawBody.isNullOrBlank()) return 0L
        val fromJson = runCatching {
            JSONObject(rawBody).optJSONObject("data")?.let { data ->
                when (val v = data.opt("min_ban_time")) {
                    is Number -> v.toLong()
                    is String -> v.trim().toLongOrNull() ?: 0L
                    else -> 0L
                }
            } ?: 0L
        }.getOrDefault(0L)
        if (fromJson > 0) return fromJson
        return MIN_BAN_TIME.find(rawBody)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
    }

    /** 本次冷却时长：服务端给了就按秒数换算并钳制，否则用默认值。 */
    fun cooldownMs(minBanTimeSec: Long): Long {
        if (minBanTimeSec <= 0L) return COOLDOWN_DEFAULT_MS
        return (minBanTimeSec * 1000L).coerceIn(COOLDOWN_MIN_MS, COOLDOWN_MAX_MS)
    }
}
