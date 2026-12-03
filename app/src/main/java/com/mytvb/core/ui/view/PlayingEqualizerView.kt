package com.mytvb.core.ui.view

import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import android.view.View

/**
 * 通用手绘四柱播放波形控件（替代展示 playing.gif 的 ImageView）。
 *
 * 复用 [PlayingEqualizerDrawable] 渲染，通过 [postOnAnimation] 挂 VSync 驱动重绘；
 * 不可见或离屏时自动停止调度，不产生后台刷新开销。
 */
open class PlayingEqualizerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val drawable = PlayingEqualizerDrawable.fromThemeAccent(context).apply {
        setMode(PlayingEqualizerDrawable.Mode.PLAYING)
    }

    private val frameTick = object : Runnable {
        override fun run() {
            if (!shouldAnimate()) return
            invalidate()
            postOnAnimation(this)
        }
    }

    fun setBarColor(color: Int) {
        drawable.setColor(color)
        invalidate()
    }

    fun setEqualizerMode(mode: PlayingEqualizerDrawable.Mode) {
        if (drawable.getMode() == mode) return
        drawable.setMode(mode)
        if (drawable.needsAnimation()) {
            drawable.resetPhase()
        }
        syncAnimationLoop()
        invalidate()
    }

    /** 便捷开关：播放中=PLAYING，否则=HIDDEN。 */
    fun setPlaying(playing: Boolean) {
        setEqualizerMode(
            if (playing) PlayingEqualizerDrawable.Mode.PLAYING
            else PlayingEqualizerDrawable.Mode.HIDDEN
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        drawable.setBounds(
            paddingLeft,
            paddingTop,
            (w - paddingRight).coerceAtLeast(paddingLeft),
            (h - paddingBottom).coerceAtLeast(paddingTop),
        )
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncAnimationLoop()
    }

    override fun onDetachedFromWindow() {
        stopLoop()
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        syncAnimationLoop()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncAnimationLoop()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        drawable.draw(canvas)
    }

    private fun shouldAnimate(): Boolean {
        return drawable.needsAnimation() &&
            isAttachedToWindow &&
            windowVisibility == VISIBLE &&
            isShown
    }

    private fun syncAnimationLoop() {
        if (shouldAnimate()) {
            startLoop()
        } else {
            stopLoop()
        }
    }

    private fun startLoop() {
        removeCallbacks(frameTick)
        postOnAnimation(frameTick)
    }

    private fun stopLoop() {
        removeCallbacks(frameTick)
    }
}
