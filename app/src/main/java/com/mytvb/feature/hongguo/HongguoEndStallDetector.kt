package com.mytvb.feature.hongguo

/**
 * 红果「片尾不发结束事件」卡死判定（纯逻辑，便于单测）。
 *
 * 背景：红果播放器靠 Player.STATE_ENDED 触发自动连播下一集；部分解码器在片尾不发结束事件，
 * 播放头停在离结尾极近的位置不动，STATE_ENDED 永远不来，表现为卡在片尾不连播。
 * 宿主每秒轮询时调用 [onTick]，以「已在片尾窗口内且播放头静止足够久」判定为已播完。
 *
 * 判定：[playing] 为 true、时长不小于 [minDurationMs]、位置进入结尾 [endWindowMs] 毫秒窗口后，
 * 播放位置连续 [stallTimeoutMs] 毫秒不变即触发；同一集只触发一次，换集/换源时调用 [reset]。
 * 前提不满足（未在播 / 时长过短 / 不在片尾窗口）或位置仍在变化时清零计时，从头再数；
 * 首次进入片尾窗口的那一轮只记基线、不判超时。
 */
internal class HongguoEndStallDetector(
    private val endWindowMs: Long = DEFAULT_END_WINDOW_MS,
    private val stallTimeoutMs: Long = DEFAULT_STALL_TIMEOUT_MS,
    private val minDurationMs: Long = DEFAULT_MIN_DURATION_MS
) {

    /** 本集是否已触发过「已播完」（触发后一直返回 false，直到 [reset]）。 */
    private var fired = false

    /** 本轮静止的起始时刻；-1 表示当前没有在计时。 */
    private var stallStartMs = -1L

    /** 上一轮的播放位置；-1 表示尚无基线（不在片尾窗口或刚清零）。 */
    private var lastPositionMs = -1L

    /** 换集 / 换源时调用，清零计时与「已触发」标记。 */
    fun reset() {
        fired = false
        stallStartMs = -1L
        lastPositionMs = -1L
    }

    /**
     * 每次轮询上报。返回 true 表示可判定为「已播完」，同一集只返回一次 true。
     * [positionMs] 当前播放位置；[durationMs] 总时长；[playing] 调用方给的「用户期望正在播放」
     * （如 playWhenReady 且状态为 READY）；[nowMs] 当前时刻（SystemClock 或任意单调毫秒）。
     * playing=false、时长过短、不在片尾窗口、位置发生变化时清零计时。
     */
    fun onTick(positionMs: Long, durationMs: Long, playing: Boolean, nowMs: Long): Boolean {
        if (fired) return false
        // 检测前提不满足：未在播 / 时长过短 / 还没进片尾窗口 → 清零计时
        if (!playing || durationMs < minDurationMs || positionMs < durationMs - endWindowMs) {
            stallStartMs = -1L
            lastPositionMs = -1L
            return false
        }
        // 首次进入片尾窗口（或播放头仍在变化）：记下新基线，该轮不判超时
        if (lastPositionMs < 0L || positionMs != lastPositionMs) {
            lastPositionMs = positionMs
            stallStartMs = nowMs
            return false
        }
        // 位置没动：满 [stallTimeoutMs] 判播完，同一集只触发一次
        if (nowMs - stallStartMs >= stallTimeoutMs) {
            fired = true
            return true
        }
        return false
    }

    companion object {
        /** 默认：结尾 500ms 内算片尾，静止 1.5s 判播完，短于 2s 的片不判。 */
        const val DEFAULT_END_WINDOW_MS = 500L
        const val DEFAULT_STALL_TIMEOUT_MS = 1500L
        const val DEFAULT_MIN_DURATION_MS = 2_000L
    }
}
