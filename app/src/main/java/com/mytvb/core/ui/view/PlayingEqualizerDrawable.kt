package com.mytvb.core.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * 通用手绘四柱均衡器播放动效 Drawable（替代 playing.gif）。
 *
 * - 零位图分配、零 GIF 解码线程、任意 bounds 宽高自适应缩放；
 * - 基于 [SystemClock.elapsedRealtime] 墙钟计算相位，不受系统「动画时长缩放=0」影响；
 * - 供 [ImageSpan] / 自定义 Canvas 绘制场景直接 [start]/[stop] 使用，也可由
 *   [PlayingEqualizerView] 托管绘制并走 `postOnAnimation` 同步 VSync。
 */
class PlayingEqualizerDrawable(
    initialColor: Int,
) : Drawable(), Animatable {

    enum class Mode { HIDDEN, PLAYING, CONNECTING, PAUSED }

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = initialColor
        style = Paint.Style.FILL
    }

    private val barRect = RectF()
    private var currentMode = Mode.PLAYING
    private var animStartElapsedMs = SystemClock.elapsedRealtime()
    private var running = false

    private val frameTick = object : Runnable {
        override fun run() {
            if (!running || !needsAnimation() || callback == null) {
                running = false
                return
            }
            invalidateSelf()
            mainHandler.postDelayed(this, FRAME_INTERVAL_MS)
        }
    }

    fun getMode(): Mode = currentMode

    fun setMode(mode: Mode) {
        if (currentMode == mode) return
        currentMode = mode
        if (needsAnimation()) {
            animStartElapsedMs = SystemClock.elapsedRealtime()
            if (running) {
                mainHandler.removeCallbacks(frameTick)
                mainHandler.postDelayed(frameTick, FRAME_INTERVAL_MS)
            }
        } else {
            mainHandler.removeCallbacks(frameTick)
        }
        invalidateSelf()
    }

    fun setColor(color: Int) {
        if (barPaint.color == color) return
        barPaint.color = color
        invalidateSelf()
    }

    fun resetPhase() {
        animStartElapsedMs = SystemClock.elapsedRealtime()
    }

    fun needsAnimation(): Boolean {
        return currentMode == Mode.PLAYING || currentMode == Mode.CONNECTING
    }

    override fun start() {
        if (running) return
        running = true
        animStartElapsedMs = SystemClock.elapsedRealtime()
        if (needsAnimation()) {
            mainHandler.removeCallbacks(frameTick)
            invalidateSelf()
            mainHandler.postDelayed(frameTick, FRAME_INTERVAL_MS)
        }
    }

    override fun stop() {
        if (!running) return
        running = false
        mainHandler.removeCallbacks(frameTick)
    }

    override fun isRunning(): Boolean = running

    override fun setVisible(visible: Boolean, restart: Boolean): Boolean {
        val changed = super.setVisible(visible, restart)
        if (!visible) {
            stop()
        } else if (restart && needsAnimation()) {
            start()
        }
        return changed
    }

    override fun draw(canvas: Canvas) {
        if (currentMode == Mode.HIDDEN) return
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return

        // 宽高比自适应：宽矩形（如 64x44）铺满高度，正方形（如 30x30）上下居中保持 1.4:1 比例
        val areaHeight = min(h, w * MAX_HEIGHT_TO_WIDTH_RATIO)
        val barWidth = w / (BAR_COUNT + (BAR_COUNT - 1) * GAP_RATIO)
        val barGap = barWidth * GAP_RATIO
        val cornerRadius = barWidth / 2f
        val totalWidth = BAR_COUNT * barWidth + (BAR_COUNT - 1) * barGap
        val startX = b.left + ((w - totalWidth) / 2f).coerceAtLeast(0f)
        val bottomY = b.top + (h + areaHeight) / 2f
        val elapsedMs = SystemClock.elapsedRealtime() - animStartElapsedMs

        for (i in 0 until BAR_COUNT) {
            val barHeight = computeBarHeight(i, areaHeight, elapsedMs).coerceIn(0f, areaHeight)
            val left = startX + i * (barWidth + barGap)
            barRect.set(left, bottomY - barHeight, left + barWidth, bottomY)
            canvas.drawRoundRect(barRect, cornerRadius, cornerRadius, barPaint)
        }
    }

    private fun computeBarHeight(index: Int, areaHeight: Float, elapsedMs: Long): Float {
        return when (currentMode) {
            Mode.HIDDEN -> 0f
            Mode.PAUSED -> areaHeight * PAUSED_RATIOS[index]
            Mode.PLAYING -> {
                val lower = areaHeight * MIN_HEIGHT_RATIO
                val angle = TWO_PI * (elapsedMs.toDouble() / PLAYING_PERIOD_MS + BAR_PHASES[index])
                val factor = (0.5 + 0.5 * sin(angle)).toFloat()
                lower + (areaHeight - lower) * factor
            }
            Mode.CONNECTING -> {
                val lower = areaHeight * MIN_HEIGHT_RATIO
                val upper = lower + CONNECTING_AMPLITUDE_RATIO * (areaHeight - lower)
                val angle = TWO_PI * (elapsedMs.toDouble() / CONNECTING_PERIOD_MS + BAR_PHASES[index])
                val factor = (0.5 + 0.5 * sin(angle)).toFloat()
                lower + (upper - lower) * factor
            }
        }
    }

    override fun setAlpha(alpha: Int) {
        if (barPaint.alpha == alpha) return
        barPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        barPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        private const val BAR_COUNT = 4
        private const val GAP_RATIO = 0.8f
        private const val MAX_HEIGHT_TO_WIDTH_RATIO = 0.72f
        private const val MIN_HEIGHT_RATIO = 0.27f
        private const val PLAYING_PERIOD_MS = 900.0
        private const val CONNECTING_PERIOD_MS = 1600.0
        private const val CONNECTING_AMPLITUDE_RATIO = 0.4f
        private const val FRAME_INTERVAL_MS = 16L
        private const val TWO_PI = 2.0 * PI

        private val BAR_PHASES = doubleArrayOf(0.0, 0.15, 0.30, 0.45)
        private val PAUSED_RATIOS = floatArrayOf(0.36f, 0.59f, 0.27f, 0.45f)

        private val mainHandler = Handler(Looper.getMainLooper())

        fun resolveAccentColor(context: Context): Int {
            val tv = TypedValue()
            if (context.theme.resolveAttribute(androidx.appcompat.R.attr.colorAccent, tv, true)) {
                return if (tv.resourceId != 0) context.getColor(tv.resourceId) else tv.data
            }
            return 0xFFFFFFFF.toInt()
        }

        fun fromThemeAccent(context: Context): PlayingEqualizerDrawable {
            return PlayingEqualizerDrawable(resolveAccentColor(context))
        }
    }
}
