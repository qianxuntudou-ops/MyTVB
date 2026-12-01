package com.mytvb.model.episode

import org.junit.Assert.assertEquals
import org.junit.Test

class EpisodeListMergeTest {

    @Test
    fun ongoingSeries_appendsOnlyTheNextPreview() {
        val main = listOf(episode(id = 1, title = "18"), episode(id = 2, title = "19"))
        val season = main + listOf(
            episode(id = 9, title = "20", sectionType = 1),
            episode(id = 10, title = "21", sectionType = 1)
        )

        val merged = EpisodeListMerge.mergeOngoingNextPreview(
            mainEpisodes = main,
            seasonEpisodes = season,
            isFinished = false
        )

        assertEquals(listOf("18", "19", "20"), merged.map { it.title })
    }

    @Test
    fun finishedSeries_keepsHistoryPreviewsOutOfTheMainRow() {
        val main = listOf(episode(id = 1, title = "1"), episode(id = 2, title = "11"))
        val season = main + episode(id = 9, title = "12", sectionType = 1)

        val merged = EpisodeListMerge.mergeOngoingNextPreview(
            mainEpisodes = main,
            seasonEpisodes = season,
            isFinished = true
        )

        assertEquals(listOf("1", "11"), merged.map { it.title })
    }

    @Test
    fun nonNumericTitle_isLeftUntouched() {
        val main = listOf(episode(id = 1, title = "总集篇"))
        val season = main + episode(id = 9, title = "2", sectionType = 1)

        val merged = EpisodeListMerge.mergeOngoingNextPreview(
            mainEpisodes = main,
            seasonEpisodes = season,
            isFinished = false
        )

        assertEquals(listOf("总集篇"), merged.map { it.title })
    }

    @Test
    fun sectionEntriesInheritAidAndBvidFromSeasonEpisodes() {
        // pgc/web/season/section 的正片条目不带 aid/bvid；不回填会让播放器切集
        // 继承上一集 bvid，连播预载的 identity 与切集 identity 对不上被丢弃。
        val main = listOf(
            episode(id = 1, title = "1", cid = 100L),
            episode(id = 2, title = "2", cid = 200L)
        )
        val season = listOf(
            episode(id = 1, title = "1", cid = 100L, aid = 11L, bvid = "BV1aa"),
            episode(id = 2, title = "2", cid = 200L, aid = 22L, bvid = "BV2bb")
        )

        val merged = EpisodeListMerge.mergeOngoingNextPreview(
            mainEpisodes = main,
            seasonEpisodes = season,
            isFinished = true
        )

        assertEquals(listOf(11L, 22L), merged.map { it.aid })
        assertEquals(listOf("BV1aa", "BV2bb"), merged.map { it.bvid })
    }

    @Test
    fun existingAidAndBvidAreNotOverwritten() {
        val main = listOf(episode(id = 1, title = "1", cid = 100L, aid = 7L, bvid = "BVkeep"))
        val season = listOf(episode(id = 1, title = "1", cid = 100L, aid = 99L, bvid = "BVother"))

        val merged = EpisodeListMerge.mergeOngoingNextPreview(main, season, isFinished = true)

        assertEquals(7L, merged.single().aid)
        assertEquals("BVkeep", merged.single().bvid)
    }

    private fun episode(
        id: Long,
        title: String,
        sectionType: Int = 0,
        cid: Long = 0L,
        aid: Long = 0L,
        bvid: String = ""
    ): EpisodeModel {
        return EpisodeModel(
            id = id,
            title = title,
            sectionType = sectionType,
            cid = cid,
            aid = aid,
            bvid = bvid
        )
    }
}
