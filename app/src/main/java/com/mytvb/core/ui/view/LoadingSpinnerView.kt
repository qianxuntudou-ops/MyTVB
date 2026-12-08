package com.mytvb.core.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * 轻量自绘圆环转圈加载视图。
 *
 * 基于 [SystemClock.elapsedRealtime] 墙钟 + [postOnAnimation] 驱动，
 * 不受电视 ROM「动画时长缩放=0」影响；不可见或离屏自动停止调度，零后台开销。
 */
class LoadingSpinnerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = DEFAULT_TRACK_COLOR
        style = Paint.Style.STROKE
    }

    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val arcRect = RectF()
    private var animStartElapsedMs = SystemClock.elapsedRealtime()

    private val frameTick = object : Runnable {
        override fun run() {
            if (!shouldAnimate()) return
            invalidate()
            postOnAnimation(this)
        }
    }

    fun setColor(color: Int) {
        if (arcPaint.color == color) return
        arcPaint.color = color
        trackPaint.color = (color and 0x00FFFFFF) or TRACK_ALPHA_MASK
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val availW = (w - paddingLeft - paddingRight).coerceAtLeast(0).toFloat()
        val availH = (h - paddingTop - paddingBottom).coerceAtLeast(0).toFloat()
        val size = min(availW, availH)
        if (size <= 0f) {
            arcRect.setEmpty()
            return
        }
        val stroke = (size * STROKE_RATIO).coerceAtLeast(2f)
        trackPaint.strokeWidth = stroke
        arcPaint.strokeWidth = stroke
        val inset = stroke / 2f
        val left = paddingLeft + (availW - size) / 2f + inset
        val top = paddingTop + (availH - size) / 2f + inset
        val diameter = (size - stroke).coerceAtLeast(0f)
        arcRect.set(left, top, left + diameter, top + diameter)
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
        if (arcRect.isEmpty) return

        val elapsed = SystemClock.elapsedRealtime() - animStartElapsedMs
        val rotation = ((elapsed % ROTATION_PERIOD_MS).toFloat() / ROTATION_PERIOD_MS) * 360f
        val breathe = (0.5 + 0.5 * sin(2.0 * PI * elapsed / SWEEP_PERIOD_MS)).toFloat()
        val sweep = MIN_SWEEP_DEG + (MAX_SWEEP_DEG - MIN_SWEEP_DEG) * breathe

        canvas.drawOval(arcRect, trackPaint)
        canvas.drawArc(arcRect, rotation - 90f, sweep, false, arcPaint)
    }

    private fun shouldAnimate(): Boolean {
        return isAttachedToWindow && windowVisibility == VISIBLE && isShown
    }

    private fun syncAnimationLoop() {
        if (shouldAnimate()) {
            animStartElapsedMs = SystemClock.elapsedRealtime()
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

    companion object {
        private const val TRACK_ALPHA_MASK = 0x38000000
        private const val DEFAULT_TRACK_COLOR = 0x38FFFFFF
        private const val STROKE_RATIO = 0.11f
        private const val ROTATION_PERIOD_MS = 900L
        private const val SWEEP_PERIOD_MS = 1400.0
        private const val MIN_SWEEP_DEG = 65f
        private const val MAX_SWEEP_DEG = 235f
    }
}
