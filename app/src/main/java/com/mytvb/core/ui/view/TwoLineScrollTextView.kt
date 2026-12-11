package com.mytvb.core.ui.view

import android.content.Context
import android.graphics.Canvas
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import androidx.appcompat.widget.AppCompatTextView

/**
 * 双行标题 + 焦点平滑匀速滚动（issue#140 / issue#172）：常态两行截断，获焦/选中且内容超两行时
 * 与首页视频卡片（VideoCardTextLayerView.tickTitleScroll）保持同款节奏，2026-12-11 起
 * 循环带首尾空白分界：停 800ms 读开头 → 匀速滚到末尾露出（滚动完毕）→ 停 500ms 读末尾 →
 * 不停顿继续滚：末尾滚出、经一段空白（=视口高，整屏空白一瞬，分清首尾）后开头滚入回零
 * → 停 800ms 循环（原版「到底停 1600ms 再跳回顶部」跳变突兀；无缝直滚版分不清首尾，
 * 按用户要求定为本节奏）。
 * 原生 marquee 只支持单行，故采用 postOnAnimation 帧驱动自管 scrollY。
 * 字号由布局决定（选集列表保持 px30 不缩，避免一屏条数变少）。
 *
 * 首尾副本绘制（onDraw）：TextView 正文是「移动 clip 窗口」法绘制（文本固定画在
 * extendedPaddingTop 处，clip 区随 scrollY 下移，见 AOSP API36 TextView.java#onDraw 的
 * save/clipRect/translate/restore），结束即 restore 无变换残留——所以 super.onDraw 画完第一遍
 * 全文后，自行 clip 同款视口、translate 全文高+空白高补画 layout 副本即可接上开头；scrollY
 * 循环周期取全文高度+空白高，滚到末尾区/空白区时视口由全文末尾、空白、副本开头依次过渡，
 * 回到 0 时画面与起点完全重合。
 *
 * XML 使用注意（issue#159）：不得带 android:ellipsize——ellipsize 会把 layout
 * 截断到 maxLines，getLineCount() 恒等于 maxLines，lineCount<=maxLines 滚动判定
 * 永真，滚动永不启动。截断显示由 maxLines 硬裁负责，滚动即全文阅读入口。
 * 另：不得设 android:gravity 垂直居中——副本按 TOP 口径（extendedPaddingTop、voffset=0）
 * 平移对齐，改垂直 gravity 会错位。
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

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!scrollRunning) return
        val textLayout = layout ?: return
        val fullHeightPx = textLayout.height
        if (fullHeightPx <= 0) return
        // 首尾分界副本：clip 与 super.onDraw 同款视口（文本固定画在 extendedPaddingTop、
        // 视口随 scrollY 下移），translate 全文高+空白高补画开头——空白与 tickScroll 的
        // loopGapPx 同口径（视口高），末尾滚出、空白经过、开头滚入，回零画面与起点重合
        val saveCount = canvas.save()
        val viewportTop = getExtendedPaddingTop() + scrollY
        val viewportBottom = viewportTop + visibleViewportHeightPx()
        canvas.clipRect(
            compoundPaddingLeft.toFloat(),
            viewportTop.toFloat(),
            (width - compoundPaddingRight).toFloat(),
            viewportBottom.toFloat()
        )
        canvas.translate(0f, (getExtendedPaddingTop() + fullHeightPx + visibleViewportHeightPx()).toFloat())
        textLayout.draw(canvas, null, null, 0)
        canvas.restoreToCount(saveCount)
    }

    private fun applyScroll() {
        if (!autoScrollWanted || !isAttachedToWindow || windowVisibility != View.VISIBLE || !isLaidOut || lineCount <= 0) {
            stopScroll()
            return
        }
        if (lineCount <= maxLines || computeFullHeightPx() <= 0) {
            stopScroll()
            return
        }
        startScroll()
    }

    /** 全文高度（layout 含全部行，不受 maxLines 硬裁影响，前提见类注释 issue#159） */
    private fun computeFullHeightPx(): Int {
        return layout?.height ?: 0
    }

    private fun visibleViewportHeightPx(): Int {
        return (height - compoundPaddingTop - compoundPaddingBottom).coerceAtLeast(0)
    }

    private fun startScroll() {
        if (scrollRunning) return
        if (computeFullHeightPx() <= 0) return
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
        val textLayout = layout
        val fullHeightPx = textLayout?.height ?: 0
        if (fullHeightPx <= 0 || lineCount <= maxLines) {
            stopScroll()
            return
        }
        // 节奏（2026-12-11 用户定案）：停 START_HOLD 读开头 → 滚到末尾露出（滚动完毕）→
        // 停 END_HOLD 0.5s 读末尾 → 不停顿继续滚剩余：末尾滚出、经空白间隔（=视口高，
        // 末尾完全滚出后整屏空白一瞬，分清首尾）后开头滚入回零 → 停 START_HOLD 循环。
        // 周期 = 全文高度 + 空白，副本从全文+空白处起画（onDraw 同口径）。
        val maxScrollPx = (fullHeightPx - visibleViewportHeightPx()).coerceAtLeast(0)
        val loopGapPx = visibleViewportHeightPx()
        val scroll1DurationMs = (maxScrollPx / SPEED_PX_PER_MS).toLong()
            .coerceAtLeast(MIN_SCROLL_DURATION_MS)
        val scroll2DurationMs = ((fullHeightPx + loopGapPx - maxScrollPx) / SPEED_PX_PER_MS).toLong()
            .coerceAtLeast(MIN_SCROLL_DURATION_MS)
        val phase1Ms = START_HOLD_MS + scroll1DurationMs
        val phase2Ms = phase1Ms + END_HOLD_MS
        val cycleMs = phase2Ms + scroll2DurationMs
        var elapsed = SystemClock.elapsedRealtime() - cycleStartElapsedMs
        while (elapsed >= cycleMs) {
            elapsed -= cycleMs
            cycleStartElapsedMs += cycleMs
        }
        val targetY = when {
            elapsed < START_HOLD_MS -> 0
            elapsed < phase1Ms ->
                ((elapsed - START_HOLD_MS).toFloat() / scroll1DurationMs.toFloat() * maxScrollPx).toInt()
            elapsed < phase2Ms -> maxScrollPx
            else -> {
                val progress = (elapsed - phase2Ms).toFloat() / scroll2DurationMs.toFloat()
                (maxScrollPx + progress * (fullHeightPx + loopGapPx - maxScrollPx)).toInt()
            }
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
        // 副本是 onDraw 滚动态才画的，停滚后需主动重绘清掉残留
        invalidate()
    }

    companion object {
        private const val START_HOLD_MS = 800L
        private const val END_HOLD_MS = 500L
        private const val SPEED_PX_PER_MS = 1f / 14f
        private const val MIN_SCROLL_DURATION_MS = 400L
    }
}
