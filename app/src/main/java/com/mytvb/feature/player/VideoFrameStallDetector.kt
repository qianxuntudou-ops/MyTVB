package com.mytvb.feature.player

/**
 * 视频帧停摆检测 + 每视频重建配额（纯逻辑，便于单测）。
 *
 * 背景：解码器内部卡死时（峰米 Amlogic T3 播 AV1 实测：花屏一下后不再出帧，无任何报错，
 * 暂停/播放、seek 都救不回），音频照常、播放位置照走，以「位置是否前进」为判据的救援链
 * 全部不触发，Media3 自身也不检测解码器停摆。这里用「位置在涨、渲染帧数不涨」判定停摆。
 *
 * 判定：连续 [stallTicks] 次上报都满足「渲染帧增量为 0 且位置至少前进 [minPositionAdvanceMs]」。
 * 触发后连续计数清零。同一个媒体项（换视频才变）最多返回 [maxRecoveriesPerVideo] 次
 * attempt >= 1（调用方重建视频解码器）；用尽后再停摆只返回一次 attempt = 0（调用方只提示）。
 * 检测前提不满足（未在播 / 无视频输出 / 视频轨未选中 / 低帧率片源）时每个周期都要调用 [reset]。
 *
 * 起播零帧宽限（issue#196）：READY 后视频零出帧但音频照常播时，首帧慢热本身属正常
 * （峰米 4K AV1 首帧实测 2.2s），不能按中途停摆的口径判定。宿主在 READY 且首帧未出时调
 * [armStartupZeroFrameGrace]，之后前 [startupGraceTicks] 拍（含基线拍）直接豁免不计停摆，
 * 豁免耗尽后再按常规口径连续 [stallTicks] 拍判定——零帧判定窗口 = 宽限 + 停摆拍数。
 * 首帧渲染时宿主调 [onFirstFrameRendered] 撤宽限回到常规模式（常规路径行为完全不变）。
 */
class VideoFrameStallDetector(
    private val stallTicks: Int = STALL_TICKS,
    private val minPositionAdvanceMs: Long = MIN_POSITION_ADVANCE_MS,
    private val maxRecoveriesPerVideo: Int = MAX_RECOVERIES_PER_VIDEO,
    private val startupGraceTicks: Int = STARTUP_ZERO_FRAME_GRACE_TICKS
) {

    /** 一次停摆判定：[attempt] >= 1 表示请调用方重建解码器（第几次），0 表示配额已尽、只提示。 */
    data class Trigger(val positionMs: Long, val stalledMs: Long, val attempt: Int)

    private var mediaItemSeen = false
    private var lastMediaItem: Any? = null
    private var recoveries = 0
    private var giveUpNotified = false
    private var consecutiveStallTicks = 0
    private var lastPositionMs = -1L
    private var lastRenderedFrames = -1
    /** 起播零帧宽限剩余拍数；>0 时零帧拍直接豁免。仅由 arm/onFirstFrameRendered 管理。 */
    private var startupGraceTicksLeft = 0

    /** 清掉连续计数（保留配额与宽限）；检测前提不满足时每个周期都要调用。 */
    fun reset() {
        consecutiveStallTicks = 0
        lastPositionMs = -1L
        lastRenderedFrames = -1
    }

    /**
     * 进入起播零帧宽限：READY 已到而首帧未出时由宿主调用。此后前 [startupGraceTicks] 拍
     * 零帧不计停摆（含基线拍）。换视频重新起播时宿主会再次调用，剩余名额重新置满。
     */
    fun armStartupZeroFrameGrace() {
        startupGraceTicksLeft = startupGraceTicks
    }

    /** 首帧已渲染：立即撤宽限，回到常规停摆判定。 */
    fun onFirstFrameRendered() {
        startupGraceTicksLeft = 0
    }

    /**
     * 每个心跳周期上报一次当前播放位置与解码器累计渲染帧数。
     * [mediaItem] 按引用相等判断是否换了视频，换视频后配额重新计数。
     */
    fun onTick(
        positionMs: Long,
        renderedFrames: Int,
        mediaItem: Any?,
        tickIntervalMs: Long
    ): Trigger? {
        if (!mediaItemSeen || mediaItem !== lastMediaItem) {
            mediaItemSeen = true
            lastMediaItem = mediaItem
            recoveries = 0
            giveUpNotified = false
            reset()
        }
        val positionDeltaMs = if (lastPositionMs >= 0L) positionMs - lastPositionMs else -1L
        val renderedDelta = if (lastRenderedFrames >= 0) renderedFrames - lastRenderedFrames else -1
        lastPositionMs = positionMs
        lastRenderedFrames = renderedFrames

        // 起播零帧宽限：豁免拍放在基线/停摆判定之前（基线拍 positionDelta=-1 本就不判停摆，
        // 但必须一并消耗宽限名额，否则宽限被基线拍白占一拍、判定窗口超出 10s 约束）
        if (startupGraceTicksLeft > 0) {
            startupGraceTicksLeft--
            consecutiveStallTicks = 0
            return null
        }

        // 渲染帧数有任何变化（含换解码器后计数回退）或位置没在走，都不算停摆
        if (renderedDelta != 0 || positionDeltaMs < minPositionAdvanceMs) {
            consecutiveStallTicks = 0
            return null
        }
        consecutiveStallTicks++
        if (consecutiveStallTicks < stallTicks) return null
        consecutiveStallTicks = 0
        val stalledMs = stallTicks.toLong() * tickIntervalMs
        return if (recoveries < maxRecoveriesPerVideo) {
            recoveries += 1
            Trigger(positionMs, stalledMs, recoveries)
        } else if (!giveUpNotified) {
            giveUpNotified = true
            Trigger(positionMs, stalledMs, 0)
        } else {
            null
        }
    }

    companion object {
        /** 帧心跳 2 秒一次，连续 3 次 = 约 6 秒零出帧。 */
        const val STALL_TICKS = 3
        const val MIN_POSITION_ADVANCE_MS = 500L
        const val MAX_RECOVERIES_PER_VIDEO = 2
        /**
         * 起播零帧宽限拍数：宽限 2 拍 + 停摆 3 拍 = 5 拍，帧心跳 2s/拍 → 零帧起播约 10s 判定。
         * 峰米 4K AV1 首帧实测 2.2s（第 2 拍内出帧），2 拍宽限确保绝不误触。
         */
        const val STARTUP_ZERO_FRAME_GRACE_TICKS = 2
    }
}
