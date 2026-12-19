package com.mytvb.feature.player.tcl

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Build
import com.mytvb.core.common.log.AppLog
import java.util.Locale

/**
 * TCL 灵控桌面「历史〡收藏」播放历史发布器（TCL tcl_m7642 实测）。
 *
 * 机制：TCL 桌面 com.tcl.cyberui 的 HisFavBroadcastReceiver 接收 com.tv.history.add 广播，
 * 写入自己的 HisFav 数据库；桌面点击历史条目时以入库的 srcApp 为 Intent action、
 * packageName 为目标包，并在 extras 回传 videoId/episodeId/currentPosition/duration 等，
 * 由 [TclHistoryEntryActivity] 接住并转发到 PlayerActivity 续播。
 *
 * 这里只向 TCL 桌面发送本地广播，不上传网络、不携带任何登录凭据；
 * 写入桌面的只有视频公开元数据（标题/封面/进度/时长）。
 */
object TclWatchHistory {
    private const val TAG = "TclWatchHistory"

    const val TCL_PACKAGE = "com.tcl.cyberui"
    const val TCL_HISTORY_RECEIVER = "com.tcl.cyberui.recents.receiver.HisFavBroadcastReceiver"
    const val ACTION_ADD_HISTORY = "com.tv.history.add"
    const val ACTION_DELETE_HISTORY = "com.tv.history.del.tolauncher"

    /** 写入 TCL 历史表的 srcApp，同时是桌面点击时回传的 Intent action（须与 manifest 过滤一致）。 */
    const val SRC_APP = "com.mytvb.external"
    const val CMD_INFO_UGC = "tcl/ugc"
    const val CMD_INFO_PGC = "tcl/pgc"

    private val BVID_PATTERN = Regex("^BV[0-9A-Za-z]{10}$")

    data class Entry(
        val videoId: String,
        val videoName: String,
        val videoImgUrl: String,
        val episodeId: String,
        val episodeName: String,
        val episodeCount: Int,
        val positionMs: Long,
        val durationMs: Long,
        val cmdInfo: String,
    ) {
        fun toExtras(packageName: String): Bundle = Bundle().apply {
            putString("srcApp", SRC_APP)
            putString("videoId", videoId)
            putString("videoName", videoName)
            putString("videoImgUrl", videoImgUrl)
            putString("episodeId", episodeId)
            putString("episodeName", episodeName)
            putInt("episodeCount", episodeCount)
            putInt("currentPosition", clampMillis(positionMs))
            putInt("duration", clampMillis(durationMs))
            putString("cmdInfo", cmdInfo)
            putString("packageName", packageName)
            putInt("viewTime", -1)
        }
    }

    /** 组装一条历史数据的输入（来自播放器当前状态），纯数据便于单测。 */
    data class Source(
        val title: String,
        val coverUrl: String,
        val episodeTitle: String,
        val bvid: String,
        val aid: Long,
        val cid: Long,
        val seasonId: Long,
        val epId: Long,
        val episodeCount: Int,
        val positionMs: Long,
        val durationMs: Long,
    )

    /** 桌面点击回传的 Intent 要恢复的目标。 */
    sealed class Target {
        data class Ugc(val bvid: String, val aid: Long, val cid: Long) : Target()
        data class Pgc(val seasonId: Long, val epId: Long, val cid: Long) : Target()
    }

    fun buildEntry(source: Source): Entry? {
        val title = source.title.trim()
        if (title.isEmpty()) return null
        val isPgc = source.seasonId > 0L && source.epId > 0L
        val videoId = if (isPgc) {
            pgcVideoId(source.seasonId, source.epId)
        } else {
            ugcVideoId(source.bvid, source.aid)
        } ?: return null
        val episodeId = when {
            source.cid > 0L -> source.cid.toString()
            isPgc && source.epId > 0L -> source.epId.toString()
            else -> return null
        }
        if (source.positionMs <= 0L && source.durationMs <= 0L) return null
        return Entry(
            videoId = videoId,
            videoName = title,
            videoImgUrl = normalizeCoverUrl(source.coverUrl),
            episodeId = episodeId,
            episodeName = source.episodeTitle.trim().ifEmpty { title },
            episodeCount = if (isPgc) source.episodeCount.takeIf { it > 0 } ?: -1 else -1,
            positionMs = source.positionMs.coerceAtLeast(0L),
            durationMs = source.durationMs.coerceAtLeast(0L),
            cmdInfo = if (isPgc) CMD_INFO_PGC else CMD_INFO_UGC,
        )
    }

    fun ugcVideoId(bvid: String?, aid: Long): String? {
        val normalized = bvid.orEmpty().trim()
        if (BVID_PATTERN.matches(normalized)) return normalized
        return if (aid > 0L) "aid:$aid" else null
    }

    fun pgcVideoId(seasonId: Long, epId: Long): String? =
        if (seasonId > 0L && epId > 0L) "pgc:$seasonId:$epId" else null

    /** B 站封面多为 http:// 或 //，统一成 https，避免桌面端明文加载失败。 */
    fun normalizeCoverUrl(raw: String): String {
        val url = raw.trim()
        return when {
            url.startsWith("//") -> "https:$url"
            url.startsWith("http://", ignoreCase = true) ->
                "https://" + url.substring("http://".length)
            else -> url
        }
    }

    fun resolveTarget(videoId: String, episodeId: String): Target? {
        val id = videoId.trim()
        val cid = episodeId.trim().toLongOrNull()?.takeIf { it > 0L } ?: 0L
        if (id.startsWith("pgc:")) {
            val parts = id.removePrefix("pgc:").split(':')
            if (parts.size != 2) return null
            val seasonId = parts[0].toLongOrNull()?.takeIf { it > 0L } ?: return null
            val epId = parts[1].toLongOrNull()?.takeIf { it > 0L } ?: return null
            return Target.Pgc(seasonId = seasonId, epId = epId, cid = cid)
        }
        if (id.startsWith("aid:")) {
            val aid = id.removePrefix("aid:").toLongOrNull()?.takeIf { it > 0L } ?: return null
            return Target.Ugc(bvid = "", aid = aid, cid = cid)
        }
        if (!BVID_PATTERN.matches(id)) return null
        return Target.Ugc(bvid = id, aid = 0L, cid = cid)
    }

    fun publish(context: Context, entry: Entry) {
        if (!isTclDevice()) return
        runCatching {
            context.sendBroadcast(
                Intent(ACTION_ADD_HISTORY).apply {
                    component = ComponentName(TCL_PACKAGE, TCL_HISTORY_RECEIVER)
                    putExtras(entry.toExtras(context.packageName))
                }
            )
        }.onFailure { AppLog.w(TAG, "publish failed: ${it.message}") }
    }

    /** 从 TCL 桌面历史中删除当前 App 的一条记录（退出登录/清历史时用）。 */
    fun delete(context: Context, videoId: String) {
        if (!isTclDevice()) return
        runCatching {
            context.sendBroadcast(
                Intent(ACTION_DELETE_HISTORY).apply {
                    component = ComponentName(TCL_PACKAGE, TCL_HISTORY_RECEIVER)
                    putExtra("srcApp", SRC_APP)
                    putExtra("videoId", videoId)
                }
            )
        }.onFailure { AppLog.w(TAG, "delete failed: ${it.message}") }
    }

    /**
     * 只在 TCL 设备上触发 Tcl 灵控桌面的私有历史广播；其它电视上连 sendBroadcast 都不调用。
     * 用全小写 + contains 匹配，兼容 "TCL"/"TCL Electronics" 等不同厂商写法。
     */
    internal fun isTclDeviceIdentity(manufacturer: String?, brand: String?): Boolean {
        val normalizedManufacturer = manufacturer.orEmpty().lowercase(Locale.ROOT)
        val normalizedBrand = brand.orEmpty().lowercase(Locale.ROOT)
        return normalizedManufacturer.contains("tcl") || normalizedBrand.contains("tcl")
    }

    private fun isTclDevice(): Boolean =
        isTclDeviceIdentity(Build.MANUFACTURER, Build.BRAND)

    private fun clampMillis(value: Long): Int =
        value.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
}
