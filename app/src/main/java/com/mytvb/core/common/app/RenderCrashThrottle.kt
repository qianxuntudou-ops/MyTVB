package com.mytvb.core.common.app

/**
 * WebView 渲染进程异常退出的限次器：时间窗口内次数达到上限后不再自动重建，
 * 交给宿主退出页面，避免同一页面在崩溃循环里反复重建。
 *
 * 纯逻辑、不依赖 Android，时间由调用方传入（页面里传 SystemClock.elapsedRealtime()）。
 */
class RenderCrashThrottle(
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val maxRebuilds: Int = DEFAULT_MAX_REBUILDS,
) {
    private var windowStartMs = 0L
    private var crashes = 0

    /** 记一次渲染进程异常退出；返回 true = 仍可自动重建，false = 已达上限 */
    fun record(nowMs: Long): Boolean {
        if (crashes == 0 || nowMs - windowStartMs > windowMs) {
            windowStartMs = nowMs
            crashes = 0
        }
        crashes++
        return crashes <= maxRebuilds
    }

    private companion object {
        const val DEFAULT_WINDOW_MS = 30_000L
        const val DEFAULT_MAX_REBUILDS = 2
    }
}
