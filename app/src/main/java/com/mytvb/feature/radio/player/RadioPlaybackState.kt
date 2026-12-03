package com.mytvb.feature.radio.player

import com.mytvb.feature.radio.model.RadioSource
import com.mytvb.feature.radio.model.RadioStation

enum class RadioPlaybackStatus { IDLE, CONNECTING, PLAYING, PAUSED, ERROR }

data class RadioPlaybackState(
    val station: RadioStation? = null,
    val sourceIndex: Int = 0,
    val status: RadioPlaybackStatus = RadioPlaybackStatus.IDLE,
    /** 起播后重新缓冲中，迷你条显示「正在重新连接…」 */
    val buffering: Boolean = false,
) {
    val currentSource: RadioSource? get() = station?.sources?.getOrNull(sourceIndex)

    /** 有会话 → 迷你条可见 */
    val isActive: Boolean get() = station != null && status != RadioPlaybackStatus.IDLE
}

/** 换线决策 */
sealed class RadioFallbackDecision {
    data object RefreshAndRetry : RadioFallbackDecision()
    data class NextSource(val index: Int) : RadioFallbackDecision()
    data object Fail : RadioFallbackDecision()
}

/** 纯函数：出错误后下一步怎么走。 */
object RadioFallbackPolicy {
    /**
     * 403 且线路带签名且本次播放还没续签过 → 续签重试同线路；
     * 否则有下一线路 → 下一线路；都没有 → 失败。
     */
    fun decide(
        httpCode: Int?,
        sourceSigned: Boolean,
        alreadyRefreshed: Boolean,
        sourceIndex: Int,
        sourceCount: Int,
    ): RadioFallbackDecision {
        if (httpCode == 403 && sourceSigned && !alreadyRefreshed) {
            return RadioFallbackDecision.RefreshAndRetry
        }
        val nextIndex = sourceIndex + 1
        return if (nextIndex < sourceCount) {
            RadioFallbackDecision.NextSource(nextIndex)
        } else {
            RadioFallbackDecision.Fail
        }
    }
}
