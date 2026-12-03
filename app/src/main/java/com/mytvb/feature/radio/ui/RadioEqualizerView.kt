package com.mytvb.feature.radio.ui

import android.content.Context
import android.util.AttributeSet
import com.mytvb.core.ui.view.PlayingEqualizerDrawable
import com.mytvb.core.ui.view.PlayingEqualizerView

/**
 * 广播播放面板的四柱均衡器动效控件（复用通用 [PlayingEqualizerView]）。
 */
class RadioEqualizerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : PlayingEqualizerView(context, attrs) {

    enum class Mode { HIDDEN, PLAYING, CONNECTING, PAUSED }

    init {
        setEqualizerMode(PlayingEqualizerDrawable.Mode.HIDDEN)
    }

    fun setMode(mode: Mode) {
        val mapped = when (mode) {
            Mode.HIDDEN -> PlayingEqualizerDrawable.Mode.HIDDEN
            Mode.PLAYING -> PlayingEqualizerDrawable.Mode.PLAYING
            Mode.CONNECTING -> PlayingEqualizerDrawable.Mode.CONNECTING
            Mode.PAUSED -> PlayingEqualizerDrawable.Mode.PAUSED
        }
        setEqualizerMode(mapped)
    }
}
