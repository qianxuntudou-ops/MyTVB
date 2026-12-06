package com.mytvb.feature.player.danmaku

import android.graphics.Canvas
import android.graphics.Paint
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.floor

/**
 * 弹幕描边：用 FILL 在多个整数偏移上各画一遍，并集就是描边。
 * 不用 Paint STROKE —— Skia 字形缓存会给描边字额外存一份描边轮廓 path，这份 path 不计入缓存上限、也不会被淘汰。
 * 偏移全部是整数像素：不开 subpixel 时字形位置按像素取整，整数平移不会派生新的字形缓存条目，
 * 描边层与填充层命中同一份字形 mask。
 * 半径取描边宽度的一半向下取整（见 [radiusPx]）：默认描边档向下取整后半径恒为 1，
 * 描边总量与旧 STROKE 画法基本等效；四舍五入会取到 2，实测描边总量是旧画法的 1.6~1.8 倍。
 */
internal object DanmakuStrokeOffsets {

    /**
     * 描边半径（像素）= 描边宽度的一半向下取整，至少 1。
     * 规则依据：默认描边档的描边宽度被钳在 2.0~3.6px，一半是 1.0~1.8px，向下取整后半径恒为 1
     * （9 个偏移），与旧 STROKE 画法的可见描边宽度基本等效；四舍五入会在大屏上取到 2，
     * 实测描边总量是旧画法的 1.6~1.8 倍、笔画间隙被填黑。
     */
    fun radiusPx(strokeWidthPx: Float): Int =
        floor(strokeWidthPx / 2f).toInt().coerceAtLeast(1)

    /**
     * 半径只有 1~3 种，按半径缓存偏移列表，避免每次绘制新建。
     * 正常只有 cache 线程访问，快速进出播放页时新旧两个 cache 线程可能短暂并发，用并发容器兜底。
     */
    private val offsetsCache = ConcurrentHashMap<Int, List<Pair<Int, Int>>>()

    /** 圆内整数偏移 {(dx,dy) | dx²+dy² ≤ (r+0.5)²}，含 (0,0)：r=1 共 9 个，r=2 共 21 个（含 (±2,±1)，不含 (±2,±2)）。 */
    fun offsets(radiusPx: Int): List<Pair<Int, Int>> {
        val cached = offsetsCache[radiusPx]
        if (cached != null) return cached
        val r = radiusPx.coerceAtLeast(1)
        val maxDistSq = (r + 0.5) * (r + 0.5)
        val list = ArrayList<Pair<Int, Int>>()
        for (dy in -r..r) {
            for (dx in -r..r) {
                val distSq = dx.toDouble() * dx + dy.toDouble() * dy
                if (distSq <= maxDistSq) list += dx to dy
            }
        }
        val existing = offsetsCache.putIfAbsent(radiusPx, list)
        return existing ?: list
    }

    /** 用 [paint]（FILL，strokeWidth > 0.01 才画，否则直接返回）在各偏移处画 [text]。 */
    fun drawText(canvas: Canvas, text: String, x: Float, y: Float, paint: Paint) {
        if (paint.strokeWidth <= 0.01f) return
        val radius = radiusPx(paint.strokeWidth)
        val list = offsets(radius)
        for (i in list.indices) {
            val offset = list[i]
            canvas.drawText(text, x + offset.first, y + offset.second, paint)
        }
    }

    /** 子串版本：与 Canvas.drawText(text, start, end, x, y, paint) 参数一一对应。 */
    fun drawText(canvas: Canvas, text: String, start: Int, end: Int, x: Float, y: Float, paint: Paint) {
        if (paint.strokeWidth <= 0.01f) return
        val radius = radiusPx(paint.strokeWidth)
        val list = offsets(radius)
        for (i in list.indices) {
            val offset = list[i]
            canvas.drawText(text, start, end, x + offset.first, y + offset.second, paint)
        }
    }
}
