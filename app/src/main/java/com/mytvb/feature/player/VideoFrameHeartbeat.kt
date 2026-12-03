package com.mytvb.feature.player

import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.mytvb.core.common.log.AppLog

/**
 * 视频帧心跳：首帧出来后每 [intervalMs] 输出一次解码器已渲染帧数的增量。
 *
 * 动机：现有的卡顿救援（看门狗 / 画面停摆 / 网络三判据）全部以"播放位置是否前进"
 * 为判据。音频正常时位置一直在走，"画面定格、声音正常"这种情况既不会触发任何救援，
 * 日志里也看不出解码器还出不出帧（峰米竖屏 4K HEVC 实测：播放器自认正常播完 12 秒）。
 * 这里把渲染帧数的变化直接打出来，复盘时对照播放位置即可分辨：
 * 位置在涨、帧数不涨 = 解码器停摆；帧数在涨但画面不动 = 渲染/Surface 问题。
 *
 * 2026-11-30 结论：这类故障在峰米上是设备解码器/系统状态卡死（恢复出厂后正常），
 * 所有编码同时不出帧，自动换编码救不了，因此这里只保留诊断、不做自动救援。
 *
 * 定时轮询 [ExoPlayer.getVideoDecoderCounters] 而不是依赖事件回调：解码器完全不出帧时
 * 不会再有任何帧事件，靠回调拿不到"没动"这个事实。
 */
@OptIn(UnstableApi::class)
internal class VideoFrameHeartbeat(
    private val intervalMs: Long = DEFAULT_INTERVAL_MS
) {
    private var playerProvider: (() -> ExoPlayer?)? = null
    private var lastRendered: Int = -1
    private var lastDropped: Int = -1
    private var started: Boolean = false

    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            if (!started) return
            logOnce()
            handler.postDelayed(this, intervalMs)
        }
    }

    /** 首帧渲染后启动；重复调用幂等（同一播放会话内换源重建不会重置基线）。 */
    fun start(provider: () -> ExoPlayer?) {
        playerProvider = provider
        if (started) return
        started = true
        lastRendered = -1
        lastDropped = -1
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, intervalMs)
    }

    fun stop() {
        started = false
        handler.removeCallbacks(tick)
        playerProvider = null
    }

    private fun logOnce() {
        val player = playerProvider?.invoke() ?: return
        // 只在真正播放时输出：暂停/缓冲态不出帧是正常的，不打
        if (!player.isPlaying) return
        val counters = runCatching { player.videoDecoderCounters }.getOrNull() ?: return
        val rendered = counters.renderedOutputBufferCount
        val dropped = counters.droppedBufferCount
        val positionMs = player.currentPosition
        val renderedDelta = if (lastRendered >= 0) rendered - lastRendered else 0
        val droppedDelta = if (lastDropped >= 0) dropped - lastDropped else 0
        lastRendered = rendered
        lastDropped = dropped
        AppLog.i(
            TAG,
            "video_frames pos=${positionMs}ms rendered=${signed(renderedDelta)}($rendered) " +
                "dropped=${signed(droppedDelta)}($dropped) skipped=${counters.skippedOutputBufferCount} " +
                "maxConsecutiveDropped=${counters.maxConsecutiveDroppedBufferCount} " +
                "bufferedAheadMs=${(player.bufferedPosition - positionMs).coerceAtLeast(0L)}"
        )
    }

    private fun signed(value: Int): String = if (value >= 0) "+$value" else value.toString()

    private companion object {
        private const val TAG = "PlaybackPerf"
        private const val DEFAULT_INTERVAL_MS = 2_000L
    }
}
