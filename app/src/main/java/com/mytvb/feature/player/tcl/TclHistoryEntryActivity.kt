package com.mytvb.feature.player.tcl

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.mytvb.core.common.log.AppLog
import com.mytvb.ui.activity.MainActivity

/**
 * TCL 灵控桌面播放历史条目的点击回调入口。
 *
 * 桌面按入库时的 srcApp（[TclWatchHistory.SRC_APP]）作为 Intent action、packageName 作为目标包
 * 启动本 Activity，并通过 extras 回传 videoId / episodeId / currentPosition。
 * 这里只解析公开视频标识并交给 [MainActivity] 拉起播放页；主页会作为任务栈底保留，
 * 退出播放后返回 MyTVB 主页，而不是直接退出到电视桌面。不读取/携带任何登录凭据。
 */
class TclHistoryEntryActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        val videoId = intent?.getStringExtra("videoId").orEmpty()
        val episodeId = intent?.getStringExtra("episodeId").orEmpty()
        val positionMs = extraLong(intent, "currentPosition")
        val target = TclWatchHistory.resolveTarget(videoId, episodeId)
        if (target == null) {
            AppLog.w(TAG, "invalid history intent videoId=$videoId episodeId=$episodeId")
            finish()
            return
        }
        AppLog.i(TAG, "resume from TCL history target=$target positionMs=$positionMs")
        val started = when (target) {
            is TclWatchHistory.Target.Ugc -> MainActivity.startWithPlayer(
                context = this,
                aid = target.aid,
                bvid = target.bvid,
                cid = target.cid,
                seekPositionMs = positionMs,
            )
            is TclWatchHistory.Target.Pgc -> MainActivity.startWithPlayer(
                context = this,
                epId = target.epId,
                seasonId = target.seasonId,
                cid = target.cid,
                seekPositionMs = positionMs,
            )
        }
        if (!started) {
            AppLog.w(TAG, "failed to start player route for target=$target")
        }
        finish()
    }

    private fun extraLong(intent: Intent?, key: String): Long {
        if (intent == null) return 0L
        val intValue = intent.getIntExtra(key, Int.MIN_VALUE)
        if (intValue != Int.MIN_VALUE) return intValue.toLong().coerceAtLeast(0L)
        val longValue = intent.getLongExtra(key, Long.MIN_VALUE)
        if (longValue != Long.MIN_VALUE) return longValue.coerceAtLeast(0L)
        return intent.getStringExtra(key)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
    }

    private companion object {
        const val TAG = "TclHistoryEntry"
    }
}
