package com.mytvb.core.ui.base

import android.content.res.Resources
import kotlin.math.roundToInt

/** 超宽屏判定：宽高比 ≥ 2.8（如 5120×1600）。 */
fun Resources.isWideScreen(): Boolean {
    val metrics = displayMetrics
    return metrics.widthPixels >= metrics.heightPixels * 2.8f
}

/** 竖屏判定：当前物理显示窗口宽 < 高。 */
fun Resources.isPortraitScreen(): Boolean {
    val metrics = displayMetrics
    return metrics.widthPixels < metrics.heightPixels
}

/**
 * 超宽屏 / 竖屏网格列数适配。
 *
 * - 竖屏：根据横屏基准列数自动映射（海报类 base≥6 → 3 列，常规 16:9 卡片 base≥3 → 2 列，
 *   宽条卡 base≤2 → 1 列），再叠加 [UiScale] 与 [UiCardSize] 偏移（最低 1 列）。
 * - 超宽屏：沿用为常规比例设计的列数会让封面过大，统一放宽到 [wide] 列。
 * - 常规横屏：保持 [base] 列。
 *
 * 各列表页（首页、搜索、历史、收藏、动态、直播等）一律走此入口，保证判定一致。
 */
fun Resources.adaptiveSpanCount(base: Int = 4, wide: Int = 8): Int {
    if (isPortraitScreen()) {
        val portraitBase = when {
            base >= 6 -> 3
            base >= 3 -> 2
            else -> 1
        }
        val span = (portraitBase / UiScale.scale()).roundToInt()
        return (span + UiCardSize.offset()).coerceAtLeast(1)
    }
    val cols = if (isWideScreen()) wide else base
    val span = (cols / UiScale.scale()).roundToInt()
    // 叠加"视频卡片大小"偏移：紧凑 +1 列（更小卡片）、大 -1、特大 -2；横屏最少保留 2 列
    return (span + UiCardSize.offset()).coerceAtLeast(2)
}
