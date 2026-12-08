package com.mytvb.feature.player

import com.mytvb.feature.player.VideoPlayerViewModel.EpisodeCatalogSource
import com.mytvb.feature.player.VideoPlayerViewModel.PlayableEpisode

/**
 * 合集面板分组（issue#190 3-4）：把扁平的播放项按「稿件」归组——
 * 一个稿件一张主卡片，多P稿件的分P挂在卡片下方的宫格里。
 * 播放器内部仍用扁平下标（selectedEpisodeIndex），这里只负责展示分组与全局下标映射。
 */
object SeasonArchiveGrouping {

    data class ArchivePage(
        val globalIndex: Int,
        val episode: PlayableEpisode
    )

    data class ArchiveGroup(
        val key: String,
        val card: PlayableEpisode,
        val pages: List<ArchivePage>,
        val firstGlobalIndex: Int
    )

    /** PGC 每集独立；UGC/PAGES 按 bvid（无 bvid 时 aid）归组。 */
    fun build(episodes: List<PlayableEpisode>): List<ArchiveGroup> {
        if (episodes.isEmpty()) return emptyList()
        val groups = ArrayList<MutableGroup>()
        val indexByKey = HashMap<String, Int>()
        episodes.forEachIndexed { index, episode ->
            val key = groupKey(episode, index)
            val existing = indexByKey[key]
            if (existing == null) {
                indexByKey[key] = groups.size
                groups.add(
                    MutableGroup(
                        key = key,
                        card = episode,
                        pages = arrayListOf(ArchivePage(index, episode)),
                        firstGlobalIndex = index
                    )
                )
            } else {
                groups[existing].pages.add(ArchivePage(index, episode))
            }
        }
        return groups.map { ArchiveGroup(it.key, it.card, it.pages.toList(), it.firstGlobalIndex) }
    }

    fun groupIndexOf(groups: List<ArchiveGroup>, globalIndex: Int): Int =
        groups.indexOfFirst { group -> group.pages.any { it.globalIndex == globalIndex } }

    fun isMultiPage(group: ArchiveGroup): Boolean = group.pages.size > 1

    private fun groupKey(episode: PlayableEpisode, index: Int): String = when {
        episode.source == EpisodeCatalogSource.PGC_EPISODES -> "pgc:$index"
        episode.bvid.isNotBlank() -> "bvid:${episode.bvid}"
        episode.aid > 0L -> "aid:${episode.aid}"
        else -> "ep:$index"
    }

    private class MutableGroup(
        val key: String,
        val card: PlayableEpisode,
        val pages: ArrayList<ArchivePage>,
        val firstGlobalIndex: Int
    )
}
