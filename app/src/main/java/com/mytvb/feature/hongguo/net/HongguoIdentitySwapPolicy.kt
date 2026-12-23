package com.mytvb.feature.hongguo.net

import org.json.JSONArray

/**
 * 红果身份拉黑换号策略（纯函数，无 Android 依赖，可单测）。
 *
 * 背景（2026-12-15 MuMu 实证）：player/v1 限流 = HTTP 200 + 空 body 业务级软风控，
 * 身份被拉黑后修复签名无效——覆盖安装（旧身份保留）恒 len=0，卸载重装（全新身份）即
 * PASS。200 空 body 对「用过的设备」是**设备级拉黑**（非 IP 级），退避等待救不了已
 * 被标记的身份（3→6→12→24→30 分钟退避里永不解封）。对策（2026-12-23 自由化，参照
 * openhongguo/MyDouyin「空 body 即刻换全新身份、无长退避」的自愈模型）：[TRIGGER_STREAK]
 * 次空 body 即判定身份拉黑 → 换**全新随机身份**（不带任何旧 ID 继承——继承等于把
 * 黑名单带过去，与 101000 的「设备换号继承链」是两个场景）→ 重置熔断 → 立即重试一次。
 *
 * 防风暴：[WINDOW_MS] 内换号至多 [MAX_SWAPS_PER_WINDOW] 次（防注册请求风暴的护栏，
 * 非退避语义），超限回普通指数退避熔断，不再触发换号。换号时间戳持久化在
 * HongguoSession（跨进程有效，格式跨版本兼容——旧版存 ≤3 个 stamp 升级后仍可继续换）。
 * 防密集重发语义不变：换号成功后清零熔断并只立即重试一次，新身份再空则退避表从头涨。
 *
 * 计数口径（写死规格）：仅「HTTP 200 + Content-Length 0 / 空 body」计入拉黑计数；
 * 限流业务码（100/101143/101144）、4xx、网络错误、超时一律不计。
 */
internal object HongguoIdentitySwapPolicy {

    /** 连续空 body 触发换号的阈值：1 次 = 单次空 body 即判设备级拉黑（换号是唯一
     *  自愈手段，等退避不解封；防密集重发由「换号后只立即重试一次」保证）。 */
    const val TRIGGER_STREAK = 1

    /** 防打环窗口：24 小时。 */
    const val WINDOW_MS: Long = 24L * 60 * 60 * 1000

    /** 窗口内换号上限：30 次（防注册请求风暴；用尽回普通熔断退避）。 */
    const val MAX_SWAPS_PER_WINDOW = 30

    /** 连续空 body（拉黑）计数是否达到换号触发线。 */
    fun shouldTriggerSwap(blackStreak: Int): Boolean = blackStreak >= TRIGGER_STREAK

    /** 裁掉窗口外（含非法非正）时间戳，只保留 [WINDOW_MS] 内的记录。 */
    fun prune(stamps: List<Long>, now: Long): List<Long> =
        stamps.filter { it > 0 && now - it < WINDOW_MS }

    /** 24h 窗口内是否还允许换号。 */
    fun canSwap(stamps: List<Long>, now: Long): Boolean =
        prune(stamps, now).size < MAX_SWAPS_PER_WINDOW

    /** 窗口内已换号次数（日志 n/3 用）。 */
    fun swapCount(stamps: List<Long>, now: Long): Int = prune(stamps, now).size

    /** 持久化序列化（JSON 数组字符串）。 */
    fun toJson(stamps: List<Long>): String = stamps.joinToString(",", "[", "]")

    /** 反序列化：损坏/非数组/含非法项的输入按可解析子集回收，整体异常返回空表
     *  （计数丢失只影响防打环窗口，最坏多换几次，不影响播放正确性）。 */
    fun fromJson(raw: String?): List<Long> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                arr.optLong(i, 0L).takeIf { it > 0 }
            }
        }.getOrDefault(emptyList())
    }
}
