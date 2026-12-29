package com.mytvb.core.ui.base

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.content.res.Resources
import com.mytvb.core.common.log.AppLog
import com.mytvb.core.common.settings.AppSettingsDataStore

/**
 * 全局屏幕方向偏好与施加中心。
 *
 * 默认值恒为 [VALUE_LANDSCAPE]（横屏，与历史 TV/平板体验一致）；
 * 用户在「显示 → 屏幕方向」切到 [VALUE_PORTRAIT] 后，App 进入竖屏模式。
 *
 * 同步落盘一份极轻量的 SharedPreferences 镜像，供尚未启动 Koin/DataStore 的
 * [com.mytvb.ui.activity.SplashActivity] 或独立进程 Activity 在 `onCreate` 第一拍
 * 直接读取目标方向，避免冷启动先横再竖的闪烁。
 */
object UiOrientation {

    private const val TAG = "UiOrientation"

    const val KEY_SCREEN_ORIENTATION = "screen_orientation"
    const val VALUE_LANDSCAPE = "横屏"
    const val VALUE_PORTRAIT = "竖屏"
    val OPTIONS = arrayOf(VALUE_LANDSCAPE, VALUE_PORTRAIT)

    private const val PREF_NAME = "ui_orientation_mirror"
    private const val PREF_KEY = "mode"

    @Volatile
    private var cachedValue: String = VALUE_LANDSCAPE

    fun normalize(value: String?): String = when (value?.trim()) {
        VALUE_PORTRAIT -> VALUE_PORTRAIT
        else -> VALUE_LANDSCAPE
    }

    fun isPortraitMode(): Boolean = cachedValue == VALUE_PORTRAIT

    /**
     * 当前 Activity 是否应显示系统状态栏：竖屏模式（用户偏好）且窗口实际处于
     * 竖屏形态。竖屏模式下除全屏播放视频外都应显示状态栏；半屏播放切横屏全屏
     * （configuration=landscape）或横屏模式时为 false，走沉浸路径。
     * BaseActivity 与 [com.mytvb.core.ui.system.ViewUtils] 共用此判定。
     */
    fun shouldShowSystemBars(activity: Activity): Boolean {
        return isPortraitMode() &&
            activity.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
    }

    /** 当前实际物理显示窗口是否处于竖屏形态（基于当前展示的宽/高像素，非用户偏好）。 */
    fun isPortraitScreen(resources: Resources): Boolean {
        val dm = resources.displayMetrics
        return dm.widthPixels < dm.heightPixels
    }

    /** 从 DataStore 内存缓存刷新偏好，并同步更新轻量镜像。 */
    fun refresh(context: Context, settings: AppSettingsDataStore) {
        val stored = normalize(settings.getCachedString(KEY_SCREEN_ORIENTATION))
        cachedValue = stored
        writeMirror(context, stored)
    }

    /** 用户在设置页切换方向时调用：更新内存、DataStore 与轻量镜像。 */
    fun setAndPersist(context: Context, settings: AppSettingsDataStore, value: String) {
        val normalized = normalize(value)
        cachedValue = normalized
        settings.putStringBlocking(KEY_SCREEN_ORIENTATION, normalized)
        writeMirror(context, normalized)
    }

    /** 不依赖 Koin/DataStore 时（SplashActivity、独立宿主/进程）从镜像读取并同步内存缓存。 */
    fun loadMirror(context: Context): String {
        val raw = runCatching {
            context.applicationContext
                .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getString(PREF_KEY, VALUE_LANDSCAPE)
        }.getOrNull()
        val normalized = normalize(raw)
        cachedValue = normalized
        return normalized
    }

    /**
     * 按偏好给 Activity 设定方向。
     * @param forceLandscape true=强制横屏（例如播放器全屏态或暂不支持竖屏的页面）。
     */
    fun apply(activity: Activity, forceLandscape: Boolean = false) {
        val target = if (forceLandscape || !isPortraitMode()) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        if (activity.requestedOrientation != target) {
            AppLog.d(
                TAG,
                "apply[${activity::class.java.simpleName}] mode=$cachedValue forceLandscape=$forceLandscape target=$target"
            )
            activity.requestedOrientation = target
        }
    }

    /** 独立宿主快捷入口：先读镜像再施加方向。 */
    fun applyFromMirror(activity: Activity, forceLandscape: Boolean = false) {
        loadMirror(activity)
        apply(activity, forceLandscape = forceLandscape)
    }

    private fun writeMirror(context: Context, value: String) {
        runCatching {
            val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            if (prefs.getString(PREF_KEY, null) != value) {
                prefs.edit().putString(PREF_KEY, value).apply()
            }
        }
    }
}
