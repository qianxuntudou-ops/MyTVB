package com.mytvb.feature.cctv

import android.content.Context
import android.content.SharedPreferences
import com.mytvb.core.common.log.AppLog
import com.mytvb.core.common.settings.AppSettingsDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicBoolean

/**
 * CCTV 直播/影视播放器自读自写设置的独立 SharedPreferences 存储。
 * 独立存储原因：CCTV 页面运行在 `:web` 独立进程，Jetpack DataStore（app_settings）为单进程设计，
 * `:web` 进程写入会与主进程设置页互相整文件覆盖，故迁出至独立 SP（`:web` 进程绝不写 app_settings）。
 */
object CctvPlayerPrefs {

    private const val TAG = "CctvPlayerPrefs"
    private const val PREFS_NAME = "cctv_player_prefs"

    const val KEY_FAVORITE_CHANNEL_URLS = "marmot_favorite_channel_urls"
    const val KEY_LAST_CHANNEL_URL = "marmot_last_channel_url"
    const val KEY_LAST_PLAY_CONTEXT_FAVORITES = "marmot_last_play_context_favorites"
    const val KEY_CCTV_LIVE_QUALITY = "cctv_live_quality"
    const val KEY_CCTV_VOD_QUALITY = "cctv_vod_quality"

    private val migrated = AtomicBoolean(false)

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * 幂等迁移：对每个 key，若独立 SP 中尚未包含该 key 且旧 `app_settings` 中存在值，
     * 则读旧值写入独立 SP。只读 `app_settings`，绝不从 `app_settings` 删除旧 key。
     */
    fun ensureMigrated(
        context: Context,
        appSettings: AppSettingsDataStore = AppSettingsDataStore(context.applicationContext)
    ) {
        if (migrated.get()) return
        synchronized(this) {
            if (migrated.get()) return
            val sp = prefs(context)
            val needFav = !sp.contains(KEY_FAVORITE_CHANNEL_URLS)
            val needLastUrl = !sp.contains(KEY_LAST_CHANNEL_URL)
            val needFavCtx = !sp.contains(KEY_LAST_PLAY_CONTEXT_FAVORITES)
            val needLiveQuality = !sp.contains(KEY_CCTV_LIVE_QUALITY)
            val needVodQuality = !sp.contains(KEY_CCTV_VOD_QUALITY)

            if (needFav || needLastUrl || needFavCtx || needLiveQuality || needVodQuality) {
                runCatching {
                    val editor = sp.edit()
                    var count = 0
                    runBlocking(Dispatchers.IO) {
                        if (needFav) {
                            val old = appSettings.getStringSet(KEY_FAVORITE_CHANNEL_URLS)
                            if (old.isNotEmpty()) {
                                editor.putStringSet(KEY_FAVORITE_CHANNEL_URLS, HashSet(old))
                                count++
                            }
                        }
                        if (needLastUrl) {
                            val old = appSettings.getString(KEY_LAST_CHANNEL_URL, null)
                            if (old != null) {
                                editor.putString(KEY_LAST_CHANNEL_URL, old)
                                count++
                            }
                        }
                        if (needFavCtx) {
                            val old = appSettings.getBoolean(KEY_LAST_PLAY_CONTEXT_FAVORITES, false)
                            if (old) {
                                editor.putBoolean(KEY_LAST_PLAY_CONTEXT_FAVORITES, true)
                                count++
                            }
                        }
                        if (needLiveQuality) {
                            val old = appSettings.getString(KEY_CCTV_LIVE_QUALITY, null)
                            if (old != null) {
                                editor.putString(KEY_CCTV_LIVE_QUALITY, old)
                                count++
                            }
                        }
                        if (needVodQuality) {
                            val old = appSettings.getString(KEY_CCTV_VOD_QUALITY, null)
                            if (old != null) {
                                editor.putString(KEY_CCTV_VOD_QUALITY, old)
                                count++
                            }
                        }
                    }
                    if (count > 0) {
                        editor.commit()
                        AppLog.i(TAG, "ensureMigrated: migrated $count key(s) from app_settings")
                    }
                }.onFailure {
                    AppLog.w(TAG, "ensureMigrated failed: ${it.message}")
                    // 迁移失败不置完成标志：保持未迁移，下次进页重试
                    // （逐 key 判断 sp.contains 幂等，已写入的不会重复迁移）
                    return
                }
            }
            migrated.set(true)
        }
    }

    fun getFavoriteChannelUrls(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_FAVORITE_CHANNEL_URLS, null)?.toSet() ?: emptySet()

    fun setFavoriteChannelUrls(context: Context, urls: Set<String>) {
        prefs(context).edit().putStringSet(KEY_FAVORITE_CHANNEL_URLS, HashSet(urls)).commit()
    }

    fun getLastChannelUrl(context: Context): String? =
        prefs(context).getString(KEY_LAST_CHANNEL_URL, null)

    fun setLastChannelUrl(context: Context, url: String?) {
        prefs(context).edit().apply {
            if (url != null) putString(KEY_LAST_CHANNEL_URL, url)
            else remove(KEY_LAST_CHANNEL_URL)
        }.commit()
    }

    fun getLastPlayContextFavorites(context: Context): Boolean =
        prefs(context).getBoolean(KEY_LAST_PLAY_CONTEXT_FAVORITES, false)

    fun setLastPlayContextFavorites(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_LAST_PLAY_CONTEXT_FAVORITES, enabled).commit()
    }

    fun getCctvLiveQuality(context: Context): String? =
        prefs(context).getString(KEY_CCTV_LIVE_QUALITY, null)

    fun setCctvLiveQuality(context: Context, quality: String?) {
        prefs(context).edit().apply {
            if (quality != null) putString(KEY_CCTV_LIVE_QUALITY, quality)
            else remove(KEY_CCTV_LIVE_QUALITY)
        }.commit()
    }

    fun getCctvVodQuality(context: Context): String? =
        prefs(context).getString(KEY_CCTV_VOD_QUALITY, null)

    fun setCctvVodQuality(context: Context, quality: String?) {
        prefs(context).edit().apply {
            if (quality != null) putString(KEY_CCTV_VOD_QUALITY, quality)
            else remove(KEY_CCTV_VOD_QUALITY)
        }.commit()
    }
}
