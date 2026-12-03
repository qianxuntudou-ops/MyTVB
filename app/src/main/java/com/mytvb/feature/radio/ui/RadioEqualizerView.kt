package com.mytvb.feature.radio.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import com.mytvb.R
import kotlin.math.PI
import kotlin.math.sin

/**
 * 广播播放面板的四柱均衡器动效控件。
 *
 * 不用 ValueAnimator / ObjectAnimator：设备「动画时长缩放=0」时（MuMu / 部分电视 ROM 实测）
 * 属性动画不产生中间帧、波形直接定格；改用 SystemClock.elapsedRealtime() 墙钟 +
 * postOnAnimation 挂 vsync 自驱动 invalidate()，不受系统动画缩放设置影响。
 */
class RadioEqualizerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    enum class Mode { HIDDEN, PLAYING, CONNECTING, PAUSED }

    private val barWidth = resources.getDimension(R.dimen.px10)
    private val barGap = resources.getDimension(R.dimen.px8)
    private val minBarHeight = resources.getDimension(R.dimen.px12)
    private val maxBarHeight = resources.getDimension(R.dimen.px44)
    private val pausedBarHeights = floatArrayOf(
        resources.getDimension(R.dimen.px16),
        resources.getDimension(R.dimen.px26),
        resources.getDimension(R.dimen.px12),
        resources.getDimension(R.dimen.px20),
    )
    private val cornerRadius = barWidth / 2f

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = resolveThemeColor(context, androidx.appcompat.R.attr.colorAccent)
            .takeIf { it != 0 } ?: 0xFFFFFFFF.toInt()
        style = Paint.Style.FILL
    }

    private val barRect = RectF()
    private var currentMode = Mode.HIDDEN
    private var animStartElapsedMs = 0L

    private val frameTick = object : Runnable {
        override fun run() {
            if (!needsAnimation() || !isAttachedToWindow || windowVisibility != VISIBLE) {
                return
            }
            invalidate()
            postOnAnimation(this)
        }
    }

    fun setMode(mode: Mode) {
        if (currentMode == mode) return
        currentMode = mode
        if (needsAnimation()) {
            animStartElapsedMs = SystemClock.elapsedRealtime()
            if (isAttachedToWindow && windowVisibility == VISIBLE) {
                startLoop()
            } else {
                stopLoop()
            }
        } else {
            stopLoop()
        }
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (needsAnimation() && windowVisibility == VISIBLE) {
            startLoop()
        }
    }

    override fun onDetachedFromWindow() {
        stopLoop()
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE && needsAnimation() && isAttachedToWindow) {
            startLoop()
        } else {
            stopLoop()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (currentMode == Mode.HIDDEN) return

        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val totalWidth = BAR_COUNT * barWidth + (BAR_COUNT - 1) * barGap
        val startX = ((w - totalWidth) / 2f).coerceAtLeast(0f)
        val elapsedMs = SystemClock.elapsedRealtime() - animStartElapsedMs

        for (i in 0 until BAR_COUNT) {
            val barHeight = computeBarHeight(i, h, elapsedMs).coerceIn(0f, h)
            val left = startX + i * (barWidth + barGap)
            barRect.set(left, h - barHeight, left + barWidth, h)
            canvas.drawRoundRect(barRect, cornerRadius, cornerRadius, barPaint)
        }
    }

    private fun computeBarHeight(index: Int, viewHeight: Float, elapsedMs: Long): Float {
        return when (currentMode) {
            Mode.HIDDEN -> 0f
            Mode.PAUSED -> pausedBarHeights[index]
            Mode.PLAYING -> {
                val upper = maxBarHeight.coerceAtMost(viewHeight)
                val lower = minBarHeight.coerceAtMost(upper)
                val angle = TWO_PI * (elapsedMs.toDouble() / PLAYING_PERIOD_MS + BAR_PHASES[index])
                val factor = (0.5 + 0.5 * sin(angle)).toFloat()
                lower + (upper - lower) * factor
            }
            Mode.CONNECTING -> {
                val fullUpper = maxBarHeight.coerceAtMost(viewHeight)
                val lower = minBarHeight.coerceAtMost(fullUpper)
                val upper = lower + CONNECTING_AMPLITUDE_RATIO * (fullUpper - lower)
                val angle = TWO_PI * (elapsedMs.toDouble() / CONNECTING_PERIOD_MS + BAR_PHASES[index])
                val factor = (0.5 + 0.5 * sin(angle)).toFloat()
                lower + (upper - lower) * factor
            }
        }
    }

    private fun needsAnimation(): Boolean {
        return currentMode == Mode.PLAYING || currentMode == Mode.CONNECTING
    }

    private fun startLoop() {
        removeCallbacks(frameTick)
        postOnAnimation(frameTick)
    }

    private fun stopLoop() {
        removeCallbacks(frameTick)
    }

    companion object {
        private const val BAR_COUNT = 4
        private const val PLAYING_PERIOD_MS = 900.0
        private const val CONNECTING_PERIOD_MS = 1600.0
        private const val CONNECTING_AMPLITUDE_RATIO = 0.4f
        private const val TWO_PI = 2.0 * PI

        private val BAR_PHASES = doubleArrayOf(0.0, 0.15, 0.30, 0.45)
    }
}
