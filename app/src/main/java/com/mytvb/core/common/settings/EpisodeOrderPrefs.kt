package com.mytvb.core.common.settings

import org.koin.mp.KoinPlatform

/**
 * 选集列表排序的手动选择记忆（issue#161），按番剧/合集逐个记忆。
 *
 * - 番剧详情页选集 lane（SeriesDetailContentAdapter）：key = "series_episode_order_<seasonId>"
 * - 视频详情页 UGC 合集 lane（VideoDetailFragment）：key = "ugc_season_order_<aid>"
 *
 * 存储值：null = 该番剧/合集未手动选过（沿用默认规则：番剧有观看记录→倒序/没看过→正序，
 * UGC 合集→正序）；"asc"/"desc" = 用户手动选择，优先于默认规则。
 * 不存 Boolean 而存 String 是为了用「有无存储值」区分「未手动选过」与「手动选了正序」。
 */
object EpisodeOrderPrefs {

    private const val KEY_PREFIX_SERIES = "series_episode_order_"
    private const val KEY_PREFIX_UGC_SEASON = "ugc_season_order_"

    private const val VALUE_ASC = "asc"
    private const val VALUE_DESC = "desc"

    private val appSettings: AppSettingsDataStore
        get() = KoinPlatform.getKoin().get<AppSettingsDataStore>()

    /** 番剧（按 seasonId 逐个记忆）的排序存储 key。 */
    fun keyForSeries(seasonId: Long): String = "$KEY_PREFIX_SERIES$seasonId"

    /** UGC 合集（按 aid 逐个记忆）的排序存储 key。 */
    fun keyForUgcSeason(aid: Long): String = "$KEY_PREFIX_UGC_SEASON$aid"

    /** 该番剧/合集用户手动选过的排序；未手动选过返回 null，由调用方回落默认规则。 */
    fun loadManualChoice(key: String): Boolean? {
        return when (appSettings.getCachedString(key)) {
            VALUE_ASC -> false
            VALUE_DESC -> true
            else -> null
        }
    }

    fun save(key: String, inReverseOrder: Boolean) {
        appSettings.putStringBlocking(key, if (inReverseOrder) VALUE_DESC else VALUE_ASC)
    }
}
