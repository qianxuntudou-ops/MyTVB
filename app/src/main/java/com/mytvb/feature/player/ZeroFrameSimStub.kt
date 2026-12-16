package com.mytvb.feature.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.mytvb.BuildConfig
import com.mytvb.core.common.log.AppLog
import androidx.media3.common.MediaItem

/**
 * 起播零帧模拟桩（issue#196 验证工具，仅 debug 构建）。
 *
 * 动机：MuMu 等正常设备解码器总能出帧，「起播零帧」救援链（55f0610：READY arm 宽限 →
 * ≈10s 判停摆 → 原地重建①② → ≈30s 第二层换编码/降档）自然触发不了。本桩模拟报告人
 * 设备（S905L 竖屏 4K HEVC init 成功但零出帧零报错）的表象：
 *
 * 1. 吞首帧渲染回调（MyPlayerView 的 Player.Listener.onRenderedFirstFrame 开头短路）——
 *    宿主的 videoFrameHeartbeat.onFirstFrameRendered / viewModel.onPlaybackFirstFrame
 *    都不会发生，宽限模式保持、playbackHasReachedFirstFrame 不置位；
 * 2. 冻结帧心跳看到的渲染帧数（VideoFrameHeartbeat 每拍把 renderedOutputBufferCount
 *    按 0 报给停摆检测）——MuMu 上解码器真实计数照涨，不冻结则停摆判定永不触发。
 *
 * 音频 / STATE_READY / 播放位置完全不受影响：真实复现「解码器静默零输出、时钟正常走」。
 *
 * 注入与放行：
 * - `adb shell am broadcast -a debug.mytvb.sim_zero_first_frame`（receiver 仅 debug 注册，
 *   RECEIVER_EXPORTED 才能收 adb shell 广播，照 LivePlayerFragment 的 DEBUG_SC 惯例）；
 *   flag 常驻单例，在起播前注入（例如首页），随后进入的播放会话从 READY 起零帧。
 * - 自动放行：桩记住生效会话的 mediaItem 引用；fallback 换流（第二层换编码/降档重建
 *   mediaItem）后引用不同 → 清 flag 放行新流首帧——模拟「换编码/降档后解码器能出帧」。
 * - 兜底清理：退出播放页（宿主 onDestroyView/onDestroy）清 flag，防污染后续会话；
 *   用户手动换视频同样经 mediaItem 引用变化自动放行。
 *
 * release 构建：BuildConfig.DEBUG 为编译期常量，所有入口提前返回 false / no-op，
 * 产品路径零影响。
 */
object ZeroFrameSimStub {

    private const val TAG = "PlaybackPerf"

    /** debug 广播 action：注入零帧模拟（下一个起播会话生效）。 */
    const val ACTION_SIM_ZERO_FIRST_FRAME = "debug.mytvb.sim_zero_first_frame"

    @Volatile
    private var enabled = false

    /** 桩生效会话的 mediaItem 引用；换流检测按引用比较。主线程读写。 */
    private var armedMediaItem: MediaItem? = null

    /** 桩是否处于生效态（debug 构建且已注入）。 */
    fun isEnabled(): Boolean = BuildConfig.DEBUG && enabled

    /**
     * 广播注入入口：置 flag，等待下一个起播会话（armedMediaItem 由首个拦截点/心跳拍
     * 记录当前 mediaItem）。重复注入幂等。
     */
    fun activate(source: String) {
        if (!BuildConfig.DEBUG) return
        enabled = true
        armedMediaItem = null
        AppLog.w(TAG, "zero_frame_sim activated source=$source (next playback session starts zero-frame)")
    }

    /**
     * 兜底清理：退出播放页 / 换流放行时调用。幂等；未生效时 no-op 不刷日志。
     */
    fun clear(reason: String) {
        if (!BuildConfig.DEBUG || !enabled) return
        enabled = false
        armedMediaItem = null
        AppLog.w(TAG, "zero_frame_sim cleared reason=$reason")
    }

    /**
     * MyPlayerView 首帧回调拦截点：返回 true 表示吞本次 onRenderedFirstFrame
     * （不上报、不置位、不通知心跳）。内部先做换流检测（见 [evaluate]）。
     */
    fun shouldSuppressFirstFrame(currentItem: MediaItem?): Boolean =
        evaluate(currentItem, site = "first_frame")

    /**
     * 帧心跳拍拦截点：返回 true 表示本拍渲染帧数按 0 冻结（解码器真实计数不动）。
     * 内部先做换流检测（见 [evaluate]）。
     */
    fun shouldFreezeRenderedFrames(currentItem: MediaItem?): Boolean =
        evaluate(currentItem, site = "heartbeat")

    /**
     * 统一判定：未生效 → false；armedMediaItem 未记录 → 记录当前 mediaItem 并生效；
     * mediaItem 引用已变（fallback 换流 / 用户换视频）→ 清 flag 放行（返回 false）；
     * 其余（同会话）→ true 维持模拟。
     */
    private fun evaluate(currentItem: MediaItem?, site: String): Boolean {
        if (!isEnabled()) return false
        val armed = armedMediaItem
        if (armed == null) {
            if (currentItem == null) {
                // player 尚未挂 media：维持模拟态，等首个有效会话记录
                return true
            }
            armedMediaItem = currentItem
            AppLog.w(
                TAG,
                "zero_frame_sim armed site=$site mediaId=${currentItem.mediaId} " +
                    "mime=${currentItem.localConfiguration?.mimeType}"
            )
            return true
        }
        if (currentItem != null && currentItem !== armed) {
            // fallback 换流（换编码/降档重建 mediaItem）或用户换视频：清 flag 放行新流
            AppLog.w(TAG, "zero_frame_sim released on media transition site=$site -> allow first frame")
            clear("media_transition")
            return false
        }
        return true
    }

    /**
     * debug-only 注册 adb 广播接收器（release 构建不注册，照 DEBUG_SC 惯例）。
     * Application.onCreate 主进程调用一次，随进程生命周期，无需注销。
     */
    fun registerDebugReceiver(context: Context) {
        if (!BuildConfig.DEBUG) return
        ContextCompat.registerReceiver(
            context,
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action == ACTION_SIM_ZERO_FIRST_FRAME) {
                        activate("broadcast")
                    }
                }
            },
            IntentFilter(ACTION_SIM_ZERO_FIRST_FRAME),
            ContextCompat.RECEIVER_EXPORTED
        )
        AppLog.i(TAG, "zero_frame_sim debug receiver registered action=$ACTION_SIM_ZERO_FIRST_FRAME")
    }
}
