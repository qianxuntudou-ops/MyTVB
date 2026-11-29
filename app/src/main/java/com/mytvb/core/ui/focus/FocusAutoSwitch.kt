package com.mytvb.core.ui.focus

import com.mytvb.core.common.settings.AppSettingsDataStore

/**
 * 「焦点自动切换」开关（设置页通用·交互组，issue#161）。
 * 默认关。开启后焦点移动到入口上（侧栏按钮/首页页签/设置页左侧分类）停留片刻即
 * 自动切换到对应内容，无需按确认键；全屏/弹层类入口（CCTV 直播、我的）保留按
 * 确认键触发，避免路过误开。
 * 存储值为中文"开/关"，与设置页其他开关同口径。
 */
object FocusAutoSwitch {
    const val KEY = "focus_auto_switch"

    /** 焦点停留多久才触发切换（ms）：防按住方向键连发划过时连续切页晃眼。 */
    const val DWELL_DELAY_MS = 300L

    fun enabled(appSettings: AppSettingsDataStore): Boolean {
        return appSettings.getCachedString(KEY, "关") == "开"
    }

    /** 无 appSettings 注入的调用点（如 TabBarView）直接走 Koin。 */
    fun enabled(): Boolean = enabled(org.koin.mp.KoinPlatform.getKoin().get())
}
