package com.mytvb.core.ui.focus

import android.view.KeyEvent
import android.view.SoundEffectConstants
import android.view.View
import android.view.Window

/**
 * 方向键焦点移动音效:与点击音同源(都走 View.playSoundEffect,点击声是 framework
 * 在 performClick 里自动播的 CLICK 音),同样跟随系统「声音效果」开关。
 * 仅方向键(KEYCODE_DPAD_*)发声,非方向键不响。
 */
fun View.playFocusNavSound(keyCode: Int) {
    val direction = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP
        KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> View.FOCUS_RIGHT
        else -> return // 非方向键不响
    }
    playSoundEffect(SoundEffectConstants.getContantForFocusDirection(direction))
}

/**
 * 方向键焦点导航音的公共分发器:Activity/Dialog 的 dispatchKeyEvent 都走这里。
 * 接收者为可空 Window:Dialog.getWindow() 可空(未 attach 时),null 直接透传 super 分发。
 * 仅观察 ACTION_DOWN 方向键导致的焦点变化,焦点移动成功时对新焦点播音;
 * superDispatch 的返回值原样透传,不改变任何事件消费行为。
 * 程序性落焦(初始定位、焦点恢复)不经过按键路径,天然不响。
 */
fun Window?.dispatchNavKeyWithSound(event: KeyEvent, superDispatch: () -> Boolean): Boolean {
    if (this == null) return superDispatch()
    if (event.action == KeyEvent.ACTION_DOWN) {
        val keyCode = event.keyCode
        if (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
            keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
        ) {
            val before = currentFocus
            val handled = superDispatch()
            val newFocus = currentFocus
            if (handled && newFocus != null && newFocus !== before) {
                newFocus.playFocusNavSound(keyCode)
            }
            return handled
        }
    }
    return superDispatch()
}
