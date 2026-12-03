package com.mytvb.core.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/**
 * 手绘矢量 B 站小电视缓冲加载动画（替代 load_data.gif）。
 *
 * 1:1 复刻原 2.7s 周期编排：
 * 1. 两遍屏幕内三点流水灯（左→中→右依次淡入淡出）
 * 2. 快速沿路径擦除机身与天线
 * 3. 一笔画重描（左天线 → 逆时针圆角机身 → 右天线）
 *
 * - 纯 Canvas + [PathMeasure] 矢量绘制，零位图/零 GIF 解码线程，任意尺寸超清无锯齿；
 * - 基于 [SystemClock.elapsedRealtime] 墙钟 + [postOnAnimation] 驱动，不受电视 ROM
 *   「动画时长缩放=0」影响；
 * - 隐藏（GONE/INVISIBLE）或离屏时立即停止调度，正常播放期间零后台开销。
 */
class BiliLoadingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = DEFAULT_COLOR
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = DEFAULT_COLOR
        style = Paint.Style.FILL
    }

    private val tvPath = Path()
    private val segmentPath = Path()
    private val pathMeasure = PathMeasure()
    private val arcRect = RectF()

    private var pathLength = 0f
    private var scale = 1f
    private var originX = 0f
    private var originY = 0f
    private var baseColor = DEFAULT_COLOR

    private var animStartElapsedMs = SystemClock.elapsedRealtime()

    private val frameTick = object : Runnable {
        override fun run() {
            if (!shouldAnimate()) return
            invalidate()
            postOnAnimation(this)
        }
    }

    fun setColor(color: Int) {
        if (baseColor == color) return
        baseColor = color
        strokePaint.color = color
        dotPaint.color = color
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val availW = (w - paddingLeft - paddingRight).coerceAtLeast(0).toFloat()
        val availH = (h - paddingTop - paddingBottom).coerceAtLeast(0).toFloat()
        val size = min(availW, availH)
        if (size <= 0f) {
            pathLength = 0f
            return
        }
        scale = size / DESIGN_SIZE
        originX = paddingLeft + (availW - size) / 2f
        originY = paddingTop + (availH - size) / 2f
        strokePaint.strokeWidth = STROKE_WIDTH * scale
        rebuildTvPath()
    }

    /**
     * 在 72×72 设计坐标系中构建一笔画小电视路径：
     * 左天线（左上→顶中）→ 机身逆时针整圈（顶左→左→底→右→顶右）→ 右天线（顶中→右上）。
     */
    private fun rebuildTvPath() {
        tvPath.reset()
        val left = px(BODY_LEFT)
        val right = px(BODY_RIGHT)
        val top = py(BODY_TOP)
        val bottom = py(BODY_BOTTOM)
        val r = BODY_RADIUS * scale
        val d = r * 2f

        // 1. 左天线
        tvPath.moveTo(px(21.5f), py(7.5f))
        tvPath.lineTo(px(34.5f), top)

        // 2. 顶左段 → 左上圆角 → 左边
        tvPath.lineTo(left + r, top)
        arcRect.set(left, top, left + d, top + d)
        tvPath.arcTo(arcRect, 270f, -90f, false)
        tvPath.lineTo(left, bottom - r)

        // 3. 左下圆角 → 底边
        arcRect.set(left, bottom - d, left + d, bottom)
        tvPath.arcTo(arcRect, 180f, -90f, false)
        tvPath.lineTo(right - r, bottom)

        // 4. 右下圆角 → 右边
        arcRect.set(right - d, bottom - d, right, bottom)
        tvPath.arcTo(arcRect, 90f, -90f, false)
        tvPath.lineTo(right, top + r)

        // 5. 右上圆角 → 顶右段 → 右天线
        arcRect.set(right - d, top, right, top + d)
        tvPath.arcTo(arcRect, 0f, -90f, false)
        tvPath.lineTo(px(37.5f), top)
        tvPath.lineTo(px(50.5f), py(7.5f))

        pathMeasure.setPath(tvPath, false)
        pathLength = pathMeasure.length
    }

    private fun px(designX: Float): Float = originX + designX * scale
    private fun py(designY: Float): Float = originY + designY * scale

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (shouldAnimate()) {
            animStartElapsedMs = SystemClock.elapsedRealtime()
            startLoop()
        }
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
        if (pathLength <= 0f) return

        val elapsed = (SystemClock.elapsedRealtime() - animStartElapsedMs) % CYCLE_MS

        when {
            elapsed < PHASE1_END_MS -> {
                canvas.drawPath(tvPath, strokePaint)
                drawThreeDots(canvas, elapsed.toFloat())
            }
            elapsed < PHASE2_END_MS -> {
                canvas.drawPath(tvPath, strokePaint)
                drawThreeDots(canvas, (elapsed - PHASE1_END_MS).toFloat())
            }
            elapsed < ERASE_END_MS -> {
                val p = ((elapsed - PHASE2_END_MS).toFloat() / (ERASE_END_MS - PHASE2_END_MS))
                    .coerceIn(0f, 1f)
                val startDist = pathLength * easeInQuad(p)
                if (startDist < pathLength) {
                    segmentPath.reset()
                    pathMeasure.getSegment(startDist, pathLength, segmentPath, true)
                    canvas.drawPath(segmentPath, strokePaint)
                }
            }
            elapsed < REDRAW_END_MS -> {
                val p = ((elapsed - ERASE_END_MS).toFloat() / (REDRAW_END_MS - ERASE_END_MS))
                    .coerceIn(0f, 1f)
                val endDist = pathLength * easeInOutCubic(p)
                if (endDist > 0f) {
                    segmentPath.reset()
                    pathMeasure.getSegment(0f, endDist, segmentPath, true)
                    canvas.drawPath(segmentPath, strokePaint)
                }
            }
            else -> {
                canvas.drawPath(tvPath, strokePaint)
            }
        }
    }

    /** 屏幕内三点流水灯：左→中→右依次淡入弹出、稳态停留后依次淡出收起。 */
    private fun drawThreeDots(canvas: Canvas, localMs: Float) {
        val cy = py(DOT_Y)
        val maxRadius = DOT_RADIUS * scale
        val baseAlpha = (baseColor ushr 24) and 0xFF
        for (i in DOT_XS.indices) {
            val t = localMs - (DOT_START_MS + i * DOT_STAGGER_MS)
            if (t <= 0f || t >= DOT_LIFE_MS) continue
            val factor = when {
                t < DOT_FADE_MS -> easeOutCubic(t / DOT_FADE_MS)
                t < DOT_LIFE_MS - DOT_FADE_MS -> 1f
                else -> easeOutCubic((DOT_LIFE_MS - t) / DOT_FADE_MS)
            }
            val radius = maxRadius * (0.45f + 0.55f * factor)
            dotPaint.color = baseColor
            dotPaint.alpha = (baseAlpha * factor).toInt().coerceIn(0, 255)
            canvas.drawCircle(px(DOT_XS[i]), cy, radius, dotPaint)
        }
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
        private const val DEFAULT_COLOR = 0xFF00AEEC.toInt()
        private const val DESIGN_SIZE = 72f
        private const val STROKE_WIDTH = 5.6f

        private const val BODY_LEFT = 7f
        private const val BODY_RIGHT = 65f
        private const val BODY_TOP = 18.5f
        private const val BODY_BOTTOM = 61.5f
        private const val BODY_RADIUS = 12f

        private const val DOT_Y = 40f
        private const val DOT_RADIUS = 4.2f
        private val DOT_XS = floatArrayOf(22.5f, 36f, 49.5f)

        // 时间轴（对齐原 90 帧 × 30ms = 2700ms）
        private const val CYCLE_MS = 2700L
        private const val PHASE1_END_MS = 900L
        private const val PHASE2_END_MS = 1710L
        private const val ERASE_END_MS = 1860L
        private const val REDRAW_END_MS = 2610L

        // 单颗点流水参数：在 ~450ms 时三点齐亮，~780ms 全灭
        private const val DOT_START_MS = 120f
        private const val DOT_STAGGER_MS = 130f
        private const val DOT_FADE_MS = 90f
        private const val DOT_LIFE_MS = 400f

        private fun easeInQuad(t: Float): Float = t * t

        private fun easeOutCubic(t: Float): Float {
            val inv = 1f - t.coerceIn(0f, 1f)
            return 1f - inv * inv * inv
        }

        private fun easeInOutCubic(t: Float): Float {
            val x = t.coerceIn(0f, 1f)
            return if (x < 0.5f) {
                4f * x * x * x
            } else {
                val f = -2f * x + 2f
                1f - (f * f * f) / 2f
            }
        }
    }
}
