package com.mytvb.core.ui.system

import android.app.Activity
import android.view.WindowManager
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.mytvb.core.ui.base.UiOrientation

object ViewUtils {

    /**
     * 隐藏系统栏进入沉浸。竖屏模式下普通页面须显示状态栏（与 BaseActivity
     * 共用 [UiOrientation.shouldShowSystemBars] 判定），此时跳过 hide；
     * 横屏模式与横屏全屏形态维持沉浸不变。
     */
    fun hideSystemBars(activity: Activity) {
        if (UiOrientation.shouldShowSystemBars(activity)) return
        val window = activity.window
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    fun keepScreenOn(activity: Activity, keepOn: Boolean) {
        val window = activity.window
        val currentlyKeptOn =
            (window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0
        if (currentlyKeptOn == keepOn) {
            return
        }
        if (keepOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
}
