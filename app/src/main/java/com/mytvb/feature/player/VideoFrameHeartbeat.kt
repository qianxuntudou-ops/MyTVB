package com.mytvb.feature.player

import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.mytvb.core.common.log.AppLog

/**
 * 视频帧心跳：首帧出来后每 [intervalMs] 输出一次解码器已渲染帧数的增量。
 *
 * 动机：现有的卡顿救援（看门狗 / 画面停摆 / 网络三判据）全部以"播放位置是否前进"
 * 为判据。音频正常时位置一直在走，"画面定格、声音正常"这种情况既不会触发任何救援，
 * 日志里也看不出解码器还出不出帧（峰米竖屏 4K AV1 实测：播放器自认正常播完 12 秒）。
 * 这里把渲染帧数的变化直接打出来，复盘时对照播放位置即可分辨：
 * 位置在涨、帧数不涨 = 解码器停摆；帧数在涨但画面不动 = 渲染/Surface 问题。
 *
 * 2026-11-30 结论：这类故障在峰米上是设备解码器/系统状态卡死（恢复出厂后正常），
 * 所有编码同时不出帧，自动换编码救不了，因此这里只保留诊断、不做自动救援。
 *
 * 2026-12-09 起接入停摆自愈（用户确认）：峰米 Amlogic T3 手动选 AV1 实测，停摆后暂停/播放、
 * seek 都救不回，只有重建解码器。这里用 [VideoFrameStallDetector] 判定停摆并回调宿主原地重建
 * 视频解码器（编码不变，每个视频最多两次），用尽后只提示、不自动换流。
 *
 * 2026-12-14 起覆盖「起播零帧」盲区（issue#196，用户拍板）：start 不再只等首帧渲染事件，
 * 宿主在 STATE_READY 即可提前启动（幂等，正常路径零扰动）；READY 时首帧未出则调
 * [armStartupZeroFrameGrace] 进入宽限模式，宽限内零帧不判停摆，宽限后零帧照常触发
 * 停摆自愈；首帧渲染时宿主调 [onFirstFrameRendered] 撤宽限回到常规模式。
 *
 * 定时轮询 [ExoPlayer.getVideoDecoderCounters] 而不是依赖事件回调：解码器完全不出帧时
 * 不会再有任何帧事件，靠回调拿不到"没动"这个事实。
 */
@OptIn(UnstableApi::class)
internal class VideoFrameHeartbeat(
    private val intervalMs: Long = DEFAULT_INTERVAL_MS,
    private val onFrameStall: ((VideoFrameStallDetector.Trigger) -> Unit)? = null,
    private val videoOutputActive: (() -> Boolean)? = null
) {
    private val stallDetector = VideoFrameStallDetector()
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

    /**
     * 启动心跳；重复调用幂等（同一播放会话内换源重建不会重置基线）。
     * 正常路径由首帧渲染事件触发；起播零帧救援（issue#196）下宿主在 STATE_READY 提前调用，
     * 否则 READY 后视频零出帧时心跳永不启动、停摆检测无从谈起。
     */
    fun start(provider: () -> ExoPlayer?) {
        playerProvider = provider
        if (started) return
        started = true
        lastRendered = -1
        lastDropped = -1
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, intervalMs)
    }

    /**
     * READY 已到而首帧未出：进入起播零帧宽限（前几拍零帧不计停摆）。
     * 重复调用安全（换视频重新起播时重新置满名额）。
     */
    fun armStartupZeroFrameGrace() {
        stallDetector.armStartupZeroFrameGrace()
    }

    /** 首帧已渲染：撤宽限，回到常规停摆判定。 */
    fun onFirstFrameRendered() {
        stallDetector.onFirstFrameRendered()
    }

    fun stop() {
        started = false
        stallDetector.reset()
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
        // 起播零帧模拟桩（仅 debug 生效）：模拟解码器静默零输出时，心跳看到的渲染帧数
        // 冻结为 0（解码器真实计数不动）；基线同样记生效值，放行后增量自然恢复。
        val simulatingZeroFrame = ZeroFrameSimStub.shouldFreezeRenderedFrames(player.currentMediaItem)
        val renderedForStall = if (simulatingZeroFrame) 0 else rendered
        val renderedDelta = if (lastRendered >= 0) renderedForStall - lastRendered else 0
        val droppedDelta = if (lastDropped >= 0) dropped - lastDropped else 0
        lastRendered = renderedForStall
        lastDropped = dropped
        // mime 常驻心跳：导出的现场日志自证当前编码格式（起播事件日志早被环形缓冲冲掉）
        AppLog.i(
            TAG,
            "video_frames pos=${positionMs}ms rendered=${signed(renderedDelta)}($renderedForStall) " +
                "dropped=${signed(droppedDelta)}($dropped) skipped=${counters.skippedOutputBufferCount} " +
                "maxConsecutiveDropped=${counters.maxConsecutiveDroppedBufferCount} " +
                "bufferedAheadMs=${(player.bufferedPosition - positionMs).coerceAtLeast(0L)} " +
                "mime=${player.videoFormat?.sampleMimeType}"
        )

        // 停摆检测前提：视频 Surface 在绑且视频轨被选中。后台解绑 Surface 释放解码器、禁视频轨时
        // 帧数本就不涨，不算停摆。帧率极低的片源（静态图配乐）几秒内可能本来就不出帧，跳过。
        val frameRate = player.videoFormat?.frameRate ?: Format.NO_VALUE.toFloat()
        val lowFrameRateSource = frameRate > 0f && frameRate < LOW_FRAME_RATE_FLOOR
        if (onFrameStall == null || videoOutputActive?.invoke() == false ||
            !player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO) || lowFrameRateSource
        ) {
            stallDetector.reset()
        } else {
            stallDetector
                .onTick(positionMs, renderedForStall, player.currentMediaItem, intervalMs)
                ?.let { trigger -> onFrameStall?.invoke(trigger) }
        }
    }

    private fun signed(value: Int): String = if (value >= 0) "+$value" else value.toString()

    private companion object {
        private const val TAG = "PlaybackPerf"
        private const val DEFAULT_INTERVAL_MS = 2_000L
        private const val LOW_FRAME_RATE_FLOOR = 0.5f
    }
}
