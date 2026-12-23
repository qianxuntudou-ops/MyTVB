package com.mytvb.feature.marmot

import android.content.Context
import android.content.SharedPreferences
import com.mytvb.core.common.log.AppLog

/**
 * 直播逐频道手选线路记忆（issue#206 方案A）：频道名 → 用户手动选择的线路档
 * （[LineSelector.LINE_HD]/[LineSelector.LINE_OFFICIAL]/[LineSelector.LINE_NET]）。
 *
 * 写入纪律：只记手选（[com.mytvb.ui.activity.MarmotLiveActivity.showLineMenu]），
 * 自动降级（fallbackToNextLine/链尾回落 hd）一律不写——否则 hd 瞬时故障的自动
 * 降级会污染记忆，「记住我选的线路」就废了。
 *
 * 独立 SP 从简：仅主进程 MarmotLiveActivity 读写，无 CctvPlayerPrefs 的 :web 多进程
 * 冲突；手选频率极低（菜单确认一次一写），同步 commit 保证落盘。键用频道名（重名
 * 频道共享记忆，直播频道重名可能性低，先简单）。
 */
object MarmotLinePrefs {

    private const val TAG = "MarmotLinePrefs"
    private const val PREFS_NAME = "marmot_line_prefs"
    private const val KEY_PREFIX = "remembered_line_"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 该频道用户上次手动选择的线路档；从未手选返回 null。 */
    fun get(context: Context, channel: String): String? =
        prefs(context).getString(KEY_PREFIX + channel, null)

    /** 记住该频道的手选线路：下次进入该频道（冷启动/换台回来）自动从记忆线路起播。 */
    fun put(context: Context, channel: String, line: String) {
        prefs(context).edit().putString(KEY_PREFIX + channel, line).commit()
        AppLog.i(TAG, "put: $channel -> $line")
    }
}
