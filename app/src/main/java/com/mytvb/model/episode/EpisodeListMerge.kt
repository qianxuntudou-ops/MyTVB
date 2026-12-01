package com.mytvb.model.episode

/**
 * 详情页和播放器共用的正片列表拼法。
 *
 * pgc/web/season/section 的正片分区只有已更新正片；pgc/view/web/season 的 episodes
 * 会把预告集（section_type=1，角标「预告」）混在正片里。连载中官方选集是
 * 「最新正片后面接下一集预告」，看剧进度也经常停在这集；已完结不再有下一集，
 * 历史预告整季都在，混进正片行会把顺序打乱，所以只在连载中补集号刚好比最新正片大 1 的那一集。
 */
object EpisodeListMerge {

    fun mergeOngoingNextPreview(
        mainEpisodes: List<EpisodeModel>,
        seasonEpisodes: List<EpisodeModel>,
        isFinished: Boolean
    ): List<EpisodeModel> {
        // pgc/web/season/section 的正片条目不下发 bvid/aid。不回填时播放器切集会把
        // currentBvid 退化成「继承上一集」（旧稿件号配新集 cid），而片尾连播预载按
        // 本集真实 bvid 建 identity —— 两者永远不相等，consumePreloadedPlayback 判定
        // miss 后丢弃预载重新请求（playback_preload_clear_different），预载白做。
        // 用 view/season 的完整条目按 cid 回填缺失的 aid/bvid，连播预载才能命中。
        val richByCid = seasonEpisodes.filter { it.cid > 0L }.associateBy { it.cid }
        val filledMain = mainEpisodes.map { episode ->
            val rich = richByCid[episode.cid] ?: return@map episode
            episode.copy(
                aid = episode.aid.takeIf { it > 0L } ?: rich.aid,
                bvid = episode.bvid.ifBlank { rich.bvid }
            )
        }
        if (isFinished || filledMain.isEmpty()) {
            return filledMain
        }
        val mainIds = filledMain.map { it.id }.toSet()
        val latestEpisodeNumber = filledMain.mapNotNull { it.title.toIntOrNull() }.maxOrNull()
            ?: return filledMain
        val nextPreview = seasonEpisodes.firstOrNull { episode ->
            episode.id > 0L &&
                episode.id !in mainIds &&
                episode.sectionType == PREVIEW_SECTION_TYPE &&
                episode.title.toIntOrNull() == latestEpisodeNumber + 1
        } ?: return filledMain
        return filledMain + nextPreview
    }

    private const val PREVIEW_SECTION_TYPE = 1
}
