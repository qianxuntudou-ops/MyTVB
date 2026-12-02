package com.mytvb.core.ui.view

import android.content.Context
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import androidx.appcompat.widget.AppCompatTextView

/**
 * 双行标题 + 焦点平滑匀速滚动（issue#140 / issue#172）：常态两行截断，获焦/选中且内容超两行时
 * 与首页视频卡片（VideoCardTextLayerView.tickTitleScroll）保持同款平滑匀速上滚循环
 * （停 800ms → 匀速平滑上滚 1/14 px/ms，最短 400ms → 到底停 1600ms → 回顶循环）。
 * 原生 marquee 只支持单行，故采用 postOnAnimation 帧驱动自管 scrollY。
 * 字号由布局决定（选集列表保持 px30 不缩，避免一屏条数变少）。
 *
 * XML 使用注意（issue#159）：不得带 android:ellipsize——ellipsize 会把 layout
 * 截断到 maxLines，getLineCount() 恒等于 maxLines，lineCount<=maxLines 滚动判定
 * 永真，滚动永不启动。截断显示由 maxLines 硬裁负责，滚动即全文阅读入口。
 */
class TwoLineScrollTextView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.textViewStyle
) : AppCompatTextView(context, attrs, defStyleAttr) {

    private var autoScrollWanted = false
    private var scrollRunning = false
    private var cycleStartElapsedMs = 0L

    private val scrollRunnable = Runnable { tickScroll() }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        applyScroll()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stopScroll()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != View.VISIBLE) {
            stopScroll()
        } else {
            applyScroll()
        }
    }

    override fun setSelected(selected: Boolean) {
        super.setSelected(selected)
        autoScrollWanted = selected
        applyScroll()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        // 布局完成才知道行数；复用条目重新 bind 后也要重判
        applyScroll()
    }

    override fun onTextChanged(
        text: CharSequence?,
        start: Int,
        lengthBefore: Int,
        lengthAfter: Int
    ) {
        super.onTextChanged(text, start, lengthBefore, lengthAfter)
        stopScroll()
        applyScroll()
    }

    private fun applyScroll() {
        if (!autoScrollWanted || !isAttachedToWindow || windowVisibility != View.VISIBLE || !isLaidOut || lineCount <= 0) {
            stopScroll()
            return
        }
        if (lineCount <= maxLines || computeMaxScrollPx() <= 0) {
            stopScroll()
            return
        }
        startScroll()
    }

    private fun computeMaxScrollPx(): Int {
        val textLayout = layout
        val visibleHeight = (height - compoundPaddingTop - compoundPaddingBottom).coerceAtLeast(0)
        if (textLayout != null && visibleHeight > 0) {
            return (textLayout.height - visibleHeight).coerceAtLeast(0)
        }
        return (lineCount - maxLines).coerceAtLeast(0) * lineHeight
    }

    private fun startScroll() {
        if (scrollRunning) return
        if (computeMaxScrollPx() <= 0) return
        scrollRunning = true
        cycleStartElapsedMs = SystemClock.elapsedRealtime()
        scrollTo(0, 0)
        postOnAnimation(scrollRunnable)
    }

    private fun tickScroll() {
        if (!scrollRunning || !isAttachedToWindow || windowVisibility != View.VISIBLE) {
            stopScroll()
            return
        }
        val maxScrollPx = computeMaxScrollPx()
        if (maxScrollPx <= 0) {
            stopScroll()
            return
        }
        val scrollDurationMs = (maxScrollPx / SPEED_PX_PER_MS).toLong()
            .coerceAtLeast(MIN_SCROLL_DURATION_MS)
        val cycleMs = START_HOLD_MS + scrollDurationMs + END_HOLD_MS
        var elapsed = SystemClock.elapsedRealtime() - cycleStartElapsedMs
        while (elapsed >= cycleMs) {
            elapsed -= cycleMs
            cycleStartElapsedMs += cycleMs
        }
        val targetY = when {
            elapsed < START_HOLD_MS -> 0
            elapsed < START_HOLD_MS + scrollDurationMs -> {
                val progress = (elapsed - START_HOLD_MS).toFloat() / scrollDurationMs.toFloat()
                (progress * maxScrollPx).toInt().coerceIn(0, maxScrollPx)
            }
            else -> maxScrollPx
        }
        if (scrollY != targetY) {
            scrollTo(0, targetY)
        }
        postOnAnimation(scrollRunnable)
    }

    private fun stopScroll() {
        if (scrollRunning) {
            scrollRunning = false
            removeCallbacks(scrollRunnable)
        }
        if (scrollY != 0) {
            scrollTo(0, 0)
        }
    }

    companion object {
        private const val START_HOLD_MS = 800L
        private const val END_HOLD_MS = 1600L
        private const val SPEED_PX_PER_MS = 1f / 14f
        private const val MIN_SCROLL_DURATION_MS = 400L
    }
}
