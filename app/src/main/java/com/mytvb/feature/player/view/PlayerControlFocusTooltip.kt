package com.mytvb.feature.player.view

import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView
import com.mytvb.R

/**
 * 播放控制栏图标按钮的焦点功能提示（遥控焦点落在按钮上时显示其功能文案）。
 *
 * 只读取按钮已有的 contentDescription 作为文案，不改变按钮的点击/焦点行为；
 * 提示 TextView 本身不抢焦点，也不随控制栏之外的操作显示。
 */
internal class PlayerControlFocusTooltip(
    private val host: ViewGroup,
    private val tooltip: TextView,
    private val buttonScope: ViewGroup,
) {
    private var anchor: View? = null
    private var preDrawListenerInstalled = false
    private val preDrawListener = ViewTreeObserver.OnPreDrawListener {
        val current = anchor
        if (current != null && current.isFocused && tooltip.visibility == View.VISIBLE) {
            position(current)
        }
        true
    }

    fun attach() {
        val buttons = ArrayList<View>()
        collectButtons(buttonScope, buttons)
        buttons.forEach { button ->
            // 保留既有焦点监听（PlayerControlFocusCoordinator 的焦点稳定逻辑等）
            val previous = button.onFocusChangeListener
            button.setOnFocusChangeListener { view, hasFocus ->
                previous?.onFocusChange(view, hasFocus)
                if (hasFocus) {
                    show(view)
                } else if (anchor === view) {
                    hide()
                }
            }
        }
    }

    /** 按钮文案变化时刷新（如播放/暂停按钮的状态切换）。 */
    fun refresh() {
        val current = anchor ?: return
        if (!current.isFocused) {
            hide()
            return
        }
        show(current)
    }

    fun hide() {
        anchor = null
        if (preDrawListenerInstalled) {
            val observer = host.viewTreeObserver
            if (observer.isAlive) observer.removeOnPreDrawListener(preDrawListener)
            preDrawListenerInstalled = false
        }
        if (tooltip.visibility != View.GONE) {
            tooltip.visibility = View.GONE
        }
    }

    private fun show(button: View) {
        if (!host.isShown || host.width <= 0 || host.height <= 0) {
            host.post {
                if (button.isFocused && host.isShown) show(button)
            }
            return
        }
        val label = labelFor(button)
        if (label == null) {
            hide()
            return
        }
        anchor = button
        tooltip.text = label
        tooltip.visibility = View.VISIBLE
        val margin = host.resources.getDimensionPixelSize(R.dimen.px30)
        val availableWidth = (host.width - margin * 2).coerceAtLeast(1)
        tooltip.maxWidth = availableWidth
        tooltip.measure(
            View.MeasureSpec.makeMeasureSpec(availableWidth, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(host.height.coerceAtLeast(1), View.MeasureSpec.AT_MOST)
        )
        installPreDrawListener()
        position(button)
        tooltip.bringToFront()
    }

    /**
     * 控制栏显示/隐藏带 250ms 上移动画，按钮位置会连续变化；用 preDraw 跟随重算，
     * 避免提示停留在动画开始时的位置（贴近甚至压住按钮）。
     */
    private fun position(button: View) {
        if (host.width <= 0 || host.height <= 0) return
        val tipWidth = tooltip.width.takeIf { it > 0 } ?: tooltip.measuredWidth
        val tipHeight = tooltip.height.takeIf { it > 0 } ?: tooltip.measuredHeight
        if (tipWidth <= 0 || tipHeight <= 0) return
        val margin = host.resources.getDimensionPixelSize(R.dimen.px30)
        val gap = host.resources.getDimensionPixelSize(R.dimen.px8)

        val buttonLocation = IntArray(2)
        button.getLocationInWindow(buttonLocation)
        val hostLocation = IntArray(2)
        host.getLocationInWindow(hostLocation)
        val centerX = buttonLocation[0] - hostLocation[0] + button.width / 2
        val buttonTop = buttonLocation[1] - hostLocation[1]

        val x = (centerX - tipWidth / 2).coerceIn(
            margin,
            (host.width - tipWidth - margin).coerceAtLeast(margin)
        )
        var y = buttonTop - tipHeight - gap
        if (y < margin) {
            y = buttonTop + button.height + gap
        }
        if (y + tipHeight > host.height - margin) {
            y = (host.height - margin - tipHeight).coerceAtLeast(margin)
        }
        tooltip.translationX = x.toFloat()
        tooltip.translationY = y.toFloat()
    }

    private fun installPreDrawListener() {
        if (preDrawListenerInstalled) return
        host.viewTreeObserver.addOnPreDrawListener(preDrawListener)
        preDrawListenerInstalled = true
    }

    private fun labelFor(button: View): String? {
        val text = when (button.id) {
            R.id.exo_overflow_show -> host.context.getString(R.string.more)
            R.id.exo_overflow_hide -> host.context.getString(R.string.player_controls_collapse)
            else -> button.contentDescription?.toString()
        }
        return text?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun collectButtons(view: View, out: MutableList<View>) {
        if (view is PlayerControlButton) {
            out.add(view)
        }
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                collectButtons(view.getChildAt(index), out)
            }
        }
    }
}
